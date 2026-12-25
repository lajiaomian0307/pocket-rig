import { constants, copyFileSync, existsSync, readFileSync } from 'node:fs'
import { randomUUID } from 'node:crypto'
import { join } from 'node:path'
import { ApiError, atomicWrite } from '../core.js'
import type { GameEntry } from '../games/index.js'

type App = Record<string, unknown>
const prefix = 'gameconnector:'
const managed = (app: App) => typeof app.gc_id === 'string' && app.gc_id.startsWith(prefix)

function buildApp(game: GameEntry, previous?: App): App {
  const command = '"' + game.executable + '"' + (game.args ? ' ' + game.args : '')
  const detached = game.launchMode === 'detached'
  return {
    ...previous, gc_id: prefix + game.id, uuid: previous?.uuid ?? randomUUID(),
    name: game.apolloAppName, 'working-dir': game.workingDir,
    'virtual-display': game.useVirtualDisplay, 'wait-all': true,
    cmd: detached ? '' : command, detached: detached ? [command] : [],
  }
}

export function syncApps(dir: string, games: GameEntry[]) {
  if (!existsSync(dir)) throw new ApiError(409, 'apollo_not_configured')
  const path = join(dir, 'apps.json')
  const before = existsSync(path) ? readFileSync(path, 'utf8') : undefined
  let doc: { apps: App[]; [key: string]: unknown }
  try {
    doc = before === undefined ? { version: 2, env: {}, apps: [] }
      : JSON.parse(before.replace(/^\uFEFF/, ''))
    if (!Array.isArray(doc.apps) || doc.apps.some(a => !a || typeof a !== 'object' || Array.isArray(a))) {
      throw new Error('Invalid apps')
    }
  } catch { throw new ApiError(409, 'invalid_apollo_apps') }

  const keep = doc.apps.filter(a => !managed(a))
  const old = new Map(doc.apps.filter(managed).map(a => [a.gc_id, a]))
  const owned = games.filter(g => g.apolloManaged).map(g => buildApp(g, old.get(prefix + g.id)))
  const apps = [...keep, ...owned]
  if (before !== undefined && JSON.stringify(apps) === JSON.stringify(doc.apps)) {
    return { changed: false, managed: owned.length }
  }
  const stamp = new Date().toISOString().replace(/[:.]/g, '-')
  const backup = 'apps.json.' + stamp + '.' + randomUUID().slice(0, 8) + '.bak'
  if (before !== undefined) copyFileSync(path, join(dir, backup), constants.COPYFILE_EXCL)
  if ((existsSync(path) ? readFileSync(path, 'utf8') : undefined) !== before) {
    throw new ApiError(409, 'apollo_apps_changed')
  }
  atomicWrite(path, JSON.stringify({ ...doc, apps }, null, 2) + '\n')
  return { changed: true, managed: owned.length, backup: before === undefined ? null : backup }
}
