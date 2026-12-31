import { execFile } from 'node:child_process'
import { existsSync, readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { afterEach, expect, it, vi } from 'vitest'
import { encodingProfiles, readApolloNetworkMode, readEncodingProfile } from '../src/apollo/encoding.js'
import { ManagedEngineSupervisor } from '../src/apollo/supervisor.js'
import { powershell, scripts } from '../src/core.js'
import { Games } from '../src/games/index.js'
import { parseGpu, Telemetry } from '../src/telemetry/index.js'
import { base, fixture, pair, remoteAddress, temp } from './fixture.js'

afterEach(() => vi.useRealTimers())

it('recognizes legacy LAN configs, but requires all WAN anti-burst settings together', () => {
  const dir = temp()
  const file = join(dir, 'sunshine.conf')
  const common = 'encoder = nvenc\nhevc_mode = 3\nmin_threads = 2\n'
  const presets = [
    ['ultra_low_latency', '1', 'disabled', 'disabled'],
    ['balanced_2k144', '2', 'quarter_res', 'disabled'],
    ['cinema_hq', '4', 'quarter_res', 'enabled'],
  ] as const
  for (const [profile, preset, passes, aq] of presets) {
    const base = common + 'nvenc_preset = ' + preset + '\nnvenc_twopass = ' + passes + '\nnvenc_spatial_aq = ' + aq + '\n'
    for (const extra of ['', 'nvenc_vbv_increase = 0\n', 'nvenc_intra_refresh = disabled\n']) {
      writeFileSync(file, base + 'fec_percentage = 20\n' + extra)
      expect(readEncodingProfile(dir)).toBe(profile)
    }
    for (const extra of ['fec_percentage = 20\nnvenc_vbv_increase = 5', 'fec_percentage = 20\nnvenc_intra_refresh = enabled',
      'fec_percentage = 30\nnvenc_intra_refresh = enabled', 'fec_percentage = 30\nnvenc_vbv_increase = 0',
      'fec_percentage = 20\nnvenc_vbv_increase = 0\nnvenc_vbv_increase = 0']) {
      writeFileSync(file, base + extra)
      expect(readEncodingProfile(dir)).toBeNull()
    }
    writeFileSync(file, base + 'fec_percentage = 30\nnvenc_vbv_increase = 0\nnvenc_intra_refresh = enabled\n')
    expect(readEncodingProfile(dir)).toBe(profile === 'balanced_2k144' ? 'wan_stable' : null)
  }
})

it('applies all four NVENC presets atomically to disposable configs and keeps unrelated lines', async () => {
  const dir = temp()
  const conf = join(dir, 'sunshine.conf')
  const state = join(dir, 'sunshine_state.json')
  const other = '# unchanged\nport = 47989\n\n dd_configuration_option = ensure_primary\n'
  writeFileSync(conf, '\uFEFF' + other + 'Encoder = software\nencoder = nvenc\nmin_threads = 1\n')
  writeFileSync(state, 'fixture pairings')
  expect(readEncodingProfile(dir)).toBeNull()
  for (const profile of [...encodingProfiles, 'balanced_2k144']) {
    const before = readFileSync(conf)
    const select = async () => JSON.parse(await powershell('windows-bridge.ps1',
      { GC_APOLLO_CONFIG_DIR: dir, GC_ENCODING_PROFILE: profile }, ['set-encoding-profile']))
    const applied = await select()
    expect(applied.changed).toBe(true)
    expect(readFileSync(applied.backup)).toEqual(before)
    expect(readFileSync(conf, 'utf8').startsWith('\uFEFF' + other)).toBe(true)
    expect(readEncodingProfile(dir)).toBe(profile)
    const appliedText = readFileSync(conf, 'utf8')
    expect(appliedText).toContain('nvenc_vbv_increase = 0\n')
    expect(appliedText).toContain('nvenc_intra_refresh = ' + (profile === 'wan_stable' ? 'enabled' : 'disabled') + '\n')
    expect(appliedText).toContain('fec_percentage = ' + (profile === 'wan_stable' ? '30' : '20') + '\n')
    expect(await select()).toEqual({ changed: false, backup: null })
  }
  expect(readFileSync(state, 'utf8')).toBe('fixture pairings')
  await expect(powershell('windows-bridge.ps1', { GC_APOLLO_CONFIG_DIR: dir, GC_ENCODING_PROFILE: 'invalid' },
    ['set-encoding-profile'])).rejects.toThrow()
}, 35000)

it('reads network mode conservatively for missing, commented, duplicate or unknown values', () => {
  const dir = temp()
  const off = { ipv6Enabled: false, upnpEnabled: false }
  expect(readApolloNetworkMode(dir)).toEqual(off)
  const conf = join(dir, 'sunshine.conf')
  writeFileSync(conf, '# address_family = both\nupnp = true\n')
  expect(readApolloNetworkMode(dir)).toEqual(off)
  writeFileSync(conf, '\uFEFF Address_Family = both # dual stack\r\nUPNP = enabled\r\n')
  expect(readApolloNetworkMode(dir)).toEqual({ ipv6Enabled: true, upnpEnabled: true })
  writeFileSync(conf, 'address_family = both\naddress_family = ipv4\nupnp = enabled\nupnp = enabled\n')
  expect(readApolloNetworkMode(dir)).toEqual(off)
})

it('rejects network mode changes outside the desktop and validates strict partial bodies before writing', async () => {
  const runner = vi.fn<typeof powershell>().mockRejectedValue(Error('private detail'))
  const { app } = fixture({ encodingRunner: runner })
  const url = base + '/apollo/network-mode'
  const headers = await pair(app)
  const request = { method: 'POST' as const, url, payload: { ipv6Enabled: true } }
  expect((await app.inject({ url, remoteAddress, headers })).statusCode).toBe(403)
  expect((await app.inject({ ...request, remoteAddress, headers })).statusCode).toBe(403)
  for (const payload of [{}, { ipv6Enabled: 'true' }, { upnpEnabled: 1 }, { upnpEnabled: null }, { extra: 1 },
    { ipv6Enabled: true, address_family: 'both' }]) {
    expect((await app.inject({ ...request, payload })).statusCode).toBe(400)
  }
  expect((await app.inject({ ...request, url: url + '?x=1' })).statusCode).toBe(400)
  expect(runner).not.toHaveBeenCalled()
  const failure = await app.inject(request)
  expect(failure.statusCode).toBe(502)
  expect(failure.json()).toEqual({ error: 'network_mode_failed' })
})

it('patches only requested Apollo keys via the bridge, backs up originals and reloads only after changes', async () => {
  const supervisor = new ManagedEngineSupervisor({
    managedEngine: false, binaryPath: () => 'mock-engine.exe', confPath: '', isServiceRunning: async () => false,
    probe: async () => true, externalRestart: async () => true, bootstrap: async () => {},
  })
  await supervisor.start()
  const reload = vi.spyOn(supervisor, 'reload')
  const { app, cfg } = fixture({ supervisor })
  const url = base + '/apollo/network-mode'
  const conf = join(cfg.apolloDir, 'sunshine.conf')
  const other = '\uFEFF# link\nencoder = software\n\n system_tray = enabled\n'
  const before = other + 'upnp = enabled # preserved\naddress_family = ipv4\n'
  writeFileSync(conf, before)
  expect((await app.inject(url)).json()).toEqual({ ipv6Enabled: false, upnpEnabled: true })
  const post = async (payload: object) => (await app.inject({ method: 'POST', url, payload })).json()
  expect(await post({ ipv6Enabled: true })).toEqual({ ipv6Enabled: true, upnpEnabled: true, changed: true, reloaded: true })
  expect(readFileSync(conf, 'utf8')).toBe(other + 'upnp = enabled # preserved\naddress_family = both\n')
  expect(await post({ ipv6Enabled: true })).toMatchObject({ changed: false, reloaded: false })
  expect(reload).toHaveBeenCalledTimes(1)
  const backups = readdirSync(cfg.apolloDir).filter(name => name.endsWith('.bak'))
  expect(backups).toHaveLength(1)
  expect(readFileSync(join(cfg.apolloDir, backups[0]!), 'utf8')).toBe(before)
  reload.mockRejectedValueOnce(Error('unavailable'))
  expect(await post({ upnpEnabled: false })).toEqual({ ipv6Enabled: true, upnpEnabled: false, changed: true, reloaded: false })
  expect(await post({ ipv6Enabled: false, upnpEnabled: true })).toEqual({
    ipv6Enabled: false, upnpEnabled: true, changed: true, reloaded: true,
  })
  expect(readFileSync(conf, 'utf8')).toBe(other + 'address_family = ipv4\nupnp = enabled\n')
  expect(reload).toHaveBeenCalledTimes(3)
  for (const env of [{ GC_ADDRESS_FAMILY: '', GC_UPNP: '' }, { GC_ADDRESS_FAMILY: 'ipv6', GC_UPNP: 'enabled' },
    { GC_ADDRESS_FAMILY: 'ipv4', GC_UPNP: 'yes' }]) {
    await expect(powershell('windows-bridge.ps1', { GC_APOLLO_CONFIG_DIR: cfg.apolloDir, ...env },
      ['set-network-mode'])).rejects.toThrow()
  }
  expect(readFileSync(conf, 'utf8')).toBe(other + 'address_family = ipv4\nupnp = enabled\n')
  expect(readdirSync(cfg.apolloDir).some(name => name.endsWith('.tmp'))).toBe(false)
}, 30000)

it('authorizes encoding changes locally, validates input, and reloads only after a change', async () => {
  const runner = vi.fn<typeof powershell>().mockResolvedValueOnce('{"changed":true}').mockResolvedValueOnce('{"changed":false}')
  const supervisor = new ManagedEngineSupervisor({
    managedEngine: false, binaryPath: () => 'mock-engine.exe', confPath: '', isServiceRunning: async () => false,
    probe: async () => true,
    externalRestart: vi.fn(async () => true), gracefulQuit: async () => false, bootstrap: async () => {},
  })
  await supervisor.start()
  const restart = vi.spyOn(supervisor, 'restart')
  const { app, cfg } = fixture({ encodingRunner: runner, supervisor })
  const url = base + '/apollo/encoding-profile'
  const payload = { profile: 'balanced_2k144' }
  expect((await app.inject({ url })).json()).toEqual({ profile: null })
  expect((await app.inject({ method: 'POST', url, payload, remoteAddress, headers: await pair(app) })).statusCode).toBe(403)
  expect((await app.inject({ method: 'POST', url, payload: { ...payload, extra: true } })).statusCode).toBe(400)
  expect((await app.inject({ method: 'POST', url, payload })).json()).toEqual({ ...payload, changed: true, reloaded: true })
  expect((await app.inject({ method: 'POST', url, payload })).json()).toEqual({ ...payload, changed: false, reloaded: false })
  expect(runner).toHaveBeenCalledWith('windows-bridge.ps1', {
    GC_APOLLO_CONFIG_DIR: cfg.apolloDir, GC_ENCODING_PROFILE: payload.profile,
  }, ['set-encoding-profile'])
  expect(restart).toHaveBeenCalledTimes(1)
  expect(restart).toHaveBeenCalledWith(true)
})

it('serializes simultaneous PowerShell network, profile and display patches to the same disposable file', async () => {
  const dir = temp()
  const conf = join(dir, 'sunshine.conf')
  writeFileSync(conf, 'port = 47989\ndd_configuration_option = ensure_primary\n')
  const baseEnv = { GC_APOLLO_CONFIG_DIR: dir }
  await Promise.all([
    powershell('windows-bridge.ps1', { ...baseEnv, GC_ENCODING_PROFILE: 'ultra_low_latency' }, ['set-encoding-profile']),
    powershell('windows-bridge.ps1', { ...baseEnv, GC_DISPLAY_MODE: 'virtual_only' }, ['set-display-mode']),
    powershell('windows-bridge.ps1', { ...baseEnv, GC_ADDRESS_FAMILY: 'both', GC_UPNP: 'disabled' }, ['set-network-mode']),
  ])
  expect(readEncodingProfile(dir)).toBe('ultra_low_latency')
  expect(readApolloNetworkMode(dir)).toEqual({ ipv6Enabled: true, upnpEnabled: false })
  expect(readFileSync(conf, 'utf8')).toMatch(/dd_configuration_option = ensure_only_display/)
  expect(readFileSync(conf, 'utf8')).toContain('port = 47989')
}, 15000)

it('saves a profile while the engine is stopped without starting it or bootstrapping pairing state', async () => {
  const bootstrap = vi.fn(async () => {})
  const supervisor = new ManagedEngineSupervisor({
    managedEngine: true, binaryPath: () => 'mock-engine.exe', confPath: '', probe: async () => false,
    isServiceRunning: async () => false, externalRestart: async () => false, bootstrap,
  })
  const { app } = fixture({ supervisor, encodingRunner: async () => '{"changed":true}' })
  const result = await app.inject({ method: 'POST', url: base + '/apollo/encoding-profile', payload: { profile: 'cinema_hq' } })
  expect(result.json()).toEqual({ profile: 'cinema_hq', changed: true, reloaded: false })
  expect(bootstrap).not.toHaveBeenCalled()
})

it('validates GPU samples and accepts the first usable GPU', () => {
  expect(parseGpu('Broken, N/A, 45, 500, 6144\nRTX 3060, 42, 49, 900, 6144')).toEqual({
    name: 'RTX 3060', utilPercent: 42, tempC: 49, vramUsedMb: 900, vramTotalMb: 6144,
  })
  expect(parseGpu('NVIDIA GeForce RTX 3060 Laptop GPU, 8, 36.00, 1906, 6144')).toEqual({
    name: 'NVIDIA GeForce RTX 3060 Laptop GPU', utilPercent: 8, tempC: 36, vramUsedMb: 1906, vramTotalMb: 6144,
  })
  expect(parseGpu('RTX 3060, 42.4, 49.6, 900.2, 6144.0')).toEqual({
    name: 'RTX 3060', utilPercent: 42, tempC: 50, vramUsedMb: 900, vramTotalMb: 6144,
  })
  for (const sample of ['RTX, 101, 40, 10, 50', 'RTX, 100.1, 40, 10, 50', 'RTX, 1, 900, 10, 50', 'RTX, 1, 40, 60, 50', 'Nothing'])
    expect(parseGpu(sample)).toBeNull()
})

it('coalesces concurrent CPU, display and GPU sampling and caches through 1999 ms', async () => {
  let now = 1000
  const gpu = vi.fn(async () => 'RTX, 42, 49, 900, 6144')
  const display = vi.fn(async () => ({ topology: 'extended' as const, virtualDisplayHz: 144 }))
  const telemetry = new Telemetry({ now: () => now, display, gpu, profile: () => 'cinema_hq', activeGame: () => null })
  const first = telemetry.read()
  expect(telemetry.read()).toBe(first)
  const snapshot = await first
  expect(snapshot).toMatchObject({ encodingProfile: 'cinema_hq', display: { topology: 'extended', virtualDisplayHz: 144 } })
  expect(snapshot.memory.totalMb).toBeGreaterThan(0)
  expect(snapshot.memory.usedMb).toBeLessThanOrEqual(snapshot.memory.totalMb)
  now += 1999
  expect(await telemetry.read()).toBe(snapshot)
  now++
  expect(await telemetry.read()).not.toBe(snapshot)
  expect(gpu).toHaveBeenCalledTimes(2)
  expect(display).toHaveBeenCalledTimes(2)
  telemetry.invalidate()
  await telemetry.read()
  expect(gpu).toHaveBeenCalledTimes(3)
})

it('falls back safely when nvidia-smi is unavailable or exceeds its strict deadline', async () => {
  const display = async () => { throw Error() }
  const deps = { display, profile: () => null, activeGame: () => null }
  expect(await new Telemetry({ ...deps, gpu: async () => { throw Error('ENOENT') } }).read())
    .toMatchObject({ gpu: null, display: { topology: 'unknown' } })
  const start = performance.now()
  let signal: AbortSignal | undefined
  const hung = new Telemetry({ ...deps, gpu: abort => { signal = abort; return new Promise(() => {}) } })
  expect((await hung.read()).gpu).toBeNull()
  expect(signal?.aborted).toBe(true)
  expect(performance.now() - start).toBeLessThan(2300)
})

it('shares ping and telemetry with paired devices and keeps ping independent of heavy probes', async () => {
  const gpu = vi.fn(async () => 'RTX, 10, 40, 100, 450')
  const { app } = fixture({ now: () => 12345, gpuProbe: gpu })
  const ping = base + '/network/ping'
  const telemetry = base + '/host/telemetry'
  for (const url of [ping, telemetry]) expect((await app.inject({ url, remoteAddress })).statusCode).toBe(401)
  const headers = await pair(app)
  for (const request of [{}, { remoteAddress, headers }]) {
    expect((await app.inject({ url: ping, ...request })).json()).toEqual({ ok: true, serverTimeMs: 12345 })
  }
  expect(gpu).not.toHaveBeenCalled()
  expect((await app.inject({ url: telemetry, remoteAddress, headers })).json()).toMatchObject({
    activeGame: null, encodingProfile: null, gpu: { name: 'RTX' },
  })
  expect((await app.inject({ url: telemetry })).statusCode).toBe(200)
  expect(gpu).toHaveBeenCalledTimes(1)
})

it('tracks successful stream prepare on legacy rows and sorts by recency', async () => {
  const dir = temp()
  const games = new Games(dir, temp(), async () => { throw Error() })
  const source = join(dir, 'first.exe')
  const second = join(dir, 'second.exe')
  writeFileSync(source, '')
  writeFileSync(second, '')
  const firstGame = await games.import(source)
  const secondGame = await games.import(second)
  expect(firstGame.playCount).toBeUndefined()
  let now = 30_000
  const { app, cfg } = fixture({ games, now: () => now, gpuProbe: async () => '' })
  writeFileSync(join(cfg.apolloDir, 'sunshine.conf'), 'dd_configuration_option = ensure_only_display')
  const prepare = (gameId: string) => app.inject({ method: 'POST', url: base + '/stream/prepare',
    payload: { gameId, width: 2560, height: 1440, fps: 144 } })
  expect((await prepare(secondGame.id)).statusCode).toBe(200)
  expect((await prepare(firstGame.id)).statusCode).toBe(200)
  now++
  expect((await prepare(secondGame.id)).statusCode).toBe(200)
  expect((await prepare('missing')).statusCode).toBe(404)
  expect((await app.inject({ url: base + '/games' })).json().map((game: { id: string; lastPlayedAt: number; playCount: number }) =>
    [game.id, game.lastPlayedAt, game.playCount])).toEqual([[secondGame.id, now, 2], [firstGame.id, now - 1, 1]])
  expect((await app.inject({ url: base + '/host/telemetry' })).json().activeGame)
    .toEqual({ id: secondGame.id, name: secondGame.name })
})

it('restores the physical display with no stream present, locally only, and verifies the result', async () => {
  const run = vi.fn<typeof powershell>().mockResolvedValueOnce('{"topology":"single_physical","physicalActive":true,"virtualActive":false}')
    .mockResolvedValueOnce('{"topology":"extended","physicalActive":true,"virtualActive":true}')
  const { app } = fixture({ displayRunner: run })
  const url = base + '/display/restore'
  expect((await app.inject({ method: 'POST', url, payload: { unsafe: true } })).statusCode).toBe(400)
  expect((await app.inject({ method: 'POST', url, remoteAddress, headers: await pair(app) })).statusCode).toBe(403)
  expect(run).not.toHaveBeenCalled()
  expect((await app.inject({ method: 'POST', url })).json()).toEqual({ ok: true, topology: 'single_physical' })
  expect(run.mock.calls[0]?.[2]).toEqual(['restore-single-physical'])
  expect((await app.inject({ method: 'POST', url })).statusCode).toBe(502)
})

it.each(['-Install', '-Uninstall'])('previews scheduled task %s without referencing Task Scheduler', async flag => {
  const report = await new Promise<string>((resolve, reject) => {
    execFile('powershell.exe', ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File',
      join(scripts, 'setup-autostart.ps1'), flag, '-WhatIf', '-Json'], { windowsHide: true, timeout: 8000 },
    (error, output) => error ? reject(error) : resolve(output))
  })
  expect(JSON.parse(report)).toMatchObject({
    ok: true, taskName: 'GameConnectorElevatedAutostart', action: flag.slice(1),
    whatIf: true, changed: false, installed: null, runLevel: 'Highest',
  })
  expect(existsSync(join(scripts, 'setup-autostart.ps1'))).toBe(true)
})
