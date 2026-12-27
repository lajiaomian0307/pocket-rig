import { randomUUID } from 'node:crypto'
import { existsSync, readFileSync, rmSync, statSync } from 'node:fs'
import { join } from 'node:path'
import { ajv, ApiError, atomicWrite, root, schema, Table } from '../core.js'
import { extractIcon, localPath, parseSource, selectSource } from './windows.js'
import { syncApps } from '../apollo/apps.js'
import type { GameCandidate } from './scanner.js'

export interface GameEntry {
  id: string
  name: string
  sourceType: 'lnk' | 'exe'
  sourcePath: string
  executable: string
  args: string
  workingDir: string
  iconPath: string | null
  apolloAppName: string
  adaptGameConfig?: boolean
  apolloManaged: boolean
  useVirtualDisplay: boolean
  launchMode: 'detached' | 'cmd'
  defaultLayoutId: string
  createdAt: number
  updatedAt: number
  lastPlayedAt?: number
  playCount?: number
}

export type Edit = Partial<Pick<GameEntry, 'name' | 'args' | 'workingDir' | 'launchMode' |
  'adaptGameConfig' | 'useVirtualDisplay' | 'defaultLayoutId' | 'apolloManaged' | 'apolloAppName'>>

const valid = ajv.compile<GameEntry>(schema('game-entry'))
export class Games {
  private table: Table<GameEntry>
  constructor(private dir: string, private apolloDir: string, private icon = extractIcon) {
    this.table = new Table<GameEntry>(join(dir, 'games.json'), valid)
  }

  list() { return this.table.read() }
  private iconFile(id: string) {
    const data = this.dir === join(root, 'data/runtime') ? join(root, 'data') : this.dir
    return join(data, 'icons', id + '.png')
  }
  getIcon(id: string) {
    if (!this.list().some(g => g.id === id && g.iconPath) || !existsSync(this.iconFile(id))) {
      throw new ApiError(404, 'icon_unavailable')
    }
    return readFileSync(this.iconFile(id))
  }

  async import(input: string, discovered?: GameCandidate) {
    const path = selectSource(input)
    const find = (rows: GameEntry[], executable = discovered?.executable) => rows.find(g =>
      g.sourcePath.toLowerCase() === path.toLowerCase() ||
      Boolean(executable && g.executable.toLowerCase() === executable.toLowerCase()))
    const existing = find(this.list())
    if (existing) return existing
    const { iconLocation, ...parsed } = await parseSource(path)
    if (discovered && (parsed.executable.toLowerCase() !== localPath(discovered.executable).toLowerCase() ||
        parsed.workingDir.toLowerCase() !== localPath(discovered.workingDir).toLowerCase()))
      throw new ApiError(409, 'discovered_target_changed')
    if (!statSync(parsed.executable, { throwIfNoEntry: false })?.isFile()) throw new ApiError(404, 'missing_executable')
    let png: Buffer | undefined
    for (const candidate of new Set([iconLocation, parsed.executable])) {
      if (!candidate) continue
      try { png = await this.icon(localPath(candidate)); break } catch { /* optional cover */ }
    }
    const rows = this.list()
    const concurrent = find(rows, discovered ? parsed.executable : undefined)
    if (concurrent) return concurrent
    const id = 'game_' + randomUUID()
    const now = Date.now()
    if (discovered) parsed.name = discovered.name.trim().slice(0, 256)
    const game: GameEntry = {
      ...parsed, id, createdAt: now, updatedAt: now, adaptGameConfig: true, apolloManaged: true, apolloAppName: parsed.name,
      launchMode: 'detached', useVirtualDisplay: true, iconPath: null,
      defaultLayoutId: /^longshot$/i.test(parsed.name) ? 'preset_longshot_default' : 'preset_action_standard',
    }
    if (png) {
      try {
        atomicWrite(this.iconFile(id), png)
        game.iconPath = 'data/icons/' + id + '.png'
      } catch { /* cache permission failures must not block import */ }
    }
    this.table.write([...rows, game])
    return game
  }

  recordPlay(id: string, timestamp: number) {
    const rows = this.list()
    const game = rows.find(row => row.id === id)
    if (!game) throw new ApiError(404, 'unknown_game')
    game.lastPlayedAt = Math.max(game.lastPlayedAt ?? 0, timestamp)
    game.playCount = (game.playCount ?? 0) + 1
    this.table.write(rows)
  }

  edit(id: string, patch: Edit) {
    const rows = this.list()
    const current = rows.find(g => g.id === id)
    if (!current) throw new ApiError(404, 'unknown_game')
    if (patch.workingDir) patch.workingDir = localPath(patch.workingDir)
    if (patch.name && !patch.apolloAppName && current.name === current.apolloAppName) patch.apolloAppName = patch.name
    Object.assign(current, patch, { updatedAt: Math.max(Date.now(), current.updatedAt + 1) })
    this.table.write(rows)
    return current
  }

  remove(id: string, sync: boolean) {
    const rows = this.list()
    const next = rows.filter(g => g.id !== id)
    if (rows.length === next.length) throw new ApiError(404, 'unknown_game')
    const synced = sync ? syncApps(this.apolloDir, next) : undefined
    this.table.write(next)
    rmSync(this.iconFile(id), { force: true })
    return synced
  }

  sync() { return syncApps(this.apolloDir, this.list()) }
}
