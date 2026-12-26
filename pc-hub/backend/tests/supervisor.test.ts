import { existsSync, readFileSync, unlinkSync, writeFileSync } from 'node:fs'
import { EventEmitter } from 'node:events'
import { execFileSync, type ChildProcess, type SpawnOptions } from 'node:child_process'
import { join } from 'node:path'
import { afterEach, expect, it, vi } from 'vitest'
import { ManagedEngineSupervisor } from '../src/apollo/supervisor.js'
import { apolloClient } from '../src/apollo/client.js'
import { powershell, scripts } from '../src/core.js'
import { config } from '../src/config/index.js'
import { base, fixture, remoteAddress, temp } from './fixture.js'

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllEnvs()
})

function harness() {
  const dir = temp()
  const binaryPath = vi.fn<() => string | null>(() => join(dir, 'sunshine.exe'))
  const confPath = join(dir, 'config', 'sunshine.conf')
  const children: ChildProcess[] = []
  let running = false
  const spawn = vi.fn((_file: string, _args: string[], _options: SpawnOptions) => {
    const child = Object.assign(new EventEmitter(), {
      pid: 100 + children.length,
      kill: vi.fn(() => child.emit('exit', 0)),
    }) as unknown as ChildProcess
    children.push(child)
    running = true
    child.once('exit', () => { running = false })
    return child
  })
  const bootstrap = vi.fn(async () => {})
  const externalRestart = vi.fn(async () => true)
  const probe = vi.fn(async () => running)
  const isServiceRunning = vi.fn(async () => false)
  const sleep = vi.fn((ms: number) => new Promise<void>(resolve => setTimeout(resolve, ms)))
  const options = { managedEngine: true, binaryPath, confPath, spawn, bootstrap, externalRestart, probe, isServiceRunning, sleep }
  return { ...options, children, dir, supervisor: new ManagedEngineSupervisor(options) }
}

it('disables managed launch in tests and when opted out', () => {
  expect(config().managedEngine).toBe(false)
  expect(config({ GC_MANAGED_ENGINE: '0' }).managedEngine).toBe(false)
  expect(config({}).managedEngine).toBe(true)
})

it('polls for readiness, sanitizes spawn, restarts only its child and cancels intentional recovery', async () => {
  vi.useFakeTimers()
  vi.stubEnv('ELECTRON_RUN_AS_NODE', '1')
  const h = harness()
  h.probe.mockResolvedValueOnce(false).mockResolvedValueOnce(false).mockResolvedValueOnce(false)
  const started = h.supervisor.start()
  await vi.advanceTimersByTimeAsync(299)
  expect(h.supervisor.enginePid).toBeNull()
  await vi.advanceTimersByTimeAsync(1)
  expect(await started).toBe(true)
  expect(h.supervisor.runtimeMode).toBe('managed_child')
  expect(h.supervisor.enginePid).toBe(100)
  expect(h.spawn).toHaveBeenCalledWith(h.binaryPath(), [h.confPath], expect.objectContaining({
    cwd: h.dir, windowsHide: true, stdio: 'ignore',
  }))
  const env = h.spawn.mock.calls[0]![2].env!
  expect(env.SUNSHINE_TRAY).toBe('0')
  expect(env.ELECTRON_RUN_AS_NODE).toBeUndefined()
  expect(h.bootstrap).toHaveBeenCalledBefore(h.spawn)
  expect(await h.supervisor.restart()).toBe(true)
  expect(h.children[0]!.kill).toHaveBeenCalledTimes(1)
  expect(h.supervisor.enginePid).toBe(101)
  await h.supervisor.stop()
  await vi.advanceTimersByTimeAsync(60000)
  expect(h.spawn).toHaveBeenCalledTimes(2)
  expect(h.supervisor.runtimeMode).toBe('stopped')
  expect(h.supervisor.enginePid).toBeNull()
})

it('prefers gracefulQuit before child.kill so SudoVDA tears down virtual displays cleanly, falling back to kill after 2.5s', async () => {
  vi.useFakeTimers()
  const h1 = harness()
  let quitCalls = 0
  const gracefulSupervisor = new ManagedEngineSupervisor({
    ...h1,
    gracefulQuit: vi.fn(async () => {
      quitCalls++
      setTimeout(() => h1.children.at(-1)?.emit('exit', 0), 400)
      return true
    }),
  })
  await gracefulSupervisor.start()
  const stoppingClean = gracefulSupervisor.stop()
  await vi.advanceTimersByTimeAsync(400)
  await stoppingClean
  expect(quitCalls).toBe(1)
  expect(h1.children[0]!.kill).not.toHaveBeenCalled()

  // Fallback to child.kill() when gracefulQuit is accepted but child hangs past 2.5s
  const h2 = harness()
  const hungQuit = vi.fn(async () => true)
  const fallbackSupervisor = new ManagedEngineSupervisor({ ...h2, gracefulQuit: hungQuit })
  await fallbackSupervisor.start()
  const kill2 = vi.mocked(h2.children[0]!.kill)
  const stoppingHung = fallbackSupervisor.stop()
  await vi.advanceTimersByTimeAsync(2499)
  expect(hungQuit).toHaveBeenCalledTimes(1)
  expect(kill2).not.toHaveBeenCalled()
  await vi.advanceTimersByTimeAsync(1)
  await stoppingHung
  expect(kill2).toHaveBeenCalledTimes(1)
})

it('forces a stuck child through its own handle after three seconds', async () => {
  vi.useFakeTimers()
  const h = harness()
  await h.supervisor.start()
  const kill = vi.mocked(h.children[0]!.kill)
  kill.mockReturnValueOnce(true)
  const stopped = h.supervisor.stop()
  await vi.advanceTimersByTimeAsync(2999)
  expect(kill).toHaveBeenCalledTimes(1)
  await vi.advanceTimersByTimeAsync(1)
  await stopped
  expect(kill).toHaveBeenLastCalledWith('SIGKILL')
})

it('backs off after crashes and stops after three attempts within a minute', async () => {
  vi.useFakeTimers()
  const h = harness()
  await h.supervisor.restart()
  for (const ms of [1000, 3000, 5000]) {
    const n = h.children.length
    h.children.at(-1)!.emit('exit', 1)
    await vi.advanceTimersByTimeAsync(ms - 1)
    expect(h.children).toHaveLength(n)
    await vi.advanceTimersByTimeAsync(1)
    expect(h.children).toHaveLength(n + 1)
  }
  h.children.at(-1)!.emit('exit', 1)
  await vi.advanceTimersByTimeAsync(90000)
  expect(h.children).toHaveLength(4)
  expect(h.supervisor.runtimeMode).toBe('stopped')
})

it('cleans up an unready engine and cancels pending retries on shutdown', async () => {
  vi.useFakeTimers()
  const h = harness()
  h.probe.mockResolvedValue(false)
  const result = h.supervisor.start()
  await vi.advanceTimersByTimeAsync(10000)
  expect(await result).toBe(false)
  expect(h.children[0]!.kill).toHaveBeenCalledOnce()
  await h.supervisor.stop()
  await vi.advanceTimersByTimeAsync(60000)
  expect(h.children).toHaveLength(1)
})

it.each([true, false])('reuses external listener or starting service without ownership (listener=%s)', async open => {
  const h = harness()
  h.probe.mockResolvedValue(open)
  h.isServiceRunning.mockResolvedValue(true)
  await h.supervisor.start()
  expect(h.supervisor.runtimeMode).toBe('external_service')
  expect(h.supervisor.enginePid).toBeNull()
  await h.supervisor.restart()
  await h.supervisor.stop()
  expect(h.externalRestart).toHaveBeenCalledOnce()
  expect(h.spawn).not.toHaveBeenCalled()
  expect(h.bootstrap).not.toHaveBeenCalled()
})

it('does not race a listener that appears during initialization', async () => {
  const h = harness()
  h.probe.mockResolvedValueOnce(false).mockResolvedValueOnce(true)
  await h.supervisor.start()
  expect(h.supervisor.runtimeMode).toBe('external_service')
  expect(h.spawn).not.toHaveBeenCalled()
})

it('cancels a queued restart on close and serializes concurrent starts', async () => {
  const h = harness()
  await Promise.all([h.supervisor.start(), h.supervisor.start()])
  expect(h.spawn).toHaveBeenCalledOnce()
  const restarting = h.supervisor.restart()
  await h.supervisor.close()
  expect(await restarting).toBe(false)
  expect(h.spawn).toHaveBeenCalledOnce()
  expect(h.children[0]!.kill).toHaveBeenCalledOnce()
})

it('degrades without probing or writing when the binary is missing', async () => {
  const h = harness()
  h.binaryPath.mockReturnValue(null)
  expect(await h.supervisor.start()).toBe(false)
  expect(h.supervisor.runtimeMode).toBe('not_installed')
  expect(h.probe).not.toHaveBeenCalled()
  expect(h.bootstrap).not.toHaveBeenCalled()
})

it('keeps runtime and PID local, routes restart and closes owned child with Fastify', async () => {
  const h = harness()
  const { app } = fixture({ supervisor: h.supervisor })
  await h.supervisor.start()
  const url = base + '/apollo/status'
  expect((await app.inject(url)).json()).toMatchObject({ runtimeMode: 'managed_child', enginePid: 100 })
  expect((await app.inject({ url, remoteAddress })).statusCode).toBe(403)
  expect((await app.inject({ method: 'POST', url: base + '/apollo/restart' })).json()).toEqual({ restarted: true })
  expect(h.supervisor.enginePid).toBe(101)
  await app.close()
  expect(h.children[1]!.kill).toHaveBeenCalledOnce()
})

it('accepts disconnect on authenticated quit', async () => {
  const post = vi.fn().mockResolvedValueOnce({ status: true, cookie: 'auth=x' }).mockRejectedValueOnce(Error('socket hang up'))
  const client = apolloClient(temp(), post, async () => ({ username: 'u', password: 'p' }))
  expect(await client.quit()).toBe(true)
  expect(post).toHaveBeenLastCalledWith('/api/quit', {}, 'auth=x')
})

it('runs and reaps a real isolated Node stand-in across listen, reload and Fastify close', async () => {
  const dir = temp()
  const confPath = join(dir, 'stand-in.cjs')
  const file = join(dir, 'pid')
  writeFileSync(confPath, "require('node:fs').writeFileSync(__dirname + '/pid', String(process.pid)); setInterval(() => {}, 1000)")
  const probe = async () => {
    if (!existsSync(file)) return false
    try {
      process.kill(Number(readFileSync(file, 'utf8')), 0)
      return true
    } catch {
      unlinkSync(file)
      return false
    }
  }
  const supervisor = new ManagedEngineSupervisor({
    managedEngine: true, binaryPath: () => process.execPath, confPath, probe,
    bootstrap: async () => {}, isServiceRunning: async () => false, externalRestart: async () => false,
  })
  const { app } = fixture({ supervisor })
  await app.listen({ host: '127.0.0.1', port: 0 })
  await vi.waitFor(() => expect(supervisor.enginePid).toBeTruthy(), { timeout: 10000 })
  const first = supervisor.enginePid!
  expect(await supervisor.restart()).toBe(true)
  expect(() => process.kill(first, 0)).toThrow()
  const second = supervisor.enginePid!
  expect(second).not.toBe(first)
  await app.close()
  expect(() => process.kill(second, 0)).toThrow()
  expect(await supervisor.restart()).toBe(false)
  console.log('Isolated engine PIDs released:', first, second)
})

it.runIf(process.platform === 'win32')('backs up only once and preserves display and encoder during tray updates', async () => {
  const dir = temp()
  const file = join(dir, 'sunshine.conf')
  const original = 'encoder = nvenc\r\ndd_configuration_option = ensure_primary\r\nsystem_tray = enabled\r\n'
  writeFileSync(file, original)
  const apply = async () => JSON.parse(await powershell('windows-bridge.ps1', { GC_APOLLO_CONFIG_DIR: dir }, ['hide-tray']))
  const first = await apply()
  expect(first.changed).toBe(true)
  expect(readFileSync(first.backup, 'utf8')).toBe(original)
  const updated = readFileSync(file, 'utf8')
  expect(updated).toContain('encoder = nvenc')
  expect(updated).toContain('dd_configuration_option = ensure_primary')
  expect(updated).toContain('system_tray = disabled')
  expect(updated).toContain('hide_tray_controls = enabled')
  expect(await apply()).toEqual({ changed: false, backup: null })
})

it.runIf(process.platform === 'win32')('classifies managed and external hosts and previews migration without changes', async () => {
  const exe = join(process.env.SystemRoot!, 'System32/WindowsPowerShell/v1.0/powershell.exe')
  const raw = execFileSync(exe, ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-Command', String.raw`
    [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
    . .\windows-common.ps1
    @(
      Get-ApolloHostStatus $true $true @()
      Get-ApolloHostStatus $true $true @([pscustomobject]@{Name='ApolloService';State='Stopped'})
      Get-ApolloHostStatus $true $true @([pscustomobject]@{Name='ApolloService';State='Running'})
      Get-ApolloHostStatus $true $false @()
      Get-ApolloHostStatus $false $true @()
    ) | ConvertTo-Json -Compress
  `], { cwd: scripts, windowsHide: true, encoding: 'utf8' })
  expect(JSON.parse(raw)).toEqual([
    { status: 'ok', mode: '单一体托管运行中' },
    { status: 'ok', mode: '单一体托管运行中' },
    { status: 'ok', mode: '独立系统服务运行中' },
    { status: 'warn', mode: '' },
    { status: 'error', mode: '' },
  ])
  const preview = await powershell('switch-to-single-app.ps1', {}, ['-WhatIf', '-Json'])
  expect(JSON.parse(preview)).toMatchObject({ ok: true, whatIf: true, changed: false, backup: null })
  const elevatePreview = await powershell('relaunch-elevated.ps1', {}, ['-WhatIf', '-Json'])
  expect(JSON.parse(elevatePreview)).toMatchObject({ ok: true, whatIf: true, launched: false })
})
