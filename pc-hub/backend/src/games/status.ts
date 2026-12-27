import { basename } from 'node:path'
import { ApiError, powershell } from '../core.js'
import type { GameEntry } from './index.js'
import { localPath } from './windows.js'

export type GameStage = 'idle' | 'launching' | 'ready'

export interface WindowRect {
  left: number; top: number; right: number; bottom: number
  clientWidth: number; clientHeight: number; monitorWidth: number; monitorHeight: number
  fullscreen: boolean
}

export function parseWindowRect(value: unknown): WindowRect | null {
  if (!value || typeof value !== 'object') return null
  const { left, top, right, bottom, clientWidth, clientHeight, monitorWidth, monitorHeight } = value as WindowRect
  if (![left, top, right, bottom].every(Number.isFinite) ||
      ![clientWidth, clientHeight, monitorWidth, monitorHeight].every(n => Number.isSafeInteger(n) && n > 0 && n <= 2147483647) ||
      clientWidth < 320 || clientHeight < 200) return null
  const l = Math.max(0, left), t = Math.max(0, top), r = Math.min(1, right), b = Math.min(1, bottom)
  if (l >= r || t >= b) return null
  return { left: l, top: t, right: r, bottom: b, clientWidth, clientHeight, monitorWidth, monitorHeight,
    fullscreen: l <= .01 && t <= .01 && r >= .99 && b >= .99 }
}

export interface GameStatus {
  windowRect?: WindowRect | null
  gameId: string
  running: boolean
  windowReady: boolean
  stage: GameStage
  foregroundMatch?: boolean
  occluded?: boolean
  virtualDisplayActive?: boolean
  displayTopology?: import('../display/topology.js').DisplayTopology['topology']
  virtualDisplayWidth?: number
  virtualDisplayHeight?: number
  virtualDisplayHz?: number
  gameOnVirtualDisplay?: boolean
  probeFailed?: boolean
  checkedAt: number
}

export interface GameFocusResult {
  gameId: string
  running: boolean
  windowReady: boolean
  focused: boolean
  movedToVirtualDisplay: boolean
  foregroundMatch: boolean
  occluded: boolean
  virtualDisplayActive: boolean
  windowRect: WindowRect | null
  checkedAt: number
}

export type GameProbeRunner = typeof powershell

const PROBE_TIMEOUT_MS = 1500

export function createGameStatusChecker(
  now: () => number = Date.now,
  run: GameProbeRunner = powershell,
  timeoutMs = PROBE_TIMEOUT_MS,
) {
  const inflight = new Map<string, Promise<GameStatus>>()

  // Never accept process identifiers from HTTP. Only the bridge can establish
  // that an instance descended from the registered launcher before Apollo closed it.
  const observed = new Map<string, string>()
  function target(game: GameEntry) {
    const exe = localPath(game.executable)
    const cwd = localPath(game.workingDir)
    if (!/\.exe$/i.test(exe) || /^(cmd|powershell|pwsh|mshta|wscript|cscript|rundll32)\.exe$/i.test(basename(exe))) {
      throw new ApiError(400, 'invalid_game_target')
    }
    const key = JSON.stringify([game.id, exe, cwd])
    return { key, env: { GC_GAME_EXE: exe, GC_GAME_WORKDIR: cwd, GC_GAME_OBSERVED: observed.get(key) ?? '' } }
  }

  async function closeGame(game: GameEntry) {
    if (process.platform !== 'win32') return false
    const { env } = target(game)
    const result = await run('windows-bridge.ps1', env, ['close-game'], undefined, AbortSignal.timeout(4000))
    return JSON.parse(result).closed === true
  }

  async function focusGame(game: GameEntry): Promise<GameFocusResult> {
    const { key, env } = target(game)
    if (process.platform !== 'win32') {
      return {
        gameId: game.id, running: false, windowReady: false, focused: false, movedToVirtualDisplay: false,
        foregroundMatch: false, occluded: false, virtualDisplayActive: false, windowRect: null, checkedAt: now(),
      }
    }
    try {
      const raw = await run('windows-bridge.ps1', env, ['focus-game'], undefined, AbortSignal.timeout(2500))
      const parsed = JSON.parse(raw) as {
        running?: unknown; windowReady?: unknown; focused?: unknown; movedToVirtualDisplay?: unknown
        foregroundMatch?: unknown; occluded?: unknown; virtualDisplayActive?: unknown; windowRect?: unknown; observed?: unknown
      }
      const running = parsed.running === true
      if (running && Array.isArray(parsed.observed) && parsed.observed.length) {
        const instances = parsed.observed.filter((id): id is string => typeof id === 'string' && /^[a-f0-9]{24}$/.test(id))
        observed.set(key, instances.slice(0, 128).join(','))
      } else if (!running) observed.delete(key)
      return {
        gameId: game.id,
        running,
        windowReady: running && parsed.windowReady === true,
        focused: running && parsed.focused === true,
        movedToVirtualDisplay: running && parsed.movedToVirtualDisplay === true,
        foregroundMatch: running && parsed.foregroundMatch === true,
        occluded: running && parsed.occluded === true,
        virtualDisplayActive: parsed.virtualDisplayActive === true,
        windowRect: running ? parseWindowRect(parsed.windowRect) : null,
        checkedAt: now(),
      }
    } catch {
      return {
        gameId: game.id, running: false, windowReady: false, focused: false, movedToVirtualDisplay: false,
        foregroundMatch: false, occluded: false, virtualDisplayActive: false, windowRect: null, checkedAt: now(),
      }
    }
  }

  async function checkGameStatus(game: GameEntry, opts?: { focus?: boolean }): Promise<GameStatus> {
    const { key, env } = target(game)
    const inflightKey = opts?.focus ? key + ':focus' : key
    const existing = inflight.get(inflightKey)
    if (existing) return existing

    const task = (async (): Promise<GameStatus> => {
      try {
        const raw = await run(
          'windows-bridge.ps1',
          opts?.focus ? { ...env, GC_FOCUS_GAME: '1' } : env,
          ['game-status'],
          undefined,
          AbortSignal.timeout(timeoutMs),
        )
        const parsed = JSON.parse(raw) as {
          running?: unknown; windowRect?: unknown; windowReady?: unknown; observed?: unknown; gameOnVirtualDisplay?: unknown
          foregroundMatch?: unknown; occluded?: unknown; virtualDisplayActive?: unknown
        }
        if (typeof parsed.running !== 'boolean') throw Error('Invalid probe')
        const running = parsed.running === true
        if (running && Array.isArray(parsed.observed) && parsed.observed.length) {
          const instances = parsed.observed.filter(id => typeof id === 'string' && /^[a-f0-9]{24}$/.test(id))
          observed.set(key, instances.slice(0, 128).join(','))
        } else if (!running) observed.delete(key)
        const windowReady = running && parsed.windowReady === true
        const stage: GameStage = !running ? 'idle' : windowReady ? 'ready' : 'launching'
        return {
          gameId: game.id, running, windowReady, stage, checkedAt: now(),
          ...(typeof parsed.gameOnVirtualDisplay === 'boolean' ? { gameOnVirtualDisplay: parsed.gameOnVirtualDisplay } : {}),
          ...('windowRect' in parsed ? { windowRect: running ? parseWindowRect(parsed.windowRect) : null } : {}),
          ...(typeof parsed.foregroundMatch === 'boolean' ? { foregroundMatch: parsed.foregroundMatch } : {}),
          ...(typeof parsed.occluded === 'boolean' ? { occluded: parsed.occluded } : {}),
          ...(typeof parsed.virtualDisplayActive === 'boolean' ? { virtualDisplayActive: parsed.virtualDisplayActive } : {}),
        }
      } catch {
        // Bound single probe within 1.5s without failing or stalling concurrent callers.
        return { gameId: game.id, probeFailed: true, running: false, windowReady: false, stage: 'idle', checkedAt: now() }
      }
    })().finally(() => {
      inflight.delete(inflightKey)
    })

    inflight.set(inflightKey, task)
    return task
  }
  return Object.assign(checkGameStatus, { closeGame, focusGame })
}
