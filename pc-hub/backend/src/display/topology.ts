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
  autoReclaimedAt?: number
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
  streamSeenBusy: boolean
  disconnectedSince: number | null
}

interface WatchdogOptions {
  isStreamBusy?: () => Promise<boolean | null>
  onOrphanReclaim?: () => Promise<unknown>
  onIdle?: () => Promise<unknown>
  disconnectGraceMs?: number
  watchIntervalMs?: number
  orphanIntervalMs?: number
  orphanConfirmCount?: number
}

function singlePhysical(d: DisplayTopology) {
  return d.topology === 'single_physical' && d.physicalActive === true && d.virtualActive === false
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
  private autoReclaimedAt?: number
  private watchdog?: NodeJS.Timeout
  private orphanStrikes = 0
  private orphanCheck: Promise<void> | undefined
  private revision = 0

  constructor(
    private readonly run: typeof powershell = powershell,
    private readonly check?: (game: GameEntry) => Promise<GameStatus>,
    private readonly onExit?: (id: string) => Promise<unknown>,
    private readonly options: WatchdogOptions = {},
  ) {}

  private async call(operation: string, env: NodeJS.ProcessEnv = {}, timeout = 5000) {
    return JSON.parse(await this.run('windows-bridge.ps1', env, [operation], undefined, AbortSignal.timeout(timeout)))
  }

  read(): Promise<DisplayTopology> {
    // Coalesce simultaneous splash, status and drawer probes.
    return this.reading ??= this.probe()
      .then(d => this.autoReclaimedAt === undefined ? d : { ...d, autoReclaimedAt: this.autoReclaimedAt })
      .finally(() => { this.reading = undefined })
  }

  get watchdogStatus() {
    return this.watchdog ? { watchdogActive: true, autoReclaimedAt: this.autoReclaimedAt } : {}
  }

  private detach() {
    this.revision++
    this.orphanStrikes = 0
    clearTimeout(this.session?.timer)
    this.session = undefined
  }

  restoreSinglePhysical() {
    const previous = this.session
    this.detach()
    return this.serial(async () => {
      this.restorePending ||= previous?.dirty === true
      try {
        const topology = await this.call('restore-single-physical')
        if (singlePhysical(topology)) {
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

  private async busy() {
    try { return await this.options.isStreamBusy?.() }
    catch { return null }
  }

  // A failed CCD call can take seconds. Recheck the stream before each fallback too.
  private async reclaim(full: boolean, allowed?: () => Promise<boolean>) {
    if (full) {
      if (allowed && !await allowed()) return false
      try {
        if (singlePhysical(await this.call('restore-single-physical'))) return true
      } catch { /* Fall back to restoring primary on drivers that cannot detach. */ }
    }
    for (let attempt = 0; attempt < 2; attempt++) {
      if (allowed && !await allowed()) return false
      try {
        const d = await this.call('restore-physical-primary')
        if (d.physicalActive && !d.virtualIsPrimary) return true
      } catch { /* CCD may be rebuilding paths as Apollo disconnects. */ }
    }
    return false
  }

  stop(gameId?: string) {
    return this.stopAndReclaim(gameId, 'stop')
  }

  gameExited(gameId: string) {
    return this.stopAndReclaim(gameId, 'automatic')
  }

  private async stopAndReclaim(gameId?: string, mode: 'stop' | 'automatic' | 'release' = 'release') {
    const s = this.session
    if (s && gameId && s.game.id !== gameId) return
    const automatic = mode === 'automatic'
    if (!automatic) this.detach()
    const revision = this.revision
    const current = () => !this.closed && this.session === s && revision === this.revision
    const idle = async () => {
      // Re-prepare and shutdown may undo a primary change only if no stream took over.
      if (mode === 'release') return !this.session && await this.busy() === false && !this.session
      const busy = await this.busy()
      if (s && busy !== false) {
        s.disconnectedSince = null
        if (busy) s.streamSeenBusy = true
      }
      return current() && (!this.options.isStreamBusy || busy === false)
    }
    await this.serial(async () => {
      if (automatic && !current()) return
      // Without a stream probe older callers can still undo their own primary change.
      const full = mode !== 'release' && !!this.options.isStreamBusy && (!!s || !automatic)
      const virtual = full && (await this.read()).virtualActive
      if (virtual || s?.dirty || this.restorePending) {
        const checkIdle = automatic || (mode === 'release' && this.options.isStreamBusy)
        const restored = await this.reclaim(virtual, checkIdle ? idle : undefined)
        if (automatic && (!restored || !current())) return
        this.restorePending = !restored
        if (automatic) this.autoReclaimedAt = Date.now()
      } else if (automatic && !await idle()) return
      if (automatic && gameId) {
        if (s) this.detach()
        await this.onExit?.(gameId).catch(() => undefined)
      }
    })
  }

  async close() {
    this.closed = true
    this.stopWatchdog()
    await this.stopAndReclaim()
    await this.orphanCheck
  }

  startWatchdog() {
    if (this.closed || this.watchdog || !this.options.isStreamBusy) return
    this.watchdog = setInterval(() => {
      if (this.closed || this.session || this.orphanCheck) {
        this.orphanStrikes = 0
        return
      }
      this.orphanCheck = this.checkOrphan().catch(() => { this.orphanStrikes = 0 })
        .finally(() => { this.orphanCheck = undefined })
    }, this.options.orphanIntervalMs ?? 10_000).unref()
  }

  stopWatchdog() {
    clearInterval(this.watchdog)
    delete this.watchdog
    this.revision++
    this.orphanStrikes = 0
  }

  private async checkOrphan() {
    const revision = this.revision
    const current = () => !this.closed && !this.session && this.revision === revision
    if (await this.busy() !== false || !current()) {
      this.orphanStrikes = 0
      return
    }
    const d = await this.read()
    if (!current()) return
    if (!d.virtualActive || !d.physicalActive) {
      this.orphanStrikes = 0
      // The game can outlive the display. Keep retrying deferred backups while idle.
      if (this.options.onIdle) await this.serial(async () => {
        if (current()) await this.options.onIdle?.()
      })
      return
    }
    if (++this.orphanStrikes < (this.options.orphanConfirmCount ?? 3)) return
    this.orphanStrikes = 0
    await this.serial(async () => {
      const idle = async () => current() && await this.busy() === false && current()
      if (!await this.reclaim(true, idle) || !current()) return
      this.restorePending = false
      this.autoReclaimedAt = Date.now()
      await this.options.onOrphanReclaim?.()
    })
  }

  private begin(game: GameEntry, target: StreamRenderTarget, polling = false) {
    if (this.closed || this.session) throw new ApiError(409, 'display_busy')
    this.revision++
    this.orphanStrikes = 0
    const s: Session = { game, target, polling, dirty: false, seen: false, deadline: Date.now() + 20000,
      streamSeenBusy: false, disconnectedSince: null }
    this.session = s
    return s
  }

  async start(game: GameEntry, target: StreamRenderTarget, enabled: boolean) {
    // Reserve synchronously so an in-flight orphan check sees this launch before committing.
    const previous = this.stopAndReclaim()
    const s = enabled && game.useVirtualDisplay && !this.closed ? this.begin(game, target, true) : undefined
    await previous
    if (s && this.session === s) void this.poll(s)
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
    if (!this.check && !this.options.isStreamBusy) return
    s.timer = setTimeout(async () => {
      const [busy, state] = await Promise.all([this.busy(), this.check?.(s.game).catch(() => undefined)])
      if (this.session !== s) return
      const now = Date.now()
      if (state?.running) s.seen = true
      if (busy === true) s.streamSeenBusy = true
      if (busy === false && (s.streamSeenBusy || now >= s.deadline)) s.disconnectedSince ??= now
      else s.disconnectedSince = null
      const disconnected = s.disconnectedSince !== null && now - s.disconnectedSince >= (this.options.disconnectGraceMs ?? 15_000)
      const exited = state && !state.probeFailed && !state.running && (s.seen || now >= s.deadline)
      if (disconnected || (exited && (busy === false || !this.options.isStreamBusy))) await this.gameExited(s.game.id)
      if (this.session === s) this.watchExit(s)
    }, this.options.watchIntervalMs ?? 4_000).unref()
  }
}
