import { mkdirSync, readFileSync, writeFileSync, symlinkSync } from 'node:fs'
import { join } from 'node:path'
import { expect, it, vi } from 'vitest'
import { Games } from '../src/games/index.js'
import { GameConfigAdapterRegistry, LongshotTomlAdapter, patchGraphics } from '../src/games/adapters/index.js'
import { createGameStatusChecker, parseWindowRect } from '../src/games/status.js'
import { base, fixture, pair, remoteAddress, temp } from './fixture.js'

const original = '\uFEFF# test\r\n["system/graphics"]\r\noutput_res = "4K" # comment\r\nframe_rate_cap = 4\r\n' +
  'dlss = true\r\nresolution = 2\r\nsharpness = 0.75\r\nmemory_budget = 500\r\nupscaling = 1\r\n[other]\r\nframe_rate_cap = 1\r\n'
const target = { width: 1920, height: 1080, fps: 144 }

async function setup() {
  const root = temp()
  const games = new Games(root, temp(), async () => { throw Error() })
  const exe = join(root, 'LongshotLauncher.exe')
  writeFileSync(exe, '')
  const game = await games.import(exe)
  const profile = join(root, 'Longshot/data/profiles/default')
  mkdirSync(join(profile, 'settings'), { recursive: true })
  const file = join(profile, 'settings/settings.toml')
  writeFileSync(file, original)
  const state = { running: false, windowReady: false, stage: 'idle' as const, gameId: game.id, checkedAt: 1, probeFailed: false }
  const status = async () => state
  return { root, games, game, profile, file, state, status }
}

it('maps all verified caps and borderless fullscreen without changing other bytes', () => {
  for (const [fps, code] of [[30,-1],[40,8],[45,-2],[48,9],[50,10],[60,0],[72,11],[80,12],[90,1],[100,13],[120,2],[144,3],[165,4],[180,14],[240,5]] as const) {
    const added = 'ultrawide = 0\r\nframe_generation_target = ' + ([60, 72, 90, 120].indexOf(fps) + 1) + '\r\n'
    expect(patchGraphics(original, { ...target, fps, borderlessFullscreen: false })).toBe(
      original.replace('"4K"', '"1920x1080"').replace('cap = 4', 'cap = ' + code).replace('[other]', added + '[other]'))
    expect(patchGraphics(original, { ...target, fps })).toBe(
      original.replace('"4K"', '"1920x1080"').replace('cap = 4', 'cap = ' + code)
        .replace('[other]', added + 'fullscreen = true\r\nfullscreen_mode = "borderless"\r\n[other]'))
  }
  expect(patchGraphics(original, { ...target, fps: 77 })).toContain(
    'frame_rate_cap_custom = 77\r\nultrawide = 0\r\nframe_generation_target = 0\r\nfullscreen = true\r\nfullscreen_mode = "borderless"\r\n[other]')
})

it('updates the verified aspect and auto frame generation choices in place', () => {
  const src = '["system/graphics"]\nultrawide = 1 # monitor\nframe_generation_target = 4\n'
  const standard = patchGraphics(src, { width: 2560, height: 1440, fps: 144 })
  expect(standard).toContain('ultrawide = 0 # monitor\nframe_generation_target = 0\n')
  const native = patchGraphics(standard, { width: 3136, height: 1440, fps: 90 })
  expect(native).toContain('ultrawide = 1 # monitor\nframe_generation_target = 3\n')
  expect(native).toContain('output_res = "3136x1440"')
})

it('rewrites existing fullscreen = false to borderless in-place and restores original bytes bit-for-bit', async () => {
  const { game, root, games, status, file } = await setup()
  const windowedToml = '\uFEFF# user config\r\n["system/graphics"]\r\nfullscreen = false # keep comment\r\n' +
    'fullscreen_mode = "windowed"\r\noutput_res = "1728x1080"\r\nframe_rate_cap = 0\r\n[audio]\r\nmaster = 80\r\n'
  writeFileSync(file, windowedToml)
  const reg = new GameConfigAdapterRegistry(root, () => games.list(), status)
  const res = await reg.prepareForStream(game, target)
  expect(res).toMatchObject({
    applied: true,
    adapterId: 'longshot-toml',
    appliedSettings: { outputRes: '1920x1080', fps: 144, borderlessFullscreen: true },
  })
  const adapted = readFileSync(file, 'utf8')
  expect(adapted).toContain('fullscreen = true # keep comment\r\n')
  expect(adapted).toContain('fullscreen_mode = "borderless"\r\n')
  expect(adapted).toContain('output_res = "1920x1080"\r\n')
  expect(adapted).toContain('frame_rate_cap = 3\r\n')
  expect((await reg.restoreForGame(game.id)).restored).toBe(true)
  expect(Buffer.compare(readFileSync(file), Buffer.from(windowedToml, 'utf8'))).toBe(0)
})

it('uses fallback and quoted profiles and rejects traversal and junctions', async () => {
  const { game, file, profile, root } = await setup()
  const adapter = new LongshotTomlAdapter()
  expect(adapter.detect(game)?.targetPath).toBe(file)
  const detect = (path: string) => adapter.detect({ ...game, args: '--play x --profile "' + path + '"' })
  expect(detect(profile)?.targetPath).toBe(file)
  expect(detect(profile + '/child/..')).toBeNull()
  const link = join(root, 'alias')
  symlinkSync(profile, link, 'junction')
  expect(detect(link)).toBeNull()
})

it('keeps the first backup across retries, running games and failed probes, recovers on startup', async () => {
  const { game, root, games, status, file, state } = await setup()
  const registry = () => new GameConfigAdapterRegistry(root, () => games.list(), status)
  const reg = registry()
  state.running = true
  expect((await reg.prepareForStream(game, target)).reason).toBe('game_already_running')
  expect(reg.pending(game.id)).toBe(false)
  state.running = false
  expect((await reg.prepareForStream(game, { ...target, fps: 77 })).applied).toBe(true)
  await reg.prepareForStream(game, target)
  expect(readFileSync(file, 'utf8')).toBe(patchGraphics(original, target))
  state.probeFailed = true
  await registry().restoreAllPending()
  expect(reg.pending(game.id)).toBe(true)
  state.probeFailed = false
  await registry().restoreAllPending()
  expect(readFileSync(file, 'utf8')).toBe(original)
  expect(reg.pending(game.id)).toBe(false)
})

it('requires pairing and strict inputs, restores on idle, stop and local fallback', async () => {
  const { game, games, status, file } = await setup()
  const { app } = fixture({ games, gameStatus: status, apollo: { pin: async () => true, closeApp: async () => true } })
  const url = base + '/stream/prepare'
  const payload = { ...target, gameId: game.id }
  const method = 'POST'
  expect((await app.inject({ url, method, payload, remoteAddress })).statusCode).toBe(401)
  const headers = await pair(app)
  const prepare = (patch = {}) => app.inject({ url, method, headers, remoteAddress, payload: { ...payload, ...patch } })
  for (const bad of [{ width: 641 }, { height: 2162 }, { fps: 29 }, { fps: 241 }, { path: file }])
    expect((await prepare(bad)).statusCode).toBe(400)
  expect((await prepare({ gameId: 'unknown' })).statusCode).toBe(404)
  const path = base + '/games/' + game.id
  for (const trigger of ['/status', '/restore-config', '/stream/stop']) {
    expect((await prepare()).json().applied).toBe(true)
    expect((await app.inject(base + '/games')).json()[0].configAdapter.backupPending).toBe(true)
    await app.inject(path + '/status?launching=1')
    expect(readFileSync(file, 'utf8')).not.toBe(original)
    if (trigger === '/status') await app.inject(path + trigger)
    else if (trigger === '/stream/stop') await app.inject({ method, url: base + trigger })
    else {
      expect((await app.inject({ url: path + trigger, method, headers, remoteAddress })).statusCode).toBe(403)
      await app.inject({ url: path + trigger, method })
    }
    expect(readFileSync(file, 'utf8')).toBe(original)
  }
  games.edit(game.id, { adaptGameConfig: false })
  expect((await prepare()).json().reason).toBe('disabled')
})

it('waits for both Apollo and the game to exit before restoring a disconnected stream backup', async () => {
  const { game, games, status, file, state } = await setup()
  let busy: boolean | null = true
  let attached = true
  const { app } = fixture({
    games, gameStatus: status, displayWatchdog: true, gpuProbe: async () => '',
    apollo: { pin: async () => true, isStreamBusy: async () => busy },
    displayRunner: async (_script, _env, args) => {
      if (args?.[0] === 'restore-single-physical') attached = false
      if (args?.[0] === 'relocate-game-to-virtual') return '{"running":true,"gameOnVirtualDisplay":true}'
      return JSON.stringify(attached ? {
        topology: 'extended', physicalActive: true, virtualActive: true, virtualIsPrimary: true, clonedWithPhysical: false,
        virtualDisplayWidth: target.width, virtualDisplayHeight: target.height, virtualDisplayHz: target.fps,
      } : { topology: 'single_physical', physicalActive: true, virtualActive: false })
    },
  })
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'] })
  try {
    await app.listen({ host: '127.0.0.1', port: 0 })
    const mode = base + '/apollo/display-mode'
    expect((await app.inject(mode)).json().watchdogActive).toBe(true)
    const payload = { ...target, gameId: game.id }
    expect((await app.inject({ method: 'POST', url: base + '/stream/prepare', payload })).json().applied).toBe(true)
    await app.inject(base + '/games/' + game.id + '/status')
    expect(attached).toBe(true)
    state.running = true
    await vi.advanceTimersByTimeAsync(4000)
    busy = false
    await vi.advanceTimersByTimeAsync(16_000)
    // The first idle sample arrives after 4 s. Only the next poll clears the 15 s grace.
    expect(attached).toBe(true)
    await vi.advanceTimersByTimeAsync(4000)
    expect(attached).toBe(false)
    expect((await app.inject(mode)).json().autoReclaimedAt).toBe(Date.now())
    expect((await app.inject(base + '/host/telemetry')).json().activeGame).toBeNull()
    state.running = false
    busy = null
    await vi.advanceTimersByTimeAsync(10_000)
    busy = false
    state.probeFailed = true
    await vi.advanceTimersByTimeAsync(10_000)
    expect(readFileSync(file, 'utf8')).toBe(patchGraphics(original, target))
    state.probeFailed = false
    await vi.advanceTimersByTimeAsync(10_000)
    expect(readFileSync(file, 'utf8')).toBe(original)
    expect((await app.inject(base + '/games')).json()[0].configAdapter.backupPending).toBe(false)
  } finally {
    vi.useRealTimers()
    await app.close()
  }
})

it('clamps client rectangles and rejects invalid geometry', async () => {
  const { game } = await setup()
  const windowRect = { left: -.1, top: 0, right: 1.3, bottom: 1, clientWidth: 900, clientHeight: 600, monitorWidth: 800, monitorHeight: 600 }
  const check = createGameStatusChecker(Date.now, async () => JSON.stringify({ running: true, windowReady: true, windowRect }))
  expect((await check(game)).windowRect).toMatchObject({ left: 0, right: 1, fullscreen: true })
  expect(parseWindowRect({ ...windowRect, top: 1 })).toBeNull()
  expect(parseWindowRect({ ...windowRect, right: NaN })).toBeNull()
})
