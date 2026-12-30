import { writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { afterEach, expect, it, vi } from 'vitest'
import { ExtendedDisplayGuard } from '../src/display/topology.js'
import type { powershell } from '../src/core.js'
import { Games } from '../src/games/index.js'
import { base, fixture, pair, remoteAddress, temp } from './fixture.js'

const target = { width: 2560, height: 1440, fps: 144 }
const extended = {
  topology: 'extended', physicalActive: true, virtualActive: true, virtualIsPrimary: true,
  clonedWithPhysical: false, virtualDisplayWidth: 2560, virtualDisplayHeight: 1440, virtualDisplayHz: 144,
}
const clone = { ...extended, topology: 'cloned', virtualIsPrimary: false, clonedWithPhysical: true }
const laptop = { topology: 'single_physical', physicalActive: true, virtualActive: false }
const ensure = 'ensure-extended-display'
const restore = 'restore-physical-primary'
const single = 'restore-single-physical'
const move = 'relocate-game-to-virtual'
const probe = 'display-topology'
const repair = base + '/display/ensure-isolated'

async function setup() {
  const dir = temp()
  const games = new Games(dir, temp(), async () => { throw Error() })
  const exe = join(dir, 'Game.exe')
  writeFileSync(exe, '')
  const game = await games.import(exe)
  const state = { screen: clone as object, ready: true, fail: false }
  const calls: string[] = []
  const run = vi.fn<typeof powershell>(async (_file, _env, args) => {
    const op = args![0]!
    calls.push(op)
    if (state.fail) throw Error('probe failed')
    if (op === ensure) state.screen = extended
    if (op === restore) state.screen = laptop
    return JSON.stringify(op === move ? { running: state.ready, gameOnVirtualDisplay: state.ready } : state.screen)
  })
  const status = { gameId: game.id, running: true, windowReady: true, checkedAt: 1,
    stage: 'ready' as const, gameOnVirtualDisplay: true, probeFailed: false }
  const { app, cfg } = fixture({ games, displayRunner: run, gameStatus: async () => status,
    apollo: { pin: async () => true, closeApp: async () => true } })
  const payload = { gameId: game.id, ...target }
  const prepare = () => app.inject({ method: 'POST', url: base + '/stream/prepare', payload })
  return { game, state, calls, run, status, app, cfg, payload, prepare }
}

afterEach(() => { vi.useRealTimers() })

async function watched() {
  const { game, state, run, calls, status } = await setup()
  vi.useFakeTimers()
  state.screen = extended
  const busy = vi.fn<() => Promise<boolean | null>>().mockResolvedValue(true)
  const exit = vi.fn(async () => undefined)
  const orphan = vi.fn(async () => undefined)
  const guard = new ExtendedDisplayGuard(run, async () => status, exit, {
    isStreamBusy: busy, onOrphanReclaim: orphan, watchIntervalMs: 40, disconnectGraceMs: 120,
    orphanIntervalMs: 100, orphanConfirmCount: 2,
  })
  const original = run.getMockImplementation()!
  run.mockImplementation(async (...args) => {
    if (args[2]?.[0] === single) state.screen = laptop
    return original(...args)
  })
  return { game, state, guard, busy, status, exit, orphan, calls, run }
}

it('defaults to 15 seconds of confirmed idle after a stream and resets grace on unknown state', async () => {
  const { game, run, calls, state, status } = await setup()
  vi.useFakeTimers()
  state.screen = extended
  const busy = vi.fn<() => Promise<boolean | null>>().mockResolvedValue(true)
  const guard = new ExtendedDisplayGuard(run, async () => status, undefined, {
    isStreamBusy: busy, watchIntervalMs: 1000,
  })
  await guard.start(game, target, true)
  await vi.advanceTimersByTimeAsync(40_000)
  busy.mockResolvedValue(false)
  await vi.advanceTimersByTimeAsync(15_000)
  busy.mockResolvedValueOnce(null)
  await vi.advanceTimersByTimeAsync(16_999)
  expect(calls).toEqual([probe, move])
  await vi.advanceTimersByTimeAsync(1)
  expect(calls).toContain(single)
  await guard.close()
})

it('defaults to three consecutive orphan checks plus an idle recheck under the display lock', async () => {
  const { run, calls, state } = await setup()
  vi.useFakeTimers()
  state.screen = extended
  const busy = vi.fn<() => Promise<boolean | null>>().mockResolvedValue(null)
  const guard = new ExtendedDisplayGuard(run, undefined, undefined, { isStreamBusy: busy })
  guard.startWatchdog()
  await vi.advanceTimersByTimeAsync(40_000)
  expect(calls).toEqual([])
  busy.mockResolvedValue(false)
  await vi.advanceTimersByTimeAsync(29_999)
  expect(calls).toEqual([probe, probe])
  busy.mockResolvedValueOnce(false).mockResolvedValueOnce(null)
  await vi.advanceTimersByTimeAsync(30_000)
  expect(calls).toEqual(Array(5).fill(probe))
  await vi.advanceTimersByTimeAsync(1)
  expect(calls).toContain(single)
  await guard.close()
})

it('reclaims an already-primary SudoVDA after sustained disconnect even while the game runs', async () => {
  const { game, guard, busy, exit, calls } = await watched()
  await guard.start(game, target, true)
  await vi.advanceTimersByTimeAsync(40)
  expect(calls).toEqual([probe, move])
  busy.mockResolvedValue(false)
  await vi.advanceTimersByTimeAsync(159)
  expect(calls).toEqual([probe, move])
  await vi.advanceTimersByTimeAsync(1)
  expect(calls.at(-1)).toBe(single)
  expect(await guard.read()).toMatchObject({ ...laptop, autoReclaimedAt: Date.now() })
  expect(exit).toHaveBeenCalledWith(game.id)
  await vi.advanceTimersByTimeAsync(400)
  expect(exit).toHaveBeenCalledTimes(1)
  await guard.close()
})

it('cancels disconnect grace on reconnect or uncertainty and defers game exit while Apollo is busy or unknown', async () => {
  const { game, guard, busy, status, exit, calls } = await watched()
  await guard.start(game, target, true)
  await vi.advanceTimersByTimeAsync(40)
  for (const value of [true, null]) {
    busy.mockResolvedValue(false)
    await vi.advanceTimersByTimeAsync(150)
    busy.mockResolvedValue(value)
    await vi.advanceTimersByTimeAsync(50)
  }
  status.running = false
  await vi.advanceTimersByTimeAsync(120)
  busy.mockResolvedValue(true)
  await vi.advanceTimersByTimeAsync(200)
  expect(calls).toEqual([probe, move])
  expect(exit).not.toHaveBeenCalled()
  busy.mockResolvedValue(false)
  await vi.advanceTimersByTimeAsync(40)
  expect(calls.at(-1)).toBe(single)
  expect(exit).toHaveBeenCalledWith(game.id)
  await guard.close()
})

it('waits for the launch deadline before starting grace when Apollo has never been busy', async () => {
  const { game, guard, busy, exit, calls } = await watched()
  busy.mockResolvedValue(false)
  await guard.start(game, target, true)
  await vi.advanceTimersByTimeAsync(20_119)
  expect(calls).toEqual([probe, move])
  await vi.advanceTimersByTimeAsync(1)
  expect(exit).toHaveBeenCalledWith(game.id)
  await guard.close()
})

it('honors a custom two-observation threshold and confirms idle again under the display lock', async () => {
  const { guard, busy, orphan, calls } = await watched()
  busy.mockResolvedValue(false)
  guard.startWatchdog()
  guard.startWatchdog()
  await vi.advanceTimersByTimeAsync(199)
  expect(calls).toEqual([probe])
  await vi.advanceTimersByTimeAsync(1)
  expect(busy).toHaveBeenCalledTimes(3)
  expect(calls).toEqual([probe, probe, single])
  expect(orphan).toHaveBeenCalledTimes(1)
  expect(await guard.read()).toMatchObject({ ...laptop, autoReclaimedAt: Date.now() })
  await guard.close()
  await vi.advanceTimersByTimeAsync(500)
  expect(busy).toHaveBeenCalledTimes(3)
})

it('resets orphan confirmation on busy, unknown, failed probes or a missing physical or virtual display', async () => {
  const { guard, busy, orphan, state, calls } = await watched()
  guard.startWatchdog()
  busy.mockResolvedValue(false)
  for (const value of [true, null]) {
    await vi.advanceTimersByTimeAsync(100)
    busy.mockResolvedValueOnce(value)
    await vi.advanceTimersByTimeAsync(100)
  }
  await vi.advanceTimersByTimeAsync(100)
  busy.mockRejectedValueOnce(Error('offline'))
  await vi.advanceTimersByTimeAsync(100)
  for (const screen of [laptop, { ...extended, physicalActive: false, topology: 'virtual_only' }, {}]) {
    state.screen = extended
    await vi.advanceTimersByTimeAsync(100)
    state.screen = screen
    await vi.advanceTimersByTimeAsync(100)
  }
  expect(calls.every(op => op === probe)).toBe(true)
  expect(orphan).not.toHaveBeenCalled()
  await guard.close()
})

it('aborts orphan reclaim when Apollo reconnects at the serial recheck', async () => {
  const { guard, busy, calls, orphan } = await watched()
  busy.mockResolvedValueOnce(false).mockResolvedValueOnce(false)
  guard.startWatchdog()
  await vi.advanceTimersByTimeAsync(400)
  expect(calls).toEqual([probe, probe])
  expect(orphan).not.toHaveBeenCalled()
  await guard.close()
})

it('reserves the new session while an orphan recheck still holds the display lock', async () => {
  const { guard, game, busy, calls, orphan } = await watched()
  let resume!: (value: boolean) => void
  busy.mockResolvedValueOnce(false).mockResolvedValueOnce(false)
    .mockImplementationOnce(() => new Promise(resolve => { resume = resolve }))
  guard.startWatchdog()
  await vi.advanceTimersByTimeAsync(200)
  const starting = guard.start(game, target, true)
  resume(false)
  await starting
  await vi.advanceTimersByTimeAsync(400)
  expect(calls).toEqual([probe, probe, probe, move])
  expect(orphan).not.toHaveBeenCalled()
  await guard.close()
})

it('cancels in-flight orphan checks at shutdown and never overlaps slow probes', async () => {
  const { guard, busy, calls, orphan } = await watched()
  let resume!: (value: boolean) => void
  busy.mockResolvedValueOnce(false).mockImplementationOnce(() => new Promise(resolve => { resume = resolve }))
  guard.startWatchdog()
  await vi.advanceTimersByTimeAsync(400)
  expect(busy).toHaveBeenCalledTimes(2)
  const closing = guard.close()
  resume(false)
  await closing
  await vi.advanceTimersByTimeAsync(500)
  expect(calls).toEqual([probe])
  expect(orphan).not.toHaveBeenCalled()
})

it('tries full single-screen stop and falls back to physical primary with one retry', async () => {
  const { game, guard, run, calls } = await watched()
  await guard.start(game, target, true)
  await vi.advanceTimersByTimeAsync(1)
  const original = run.getMockImplementation()!
  let failed = false
  run.mockImplementation(async (...args) => {
    const op = args[2]?.[0]
    if (op === single || (op === restore && !failed)) {
      failed ||= op === restore
      throw Error('CCD rebuilding paths')
    }
    return original(...args)
  })
  await guard.stop()
  expect(run.mock.calls.map(call => call[2]![0]).slice(-3)).toEqual([single, restore, restore])
  expect(calls.at(-1)).toBe(restore)
  expect((await guard.read()).autoReclaimedAt).toBeUndefined()
  await guard.close()
})

it('stops a stranded display without a session and leaves a physical-only desktop alone', async () => {
  const { guard, calls } = await watched()
  await guard.stop()
  await guard.stop()
  expect(calls).toEqual([probe, single, probe])
  await guard.close()
})

it('keeps the current primary on re-prepare and shutdown if Apollo is not known idle', async () => {
  const { guard, game, busy, state, calls } = await watched()
  state.screen = clone
  await guard.start(game, target, true)
  await vi.advanceTimersByTimeAsync(40)
  await guard.start(game, target, true)
  await vi.advanceTimersByTimeAsync(40)
  busy.mockResolvedValue(null)
  await guard.close()
  expect(calls).toEqual([probe, ensure, move, probe, move])
})

it('does not fall back or report success if a stream starts during a failed orphan detach', async () => {
  const { guard, busy, run, calls, orphan } = await watched()
  busy.mockResolvedValue(false)
  const original = run.getMockImplementation()!
  run.mockImplementation(async (...args) => {
    if (args[2]?.[0] === single) {
      busy.mockResolvedValue(true)
      throw Error('CCD changed')
    }
    return original(...args)
  })
  guard.startWatchdog()
  await vi.advanceTimersByTimeAsync(300)
  expect(run.mock.calls.map(call => call[2]![0])).toEqual([probe, probe, single])
  expect(calls).not.toContain(restore)
  expect(orphan).not.toHaveBeenCalled()
  expect((await guard.read()).autoReclaimedAt).toBeUndefined()
  await guard.close()
})

it('polls for attachment, repairs Clone, relocates by registered paths and restores once', async () => {
  const { game, state, calls, run } = await setup()
  vi.useFakeTimers()
  const guard = new ExtendedDisplayGuard(run)
  state.screen = laptop
  await guard.start(game, target, true)
  await vi.advanceTimersByTimeAsync(599)
  expect(calls).toEqual([probe])
  state.screen = clone
  await vi.advanceTimersByTimeAsync(1)
  expect(calls).toEqual([probe, probe, ensure, move])
  expect(run.mock.calls[2]![1]).toEqual({ GC_TARGET_WIDTH: '2560', GC_TARGET_HEIGHT: '1440',
    GC_TARGET_FPS: '144', GC_MAKE_VIRTUAL_PRIMARY: '1' })
  expect(run.mock.calls[3]![1]).toEqual({ GC_GAME_EXE: game.executable, GC_GAME_WORKDIR: game.workingDir })
  await guard.stop()
  await guard.close()
  await vi.advanceTimersByTimeAsync(30000)
  expect(calls.slice(4)).toEqual([restore])
})

it('ends attachment polling within 20 seconds and skips disabled or physical-only games', async () => {
  const { game, state, calls, run } = await setup()
  vi.useFakeTimers()
  const guard = new ExtendedDisplayGuard(run)
  state.screen = laptop
  await guard.start(game, target, false)
  await guard.start({ ...game, useVirtualDisplay: false }, target, true)
  expect(calls).toEqual([])
  await guard.start(game, target, true)
  await vi.advanceTimersByTimeAsync(30000)
  await guard.close()
  expect(calls).toEqual(Array(34).fill(probe))
})

it('retries relocation without rewriting a matching mode and cancels when re-prepared', async () => {
  const { game, state, calls, run } = await setup()
  vi.useFakeTimers()
  const guard = new ExtendedDisplayGuard(run)
  state.ready = false
  await guard.start(game, target, true)
  await vi.advanceTimersByTimeAsync(600)
  await guard.start(game, target, false)
  await vi.advanceTimersByTimeAsync(21000)
  expect(calls).toEqual([probe, ensure, move, probe, move, restore])
})

it('relocates at a temporary supported refresh and keeps polling until the requested mode is ready', async () => {
  const { game, calls, run } = await setup()
  vi.useFakeTimers()
  const guard = new ExtendedDisplayGuard(run)
  const fallback = JSON.stringify({ ...extended, virtualDisplayHz: 120 })
  run.mockResolvedValueOnce(JSON.stringify(clone)).mockResolvedValueOnce(fallback)
    .mockResolvedValueOnce(JSON.stringify({ running: true, gameOnVirtualDisplay: true }))
    .mockResolvedValueOnce(fallback)
  await guard.start(game, target, true)
  await vi.advanceTimersByTimeAsync(599)
  expect(run.mock.calls.map(call => call[2]![0])).toEqual([probe, ensure, move])
  await vi.advanceTimersByTimeAsync(3000)
  expect(run.mock.calls.map(call => call[2]![0])).toEqual([probe, ensure, move, probe, ensure, move])
  expect(run.mock.calls[4]![1]?.GC_TARGET_FPS).toBe('144')
  await guard.close()
  expect(calls.at(-1)).toBe(restore)
})

it('does not move a game if the driver still reports a clone after repair', async () => {
  const { game, run } = await setup()
  const guard = new ExtendedDisplayGuard(run)
  run.mockResolvedValueOnce(JSON.stringify(clone)).mockResolvedValueOnce(JSON.stringify(clone))
  expect((await guard.repair(game, target)).ok).toBe(false)
  await guard.close()
  expect(run.mock.calls.map(call => call[2]![0])).toEqual([probe, ensure, restore])
})

it('waits for in-flight mutations, even partial failures, before restoring', async () => {
  const { game, calls, run } = await setup()
  const guard = new ExtendedDisplayGuard(run)
  let fail!: (error: Error) => void
  const inFlight = new Promise<string>((_, reject) => { fail = reject })
  run.mockResolvedValueOnce(JSON.stringify(clone)).mockImplementationOnce(() => inFlight)
  await guard.start(game, target, true)
  await vi.waitFor(() => expect(run).toHaveBeenCalledTimes(2))
  const stopping = guard.stop()
  expect(calls).toEqual([])
  fail(Error('failed after clone split'))
  await stopping
  expect(calls).toEqual([restore])
})

it('restores on observed game exit without a phone poll, ignoring failed probes', async () => {
  const { game, calls, run, status } = await setup()
  vi.useFakeTimers()
  const exit = vi.fn(async () => undefined)
  const guard = new ExtendedDisplayGuard(run, async () => status, exit)
  await guard.start(game, target, true)
  status.running = false
  status.probeFailed = true
  await vi.advanceTimersByTimeAsync(4000)
  expect(calls).not.toContain(restore)
  status.probeFailed = false
  await vi.advanceTimersByTimeAsync(4000)
  expect(calls.at(-1)).toBe(restore)
  expect(exit).toHaveBeenCalledWith(game.id)
})

it('authenticates topology routes and rejects arbitrary paths, mismatched games and invalid modes', async () => {
  const { app, calls, payload, state } = await setup()
  const url = base + '/display/topology'
  expect((await app.inject({ url, remoteAddress })).statusCode).toBe(401)
  expect((await app.inject({ method: 'POST', url: repair, remoteAddress, payload })).statusCode).toBe(401)
  const headers = await pair(app)
  expect((await app.inject({ url, remoteAddress, headers })).json().topology).toBe('cloned')
  const post = (body: object) => app.inject({ method: 'POST', url: repair, payload: body, headers, remoteAddress })
  for (const bad of [{ width: 639 }, { fps: 241 }, { height: 721 }, { executable: 'x.exe' }, { fps: '60' }])
    expect((await post({ ...payload, ...bad })).statusCode).toBe(400)
  expect((await post({ gameId: 'other' })).statusCode).toBe(404)
  expect((await post({})).statusCode).toBe(409)
  expect(calls).toEqual([probe])
  state.fail = true
  expect((await app.inject(url)).json().topology).toBe('unknown')
  state.fail = false
  expect((await post(payload)).json().ok).toBe(true)
  expect((await post({ gameId: payload.gameId })).json().ok).toBe(true)
  expect(calls.slice(-3)).toEqual([probe, ensure, move])
})

it('refuses repair without an attached SudoVDA and preserves an already aligned desktop', async () => {
  const { game, state, calls, run } = await setup()
  const guard = new ExtendedDisplayGuard(run)
  state.screen = laptop
  expect((await guard.repair(game, target)).ok).toBe(false)
  await guard.stop()
  expect(calls).toEqual([probe])
  state.screen = extended
  await guard.start(game, target, true)
  await vi.waitFor(() => expect(calls).toContain(move))
  await guard.close()
  expect(calls).toEqual([probe, probe, move])
})

it('repairs an active target and retries a failed primary restore at shutdown', async () => {
  const { app, prepare, run, calls } = await setup()
  await prepare()
  await vi.waitFor(() => expect(calls).toContain(move))
  expect((await app.inject({ method: 'POST', url: repair, payload: target })).json().ok).toBe(true)
  run.mockRejectedValueOnce(Error()).mockRejectedValueOnce(Error())
  await app.inject({ method: 'POST', url: base + '/stream/stop' })
  expect(calls).not.toContain(restore)
  await app.close()
  expect(calls.at(-1)).toBe(restore)
})

it('honors virtual_only', async () => {
  const { app, cfg, calls, prepare, payload } = await setup()
  writeFileSync(join(cfg.apolloDir, 'sunshine.conf'), 'dd_configuration_option = ensure_only_display')
  expect((await prepare()).statusCode).toBe(200)
  expect((await app.inject({ method: 'POST', url: repair, payload })).statusCode).toBe(409)
  expect(calls).toEqual([])
})

it.each(['stop', 'exit', 'close'])('returns live status and restores on %s', async trigger => {
  const { app, calls, prepare, game, status } = await setup()
  expect((await prepare()).statusCode).toBe(200)
  await vi.waitFor(() => expect(calls).toContain(move))
  const url = base + '/games/' + game.id + '/status'
  expect((await app.inject(url)).json()).toMatchObject({ displayTopology: 'extended', virtualDisplayWidth: 2560,
    virtualDisplayHeight: 1440, virtualDisplayHz: 144, gameOnVirtualDisplay: true })
  status.running = false
  await app.inject(url + '?launching=1')
  expect(calls).not.toContain(restore)
  if (trigger === 'exit') await app.inject(url)
  if (trigger === 'stop') await app.inject({ method: 'POST', url: base + '/stream/stop' })
  if (trigger === 'close') await app.close()
  expect(calls.at(-1)).toBe(restore)
})
