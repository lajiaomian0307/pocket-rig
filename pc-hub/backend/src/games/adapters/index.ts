import { createHash, randomUUID } from 'node:crypto'
import { existsSync, linkSync, lstatSync, readFileSync, realpathSync, unlinkSync } from 'node:fs'
import { basename, isAbsolute, join, resolve } from 'node:path'
import { ApiError, atomicWrite } from '../../core.js'
import type { GameEntry } from '../index.js'
import type { GameStatus } from '../status.js'
import { UnrealIniAdapter } from './unreal.js'

export { UnrealIniAdapter }

export interface StreamRenderTarget { width: number; height: number; fps: number; borderlessFullscreen?: boolean }
interface Detection { targetPath: string }
interface ApplyResult {
  applied: boolean
  reason?: string
  adapterId?: string
  appliedSettings?: { outputRes: string; fps: number; borderlessFullscreen?: boolean }
}
export interface GameConfigAdapter {
  id: string
  displayName: string
  detect(game: GameEntry): Detection | null
  apply(game: GameEntry, target: StreamRenderTarget, backupDir: string): Promise<ApplyResult>
  restore(gameId: string, backupDir: string): Promise<{ restored: boolean }>
}

const caps: Record<number, number> = {
  30: -1, 40: 8, 45: -2, 48: 9, 50: 10, 60: 0, 72: 11, 80: 12, 90: 1,
  100: 13, 120: 2, 144: 3, 165: 4, 180: 14, 240: 5,
}
const digest = (s: string) => createHash('sha256').update(s).digest('hex')
function file(dir: string, id: string) {
  if (!/^[\w-]{1,100}$/.test(id)) throw new ApiError(400, 'invalid_game_id')
  return join(dir, id + '.json')
}

function safe(path: string) {
  if (!isAbsolute(path) || /^[\\/]{2}/.test(path) || /(^|[\\/])\.\.([\\/]|$)/.test(path) ||
      /[:\0\r\n]/.test(path.replace(/^[a-z]:/i, '')) || basename(path) !== 'settings.toml') return false
  const info = lstatSync(path)
  return info.isFile() && info.nlink === 1 && info.size <= 4_194_304 &&
    realpathSync.native(path).toLowerCase() === resolve(path).toLowerCase()
}

function backup(dir: string, id: string) {
  const data = JSON.parse(readFileSync(file(dir, id), 'utf8'))
  if (data.gameId !== id || typeof data.originalContent !== 'string' ||
      digest(data.originalContent) !== data.originalSha256) throw new Error('Invalid backup')
  return data as { adapterId: string; targetPath: string; originalContent: string; originalSha256: string }
}

export function patchGraphics(source: string, { width, height, fps, borderlessFullscreen = true }: StreamRenderTarget) {
  if (![width, height, fps].every(Number.isInteger) || width % 2 || height % 2 ||
      width < 640 || width > 3840 || height < 360 || height > 2160 || fps < 30 || fps > 240)
    throw new ApiError(400, 'invalid_render_target')
  const values = new Map([['output_res', '"' + width + 'x' + height + '"'], ['frame_rate_cap', String(caps[fps] ?? 7)]])
  if (caps[fps] === undefined) values.set('frame_rate_cap_custom', String(fps))
  // Longshot graphics/mod.toml: 0 locks the game's shape, 1 follows the output.
  values.set('ultrawide', Math.abs(width * 9 - height * 16) <= 9 ? '0' : '1')
  // Auto FG targets are choice indices. Display Hz (0) includes 144 Hz.
  const fg: Record<number, number> = { 60: 1, 72: 2, 90: 3, 120: 4 }
  values.set('frame_generation_target', String(fg[fps] ?? 0))
  if (borderlessFullscreen) {
    values.set('fullscreen', 'true')
    values.set('fullscreen_mode', '"borderless"')
  }
  // This adapter only supports scalar Longshot settings. Avoid editing section-like text in multiline strings.
  if (/^[ \t]*[^#\r\n]+=[ \t]*(?:"{3}|'{3})/m.test(source)) throw Error('Unsupported multiline TOML')
  const lines = source.split(/(?<=\n)/)
  let section = false
  let end = -1
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i]!
    if (/^\s*\[/.test(line)) {
      section = /^\s*\[\s*"system\/graphics"\s*\]\s*(?:#.*)?\s*$/.test(line)
      if (section && end !== -1) throw new Error('Duplicate graphics section')
    } else if (section) {
      const key = /^\s*(output_res|ultrawide|frame_generation_target|frame_rate_cap_custom|frame_rate_cap|fullscreen_mode|fullscreen)\s*=/.exec(line)?.[1]
      lines[i] = line.replace(/^(\s*(output_res|ultrawide|frame_generation_target|frame_rate_cap_custom|frame_rate_cap|fullscreen_mode|fullscreen)\s*=\s*)("[^"\r\n]*"|'[^'\r\n]*'|[+-]?\d+|true|false)(?=[ \t]*(?:#.*)?(?:\r?\n)?$)/,
        (match, prefix: string, key: string) => {
          if (!values.has(key)) return match
          const value = values.get(key)!
          values.delete(key)
          return prefix + value
        })
      if (key && values.has(key)) throw Error('Unknown graphics value')
    }
    if (section) end = i + 1
  }
  if (end < 0) throw new Error('Missing graphics section')
  const nl = source.includes('\r\n') ? '\r\n' : '\n'
  if (values.size) lines.splice(end, 0, (lines[end - 1]!.endsWith('\n') ? '' : nl) +
    Array.from(values, ([key, value]) => key + ' = ' + value + nl).join(''))
  return lines.join('')
}

export class LongshotTomlAdapter implements GameConfigAdapter {
  id = 'longshot-toml'
  displayName = 'Longshot'
  detect(game: GameEntry) {
    if (!isAbsolute(game.workingDir) || /(^|[\\/])\.\.([\\/]|$)/.test(game.workingDir)) return null
    if (!/^longshot(?:launcher|-game)?\.exe$/i.test(basename(game.executable))) return null
    const arg = /(?:^|\s)--profile(?:\s+|=)(?:"([^"]+)"|([^\s"]+))(?=\s|$)/i.exec(game.args)
    if (!arg && /(?:^|\s)--profile\b/i.test(game.args)) return null
    if ((game.args.match(/(?:^|\s)--profile\b/gi)?.length ?? 0) > 1) return null
    const profile = arg?.[1] ?? arg?.[2] ?? 'Longshot/data/profiles/default'
    if (/(^|[\\/])\.\.([\\/]|$)/.test(profile) || /^[\\/]{2}/.test(profile)) return null
    if (/^[a-z]:(?![\\/])/i.test(profile)) return null
    const targetPath = resolve(game.workingDir, profile, 'settings/settings.toml')
    try { return safe(targetPath) ? { targetPath } : null } catch { return null }
  }

  async apply(game: GameEntry, target: StreamRenderTarget, dir: string): Promise<ApplyResult> {
    const found = this.detect(game)
    if (!found) return { applied: false, reason: 'unsupported' }
    const { targetPath } = found
    const path = file(dir, game.id)
    const saved = existsSync(path) ? backup(dir, game.id) : null
    if (saved && (saved.targetPath !== targetPath || saved.adapterId !== this.id)) throw Error('Backup mismatch')
    const raw = readFileSync(targetPath)
    const originalContent = saved?.originalContent ?? raw.toString('utf8')
    if (!saved && !Buffer.from(originalContent).equals(raw)) throw Error('Invalid UTF-8')
    const patched = patchGraphics(originalContent, target)
    if (!saved) {
      // Atomic create-if-absent, including simultaneous requests from another process.
      const tmp = path + '.' + randomUUID()
      atomicWrite(tmp, JSON.stringify({ gameId: game.id, adapterId: this.id, targetPath, originalContent,
        originalSha256: digest(originalContent), createdAt: Date.now() }))
      try { linkSync(tmp, path) } finally { unlinkSync(tmp) }
    }
    atomicWrite(targetPath, patched)
    return {
      applied: true,
      adapterId: this.id,
      appliedSettings: {
        outputRes: target.width + 'x' + target.height,
        fps: target.fps,
        borderlessFullscreen: target.borderlessFullscreen !== false,
      },
    }
  }

  async restore(id: string, dir: string) {
    const saved = backup(dir, id)
    if (saved.adapterId !== this.id || !safe(saved.targetPath)) throw Error('Unsafe backup')
    atomicWrite(saved.targetPath, saved.originalContent)
    if (digest(readFileSync(saved.targetPath, 'utf8')) !== saved.originalSha256) throw Error('Restore failed')
    unlinkSync(file(dir, id))
    return { restored: true }
  }
}

export class GameConfigAdapterRegistry {
  private readonly dir: string
  constructor(dataDir: string, private games: () => GameEntry[], private status: (game: GameEntry) => Promise<GameStatus>,
              private adapters: GameConfigAdapter[] = [new LongshotTomlAdapter(), new UnrealIniAdapter()]) {
    this.dir = join(dataDir, basename(dataDir) === 'runtime' ? '' : 'runtime', 'config-backups')
  }

  pending(id: string) { return existsSync(file(this.dir, id)) }
  detectForGame(game: GameEntry) {
    const adapter = this.adapters.find(a => a.detect(game))
    return { id: adapter?.id ?? '', label: adapter?.displayName ?? '', supported: !!adapter, backupPending: this.pending(game.id) }
  }

  async prepareForStream(game: GameEntry, target: StreamRenderTarget): Promise<ApplyResult> {
    if (game.adaptGameConfig === false) return { applied: false, reason: 'disabled' }
    const adapter = this.adapters.find(a => a.detect(game))
    if (!adapter) return { applied: false, reason: 'unsupported' }
    const state = await this.status(game)
    if (state.probeFailed || state.running) return { applied: false, reason: state.probeFailed ? 'probe_failed' : 'game_already_running' }
    const rows = this.games()
    const current = rows.find(g => g.id === game.id)
    if (!current || current.updatedAt !== game.updatedAt) return { applied: false, reason: 'game_changed' }
    const path = adapter.detect(current)?.targetPath.toLowerCase()
    if (!path) return { applied: false, reason: 'unsupported' }
    if (rows.some(g => g.id !== game.id && this.pending(g.id) && adapter.detect(g)?.targetPath.toLowerCase() === path))
      return { applied: false, reason: 'profile_in_use' }
    try { return await adapter.apply(game, target, this.dir) }
    catch { return { applied: false, reason: 'config_unavailable' } }
  }

  async restoreForGame(id: string) {
    if (!this.pending(id)) return { restored: false }
    const game = this.games().find(g => g.id === id)
    const saved = JSON.parse(readFileSync(file(this.dir, id), 'utf8'))
    const adapter = this.adapters.find(a => a.id === saved.adapterId)
    if (!game || !adapter || adapter.detect(game)?.targetPath !== saved.targetPath) throw Error('Backup mismatch')
    return adapter.restore(id, this.dir)
  }

  async restoreAllPending() {
    for (const game of this.games().filter(g => this.pending(g.id))) {
      try {
        const state = await this.status(game)
        if (!state.running && !state.probeFailed) await this.restoreForGame(game.id)
      } catch { /* Retain unverified backups for manual recovery. */ }
    }
  }
}
