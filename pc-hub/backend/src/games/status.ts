import { basename } from 'node:path'
import { ApiError, powershell } from '../core.js'
import type { GameEntry } from './index.js'
import { localPath } from './windows.js'

export type GameStage = 'idle' | 'launching' | 'ready'

export interface GameStatus {
  gameId: string
  running: boolean
  windowReady: boolean
  stage: GameStage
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

  return async function checkGameStatus(game: GameEntry): Promise<GameStatus> {
    const exe = localPath(game.executable)
    const cwd = localPath(game.workingDir)
    if (!/\.exe$/i.test(exe) || /^(cmd|powershell|pwsh|mshta|wscript|cscript|rundll32)\.exe$/i.test(basename(exe))) {
      throw new ApiError(400, 'invalid_game_target')
    }
    const existing = inflight.get(game.id)
    if (existing) return existing

    const task = (async (): Promise<GameStatus> => {
      try {
        const raw = await run(
          'windows-bridge.ps1',
          { GC_GAME_EXE: exe, GC_GAME_WORKDIR: cwd },
          ['game-status'],
          undefined,
          AbortSignal.timeout(timeoutMs),
        )
        const parsed = JSON.parse(raw) as { running?: unknown; windowReady?: unknown }
        const running = parsed.running === true
        const windowReady = running && parsed.windowReady === true
        const stage: GameStage = !running ? 'idle' : windowReady ? 'ready' : 'launching'
        return { gameId: game.id, running, windowReady, stage, checkedAt: now() }
      } catch {
        // Bound single probe within 1.5s without failing or stalling concurrent callers.
        return { gameId: game.id, running: false, windowReady: false, stage: 'idle', checkedAt: now() }
      }
    })().finally(() => {
      inflight.delete(game.id)
    })

    inflight.set(game.id, task)
    return task
  }
}
