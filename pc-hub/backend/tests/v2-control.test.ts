import { execFileSync, spawn } from 'node:child_process'
import { once } from 'node:events'
import { copyFileSync, readFileSync, existsSync, readdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it, vi } from 'vitest'
import { powershell } from '../src/core.js'
import { Games } from '../src/games/index.js'
import { createGameStatusChecker } from '../src/games/status.js'
import { base, fixture, pair, remoteAddress, temp } from './fixture.js'

describe('V2 stream stop and game window status APIs', () => {
  it('enforces shared auth on POST /stream/stop and maps unreachable Apollo to 502', async () => {
    const closeApp = vi.fn()
      .mockResolvedValueOnce(true)
      .mockResolvedValueOnce(false)
      .mockRejectedValueOnce(new Error('internal secret token'))
    const { app } = fixture({ apollo: { pin: async () => false, closeApp } })
    const url = base + '/stream/stop'

    // Unauthenticated LAN device -> 401
    expect((await app.inject({ method: 'POST', url, remoteAddress })).statusCode).toBe(401)
    expect((await app.inject({
      method: 'POST', url, remoteAddress, headers: { authorization: 'Bearer invalid' },
    })).statusCode).toBe(401)

    // Paired mobile device -> 200
    const headers = await pair(app)
    const stoppedRes = await app.inject({ method: 'POST', url, remoteAddress, headers })
    expect(stoppedRes.statusCode).toBe(200)
    expect(stoppedRes.json()).toEqual({ gameClosed: false, stopped: true })

    // Local loopback -> 200 (also accepts empty JSON object {})
    const localRes = await app.inject({ method: 'POST', url, payload: {} })
    expect(localRes.statusCode).toBe(200)
    expect(localRes.json()).toEqual({ gameClosed: false, stopped: false })

    // Rejects unexpected body fields
    expect((await app.inject({ method: 'POST', url, payload: { force: true } })).statusCode).toBe(400)

    // Apollo unreachable -> 502 without leaking upstream error details
    const errRes = await app.inject({ method: 'POST', url, remoteAddress, headers })
    expect(errRes.statusCode).toBe(502)
    expect(errRes.json()).toEqual({ error: 'apollo_unreachable' })
    expect(errRes.body).not.toContain('secret')
  })

  it('enforces auth, gameId validation, 404 lookup and stage transitions on GET /games/:gameId/status', async () => {
    const clock = () => 1_798_270_000_000
    const run = vi.fn()
      .mockResolvedValueOnce('{"running":false,"windowReady":false}')
      .mockResolvedValueOnce('{"running":true,"windowReady":false}')
      .mockResolvedValueOnce('{"running":true,"windowReady":true}')
    const games = new Games(temp(), temp(), async () => { throw Error() })
    const exe = join(temp(), 'LongshotTest.exe')
    writeFileSync(exe, '')
    const game = await games.import(exe)

    const { app } = fixture({
      now: clock,
      games,
      gameStatus: createGameStatusChecker(clock, run),
    })

    const statusUrl = base + '/games/' + game.id + '/status'

    // Unauthenticated LAN caller -> 401
    expect((await app.inject({ url: statusUrl, remoteAddress })).statusCode).toBe(401)

    const headers = await pair(app)

    // Invalid gameId format -> 400
    expect((await app.inject({ url: base + '/games/bad$id/status', remoteAddress, headers })).statusCode).toBe(400)

    // Unknown gameId -> 404
    expect((await app.inject({ url: base + '/games/game_missing_99/status', remoteAddress, headers })).statusCode).toBe(404)

    // Registered game transitions: idle -> launching -> ready
    const idle = await app.inject({ url: statusUrl, remoteAddress, headers })
    expect(idle.statusCode).toBe(200)
    expect(idle.json()).toEqual({
      gameId: game.id, running: false, windowReady: false, stage: 'idle', checkedAt: 1_798_270_000_000,
    })

    const launching = await app.inject({ url: statusUrl, remoteAddress, headers })
    expect(launching.json()).toEqual({
      gameId: game.id, running: true, windowReady: false, stage: 'launching', checkedAt: 1_798_270_000_000,
    })

    const ready = await app.inject({ url: statusUrl })
    expect(ready.json()).toEqual({
      gameId: game.id, running: true, windowReady: true, stage: 'ready', checkedAt: 1_798_270_000_000,
    })
  })

  it('bounds hung game-status probe within timeout and degrades gracefully to idle', async () => {
    const slowRunner = vi.fn((_file, _env, _args, _stdin, signal?: AbortSignal) => new Promise<string>((_res, rej) => {
      signal?.addEventListener('abort', () => rej(new Error('Timed out')))
    }))
    const checker = createGameStatusChecker(() => 12345, slowRunner, 60)
    const dir = temp()
    const exe = join(dir, 'SlowGame.exe')
    writeFileSync(exe, '')
    const game = await new Games(temp(), temp(), async () => { throw Error() }).import(exe)
    const res = await checker(game)
    expect(res).toEqual({ gameId: game.id, running: false, windowReady: false, stage: 'idle', probeFailed: true, checkedAt: 12345 })
  })

  it('exposes POST /desktop/shortcut exclusively to local callers', async () => {
    const createShortcut = vi.fn().mockResolvedValue({ shortcutPath: 'C:\\Users\\Test\\Desktop\\Game Connector.lnk', created: true })
    const { app } = fixture({ createShortcut })
    const headers = await pair(app)
    expect((await app.inject({ method: 'POST', url: base + '/desktop/shortcut', remoteAddress, headers })).statusCode).toBe(403)
    const ok = await app.inject({ method: 'POST', url: base + '/desktop/shortcut' })
    expect(ok.statusCode).toBe(200)
    expect(ok.json()).toEqual({ shortcutPath: 'C:\\Users\\Test\\Desktop\\Game Connector.lnk', created: true })
  })
})

describe.runIf(process.platform === 'win32')('Windows PowerShell bridge game-status & desktop shortcut verification', () => {
  it('probes an isolated inactive game', async () => {
    const longshotDir = temp()
    writeFileSync(join(longshotDir, 'LongshotLauncher.exe'), '')
    const games = new Games(temp(), temp(), async () => { throw Error() })
    const game = await games.import(longshotDir)
    const checker = createGameStatusChecker(() => 1_798_270_111_000)
    const status = await checker(game)
    expect(status).toEqual({
      gameId: game.id,
      running: false,
      windowReady: false,
      stage: 'idle',
      checkedAt: 1_798_270_111_000,
      windowRect: null,
    })
  })

  it('rejects untrusted, UNC, relative or non-executable parameters in windows-bridge.ps1 game-status', async () => {
    for (const [exe, dir] of [
      ['\\\\attacker\\share\\evil.exe', 'C:\\Games'],
      ['..\\relative\\game.exe', 'C:\\Games'],
      ['C:\\Games\\script.bat', 'C:\\Games'],
      ['C:\\Games\\"quote".exe', 'C:\\Games'],
      ['C:\\Games\\game.exe', '\\\\attacker\\share'],
      ['', 'C:\\Games'],
    ] as const) {
      await expect(
        powershell('windows-bridge.ps1', { GC_GAME_EXE: exe, GC_GAME_WORKDIR: dir }, ['game-status']),
      ).rejects.toThrow()
    }
  })

  it('verifies create-desktop-shortcut.ps1 -WhatIf writes nothing and real TargetDir creation is idempotent', async () => {
    const targetDir = temp()
    const whatIfOut = await powershell('create-desktop-shortcut.ps1', {}, ['-TargetDir', targetDir, '-WhatIf'])
    expect(whatIfOut).toContain('Game Connector.lnk')
    expect(readdirSync(targetDir)).toEqual([])

    const firstRaw = await powershell('create-desktop-shortcut.ps1', {}, ['-TargetDir', targetDir, '-Json'])
    const first = JSON.parse(firstRaw)
    expect(first).toMatchObject({
      shortcutPath: join(targetDir, 'Game Connector.lnk'),
      created: true,
      upToDate: true,
    })
    expect(first.targetPath).toMatch(/electron\.exe$/i)
    expect(existsSync(first.shortcutPath)).toBe(true)

    const second = JSON.parse(await powershell('create-desktop-shortcut.ps1', {}, ['-TargetDir', targetDir, '-Json']))
    expect(second).toMatchObject({
      shortcutPath: join(targetDir, 'Game Connector.lnk'),
      created: false,
      upToDate: true,
    })
  })
})

it('validates stop before closing a registered game', async () => {
  const games = new Games(temp(), temp(), async () => { throw Error() })
  const exe = join(temp(), 'Game.exe')
  writeFileSync(exe, '')
  const game = await games.import(exe)
  const closeApp = vi.fn(async () => true)
  const closeGame = vi.fn(async () => true)
  const { app } = fixture({ games, closeGame, apollo: { pin: async () => false, closeApp } })
  const req = { url: base + '/stream/stop', method: 'POST' as const, remoteAddress, payload: { gameId: game.id } }
  expect((await app.inject(req)).statusCode).toBe(401)
  const headers = await pair(app)
  expect((await app.inject({ ...req, headers, payload: { gameId: 'unknown' } })).statusCode).toBe(404)
  expect((await app.inject({ ...req, headers, payload: { gameId: '../bad' } })).statusCode).toBe(400)
  expect(closeApp).not.toHaveBeenCalled()
  expect((await app.inject({ ...req, headers })).json()).toEqual({ stopped: true, gameClosed: true })
  expect(closeGame).toHaveBeenCalledWith(game)
})

describe.runIf(process.platform === 'win32')('V3 display and close bridge', () => {
  it('writes both modes atomically and only reloads changed config locally', async () => {
    const restart = vi.fn(async () => true)
    const { app, cfg } = fixture({ apollo: { pin: async () => false, restart } })
    const file = join(cfg.apolloDir, 'sunshine.conf')
    writeFileSync(file, 'encoder = custom')
    writeFileSync(join(cfg.dataDir, 'apollo.dpapi'), 'mock')
    const url = base + '/apollo/display-mode'
    const method = 'POST'
    const headers = await pair(app)
    expect((await app.inject({ url, remoteAddress, headers })).statusCode).toBe(403)
    expect((await app.inject({ url, method, remoteAddress, headers, payload: { mode: 'virtual_only' } })).statusCode).toBe(403)
    expect((await app.inject(url)).json().rawValue).toBeNull()
    expect((await app.inject({ url, method, payload: { mode: 'bad' } })).statusCode).toBe(400)
    for (const [mode, rawValue] of [['virtual_only', 'ensure_only_display'], ['keep_physical', 'ensure_primary']]) {
      expect((await app.inject({ url, method, payload: { mode } })).json()).toEqual({ mode, changed: true, reloaded: true })
      expect((await app.inject(url)).json()).toEqual({ mode, rawValue })
    }
    expect((await app.inject({ url, method, payload: { mode: 'keep_physical' } })).json().changed).toBe(false)
    expect(restart).toHaveBeenCalledTimes(2)
    expect(readdirSync(cfg.apolloDir).filter(f => f.endsWith('.bak'))).toHaveLength(2)
    expect(readFileSync(file, 'utf8')).toContain('encoder = custom')
    expect(readFileSync(file, 'utf8')).toContain('dd_config_revert_on_disconnect = enabled')
  }, 15000)

  it('keeps display preferences idempotent and skips restart without credentials', async () => {
    const restart = vi.fn(async () => true)
    const { app, cfg } = fixture({ apollo: { pin: async () => false, restart } })
    const file = join(cfg.apolloDir, 'sunshine.conf')
    const url = base + '/apollo/display-mode'
    const method = 'POST'
    const payload = { mode: 'virtual_only' }
    expect((await app.inject({ url, method, payload })).json()).toEqual({ ...payload, changed: true, reloaded: false })
    const custom = 'dd_configuration_option=ensure_only_display\ndd_config_revert_on_disconnect=enabled\ncustom = test\n'
    writeFileSync(file, custom)
    expect((await app.inject({ url, method, payload })).json().changed).toBe(false)
    expect(readFileSync(file, 'utf8')).toBe(custom)
    expect(restart).not.toHaveBeenCalled()
    await expect(powershell('windows-bridge.ps1',
      { GC_APOLLO_CONFIG_DIR: cfg.apolloDir, GC_DISPLAY_MODE: 'bad' }, ['set-display-mode'])).rejects.toThrow()
    expect(readFileSync(file, 'utf8')).toBe(custom)
  }, 15000)

  it('closes a proven child after launcher exit, leaving an unrelated sibling untouched', async () => {
    const dir = temp()
    const exe = join(dir, 'Launcher.exe')
    const source = join(dir, 'Fixture.cs')
    // This fixture never launches the installed game or calls a real Apollo service.
    writeFileSync(source, `using System.Diagnostics;
using System.IO;
using System.Threading;
class Fixture {
    static void Main(string[] args) {
        if (args.Length == 0) {
            Process.Start(Path.GetFullPath("Child.exe"), "child");
            for (int i = 0; i < 300 && !File.Exists("close"); i++) Thread.Sleep(50);
        } else {
            File.WriteAllText(args[0], Process.GetCurrentProcess().Id.ToString());
            for (int i = 0; i < 300 && !File.Exists("cleanup"); i++) Thread.Sleep(50);
            File.Delete(args[0]);
        }
    }
}`)
    execFileSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command',
      'Add-Type -Path $env:GC_SOURCE -OutputAssembly $env:GC_FIXTURE -OutputType ConsoleApplication'],
    { windowsHide: true, env: { ...process.env, GC_FIXTURE: exe, GC_SOURCE: source } })
    copyFileSync(exe, join(dir, 'Child.exe'))
    copyFileSync(exe, join(dir, 'Other.exe'))
    const games = new Games(temp(), temp(), async () => { throw Error() })
    const game = await games.import(exe)
    const launcher = spawn(exe, [], { cwd: dir, windowsHide: true })
    const other = spawn(join(dir, 'Other.exe'), ['other'], { cwd: dir, windowsHide: true })
    const leave = once(launcher, 'exit')
    const done = once(other, 'exit')
    const closeApp = async () => {
      writeFileSync(join(dir, 'close'), '')
      await leave
      return true
    }
    try {
      const { app } = fixture({ games, apollo: { pin: async () => false, closeApp } })
      await vi.waitFor(() => {
        expect(existsSync(join(dir, 'child')) && existsSync(join(dir, 'other'))).toBe(true)
      }, { timeout: 3000 })
      const status = (await app.inject(base + '/games/' + game.id + '/status')).json()
      expect(status.running).toBe(true)
      expect(status).not.toHaveProperty('observed')
      const res = await app.inject({ method: 'POST', url: base + '/stream/stop', payload: { gameId: game.id } })
      expect(res.json()).toEqual({ stopped: true, gameClosed: true })
      expect(other.exitCode).toBeNull()
      const childPid = Number(readFileSync(join(dir, 'child'), 'utf8'))
      expect(() => process.kill(childPid, 0)).toThrow() // signal 0 checks existence only
    } finally {
      writeFileSync(join(dir, 'cleanup'), '')
      await closeApp()
      await done
      await vi.waitFor(() => {
        if (existsSync(join(dir, 'child'))) {
          const pid = Number(readFileSync(join(dir, 'child'), 'utf8'))
          expect(() => process.kill(pid, 0)).toThrow()
        }
      })
    }
  }, 20000)

  it('rejects relative paths and interpreters', async () => {
    const dir = temp()
    for (const exe of ['../x.exe', join(dir, 'cmd.exe')]) {
      await expect(powershell('windows-bridge.ps1', { GC_GAME_EXE: exe, GC_GAME_WORKDIR: dir }, ['close-game'])).rejects.toThrow()
    }
  })
})
