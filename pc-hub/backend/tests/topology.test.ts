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
