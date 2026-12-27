import { ApiError, powershell } from '../core.js'
import type { GameEntry } from '../games/index.js'
import type { StreamRenderTarget } from '../games/adapters/index.js'
import type { GameStatus } from '../games/status.js'

type Rect = { left: number; top: number; right: number; bottom: number }
export interface DisplayTopology {
  topology: 'single_physical' | 'extended' | 'cloned' | 'virtual_only' | 'unknown'
  physicalActive: boolean
  virtualActive: boolean
  virtualDeviceName: string | null
  virtualIsPrimary: boolean
  clonedWithPhysical: boolean
  virtualRect: Rect | null
  physicalRect: Rect | null
  virtualDisplayWidth?: number
  virtualDisplayHeight?: number
  virtualDisplayHz?: number
}

const unknown: DisplayTopology = {
  topology: 'unknown', physicalActive: false, virtualActive: false, virtualDeviceName: null,
  virtualIsPrimary: false, clonedWithPhysical: false, virtualRect: null, physicalRect: null,
}

interface Session {
  game: GameEntry
  target: StreamRenderTarget
  deadline: number
  timer?: NodeJS.Timeout
  polling: boolean
  dirty: boolean
  seen: boolean
}

function isolated(d: DisplayTopology) {
  return d.topology === 'extended' && d.physicalActive && d.virtualActive && d.virtualIsPrimary && !d.clonedWithPhysical
}

function matchesTarget(d: Partial<DisplayTopology>, t: StreamRenderTarget) {
  return d.virtualDisplayWidth === t.width && d.virtualDisplayHeight === t.height && d.virtualDisplayHz === t.fps
}

export class ExtendedDisplayGuard {
  private session: Session | undefined
  private pending = Promise.resolve()
  private closed = false
  private restorePending = false
  private reading: Promise<DisplayTopology> | undefined

  constructor(
    private readonly run: typeof powershell = powershell,
    private readonly check?: (game: GameEntry) => Promise<GameStatus>,
    private readonly onExit?: (id: string) => Promise<unknown>,
  ) {}

  private async call(operation: string, env: NodeJS.ProcessEnv = {}, timeout = 5000) {
    return JSON.parse(await this.run('windows-bridge.ps1', env, [operation], undefined, AbortSignal.timeout(timeout)))
  }

  read(): Promise<DisplayTopology> {
    // Coalesce simultaneous splash, status and drawer probes.
    return this.reading ??= this.probe().finally(() => { this.reading = undefined })
  }

  restoreSinglePhysical() {
    const previous = this.session
    clearTimeout(previous?.timer)
    this.session = undefined
    return this.serial(async () => {
      this.restorePending ||= previous?.dirty === true
      try {
        const topology = await this.call('restore-single-physical')
        if (topology.topology === 'single_physical' && topology.physicalActive === true &&
            topology.virtualActive === false) {
          this.restorePending = false
          return { ok: true, topology: 'single_physical' }
        }
      } catch { /* Expose a stable error to both the tray and the web UI. */ }
      throw new ApiError(502, 'display_restore_failed')
    })
  }

  private async probe(): Promise<DisplayTopology> {
    try {
      const data = await this.call('display-topology', {}, 4000)
      if (['single_physical', 'extended', 'cloned', 'virtual_only'].includes(data.topology) &&
          typeof data.virtualActive === 'boolean' && typeof data.physicalActive === 'boolean') return data
    } catch { /* A missing CCD probe must never invalidate a game status. */ }
    return unknown
  }

  // Never race a restore against an in-flight mode change, including manual repairs.
  private serial<T>(work: () => Promise<T>): Promise<T> {
    const result = this.pending.then(work)
    this.pending = result.then(() => undefined, () => undefined)
    return result
  }

  async stop(gameId?: string) {
    const s = this.session
    if (s && gameId && s.game.id !== gameId) return
    this.session = undefined
    clearTimeout(s?.timer)
    await this.serial(async () => {
      if (!s?.dirty && !this.restorePending) return
      this.restorePending = true
      for (let attempt = 0; attempt < 2; attempt++) {
        try {
          const d = await this.call('restore-physical-primary')
          if (d.physicalActive && !d.virtualIsPrimary) {
            this.restorePending = false
            return
          }
        } catch { /* CCD may be rebuilding paths as Apollo disconnects. */ }
      }
    })
  }

  async close() {
    this.closed = true
    await this.stop()
  }

  private begin(game: GameEntry, target: StreamRenderTarget, polling = false) {
    if (this.closed || this.session) throw new ApiError(409, 'display_busy')
    const s: Session = { game, target, polling, dirty: false, seen: false, deadline: Date.now() + 20000 }
    this.session = s
    return s
  }

  async start(game: GameEntry, target: StreamRenderTarget, enabled: boolean) {
    await this.stop()
    if (!enabled || !game.useVirtualDisplay || this.closed) return
    const s = this.begin(game, target, true)
    void this.poll(s)
  }

  async repair(game?: GameEntry, target?: StreamRenderTarget) {
    if (game && !game.useVirtualDisplay) throw new ApiError(409, 'virtual_display_disabled')
    if (!this.session && game && target) this.begin(game, target)
    const s = this.session
    if (!s || (game && game.id !== s.game.id)) throw new ApiError(409, 'no_matching_stream')
    try {
      return await this.serial(() => {
        if (target) s.target = target
        return this.apply(s, true)
      })
    } catch {
      throw new ApiError(502, 'display_repair_failed')
    } finally {
      if (this.session === s && !s.polling && !s.timer) this.watchExit(s)
    }
  }

  private async apply(s: Session, manual: boolean): Promise<Partial<DisplayTopology> & { ok: boolean; gameOnVirtualDisplay?: boolean }> {
    const current = () => this.session === s && (manual || Date.now() < s.deadline)
    if (!current()) return { ok: false }
    let d = await this.read()
    if (!current() || !d.virtualActive || !d.physicalActive || !['extended', 'cloned'].includes(d.topology))
      return { ok: false, ...d }
    const t = s.target
    if (manual || !isolated(d) || !matchesTarget(d, t)) {
      // Even a failed bridge may already have persisted the clone -> extend transition.
      s.dirty = true
      d = await this.call('ensure-extended-display', {
        GC_TARGET_WIDTH: String(t.width), GC_TARGET_HEIGHT: String(t.height), GC_TARGET_FPS: String(t.fps),
        GC_MAKE_VIRTUAL_PRIMARY: '1',
      })
    }
    // A safe fallback mode still permits relocation while SudoVDA advertises the exact mode.
    if (!current() || !isolated(d)) return { ok: false, ...d }
    const window = await this.call('relocate-game-to-virtual', {
      GC_GAME_EXE: s.game.executable, GC_GAME_WORKDIR: s.game.workingDir,
    })
    if (window.running === true) s.seen = true
    return { ok: true, ...d, gameOnVirtualDisplay: window.gameOnVirtualDisplay === true }
  }

  private async poll(s: Session) {
    const result = await this.serial(() => this.apply(s, false)).catch(() => undefined)
    if (this.session !== s) return
    if ((result?.gameOnVirtualDisplay && matchesTarget(result, s.target)) || Date.now() + 600 >= s.deadline) {
      s.polling = false
      delete s.timer
      this.watchExit(s)
      return
    }
    s.timer = setTimeout(() => void this.poll(s), 600).unref()
  }

  // No more topology changes after the launch window. Retain exit recovery even
  // when the phone disconnects before delivering a final game-status request.
  private watchExit(s: Session) {
    if (!this.check || !s.dirty) return
    s.timer = setTimeout(async () => {
      const state = await this.check!(s.game).catch(() => undefined)
      if (this.session !== s) return
      if (state?.running) s.seen = true
      if (state && !state.probeFailed && !state.running && (s.seen || Date.now() >= s.deadline)) {
        await this.stop(s.game.id)
        await this.onExit?.(s.game.id).catch(() => undefined)
      } else this.watchExit(s)
    }, 4000).unref()
  }
}
