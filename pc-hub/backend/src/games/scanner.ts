import { lstat, open, opendir } from 'node:fs/promises'
import { performance } from 'node:perf_hooks'
import { win32 as path } from 'node:path'
import { powershell } from '../core.js'
import type { GameEntry } from './index.js'

export interface GameCandidate {
  source: 'steam' | 'epic' | 'shortcut' | 'longshot'
  name: string
  path: string
  executable: string
  workingDir: string
  alreadyImported: boolean
}
type Candidate = Omit<GameCandidate, 'alreadyImported'>
type Entry = { name: string; isDirectory(): boolean; isFile(): boolean }
type ShortcutTarget = Pick<Candidate, 'path' | 'executable' | 'workingDir'>
interface ScanIO {
  entries(dir: string): AsyncIterable<Entry>
  read(file: string): Promise<string>
  isFile(file: string): Promise<boolean>
  isDirectory(dir: string): Promise<boolean>
  shortcuts(paths: string[], signal: AbortSignal): Promise<ShortcutTarget[]>
}
const io: ScanIO = {
  async *entries(dir) {
    if (!(await lstat(dir)).isDirectory()) return
    yield* await opendir(dir)
  },
  async read(file) {
    if (!(await lstat(file)).isFile()) return ''
    const handle = await open(file)
    try {
      const bytes = Buffer.alloc(512 * 1024 + 1)
      const { bytesRead } = await handle.read(bytes)
      return bytesRead < bytes.length ? bytes.toString('utf8', 0, bytesRead) : ''
    } finally { await handle.close() }
  },
  isFile: async file => (await lstat(file)).isFile(),
  isDirectory: async dir => (await lstat(dir)).isDirectory(),
  shortcuts: async (files, signal) => JSON.parse(await powershell(
    'windows-bridge.ps1', {}, ['scan-shortcuts'], JSON.stringify(files), signal,
  )),
}

interface Roots { steam: string[]; epic?: string; shortcuts: string[]; longshot?: string }
function windowsRoots(env = process.env): Roots {
  const dirs = (values: Array<string | undefined>, suffix: string) =>
    values.filter((dir): dir is string => Boolean(dir)).map(dir => path.join(dir, suffix))
  return {
    steam: [...dirs([env['ProgramFiles(x86)'], env.ProgramFiles], 'Steam'),
      ...dirs([env.SystemDrive && env.SystemDrive + '\\'], 'Steam')],
    ...(env.ProgramData ? { epic: path.join(env.ProgramData, 'Epic/EpicGamesLauncher/Data/Manifests') } : {}),
    shortcuts: [...dirs([env.USERPROFILE, env.PUBLIC], 'Desktop'), ...dirs([env.OneDrive], 'Desktop'),
      ...dirs([env.APPDATA, env.ProgramData], 'Microsoft/Windows/Start Menu/Programs')],
    longshot: 'D:\\Games\\Longshot\\Longshot.lnk',
  }
}

const key = (value: string) => path.normalize(value).toLowerCase()
const absoluteLocal = (value: string) => /^[a-z]:[\\/]/i.test(value) &&
  !/[:\x00-\x1f"<>|*?]/.test(value.slice(2)) && !value.split(/[\\/]/).includes('..')
const auxiliary = /unins(?:tall)?|redist|crash|(?:^|[ _.-])(?:setup|installer|updater|repair|unwise|helper)(?:[ _.-]|$)|^(?:steam|epicgameslauncher|crashreportclient|unitycrashhandler(?:32|64)|cmd|powershell|pwsh|mshta|wscript|cscript|rundll32|regsvr32|explorer|conhost|msiexec|pythonw?|node|bash|wsl)\.exe$/i
const commonApplication = /^(?:chrome|firefox|msedge|opera|brave|notepad(?:\+\+)?|code|devenv|explorer|mspaint|winword|excel|powerpnt|teams|outlook|7zFM|winrar|vlc|discord|wechat|qq)\.exe$/i
const gameExe = (file: string) => absoluteLocal(file) && /\.exe$/i.test(file) &&
  !auxiliary.test(path.basename(file)) && !commonApplication.test(path.basename(file)) && !/^[a-z]:[\\/]windows[\\/]/i.test(file)
const shortcutName = (file: string) => path.basename(file).replace(/\.lnk$/i, '')
const usefulDirectory = (file: string) => !/_commonredist|redistributables|support|crashreport|uninstall/i.test(file)
function field(source: string, name: string) {
  return [...source.matchAll(/"([^"\r\n]+)"\s+"((?:\\["\\]|[^"\r\n])*)"/g)]
    .filter(match => match[1]?.toLowerCase() === name)
    .map(match => match[2]!.replace(/\\(["\\])/g, '$1'))
}

function matchesImported(game: Candidate, existing: GameEntry[]) {
  return existing.some(entry => key(entry.sourcePath) === key(game.path) || key(entry.executable) === key(game.executable))
}

export function markImported(rows: GameCandidate[], existing: GameEntry[]) {
  return rows.map(game => ({ ...game, alreadyImported: matchesImported(game, existing) }))
}

export function createGameScanner(roots: Roots = windowsRoots(), fs: ScanIO = io, timeoutMs = 1400) {
  return async function scan(existing: GameEntry[]): Promise<GameCandidate[]> {
    const deadline = performance.now() + timeoutMs
    const controller = new AbortController()
    const active = () => !controller.signal.aborted && performance.now() < deadline
    const found: Candidate[] = []
    const add = (game: Candidate) => {
      if (active() && found.length < 300 && game.name.trim()) found.push(game)
    }
    const safeFile = (file: string) => fs.isFile(file).catch(() => false)
    const read = (file: string) => fs.read(file).catch(() => '')
    // Separate budgets keep a large Steam library from starving Epic or shortcuts.
    const entries = (budget: number) => async function* walk(dir: string, depth: number): AsyncIterable<string> {
      if (!active() || budget <= 0 || !absoluteLocal(dir)) return
      try {
        for await (const entry of fs.entries(dir)) {
          if (!active() || budget-- <= 0) return
          const file = path.join(dir, entry.name)
          if (entry.isFile()) yield file
          if (depth && entry.isDirectory() && usefulDirectory(entry.name)) yield* walk(file, depth - 1)
        }
      } catch { /* An inaccessible or removed directory is optional. */ }
    }

    async function steam() {
      const walkLibraries = entries(1400)
      const walkGames = entries(2400)
      const libraries = new Map<string, string>()
      for (const root of roots.steam.slice(0, 8)) {
        if (!active() || !absoluteLocal(root)) continue
        const vdf = await read(path.join(root, 'steamapps/libraryfolders.vdf'))
        const libraryPaths = [...field(vdf, 'path'),
          ...Array.from(vdf.matchAll(/^\s*"\d+"\s+"((?:\\["\\]|[^"\r\n])+)"\s*$/gm),
            match => match[1]!.replace(/\\(["\\])/g, '$1'))]
        for (const item of [root, ...libraryPaths].slice(0, 32)) if (absoluteLocal(item)) libraries.set(key(item), item)
      }
      const score = (file: string, folder: string, name: string) => {
        const slug = (value: string) => value.toLowerCase().replace(/[^\p{L}\p{N}]/gu, '')
        const exe = slug(path.basename(file, '.exe').replace(/-Win(?:32|64)-Shipping$/i, ''))
        return (exe === slug(folder) || exe === slug(name) ? 100 : 0) +
          (/-shipping\.exe$/i.test(file) ? 25 : 0) - file.split('\\').length
      }
      for (const library of libraries.values()) {
        const apps = path.join(library, 'steamapps')
        for await (const file of walkLibraries(apps, 0)) {
          if (!/^appmanifest_\d+\.acf$/i.test(path.basename(file))) continue
          const acf = await read(file)
          const [folder] = field(acf, 'installdir')
          const [name] = field(acf, 'name')
          if (!folder || !name || /[\\/:]/.test(folder) || folder === '..' || folder === '.') continue
          const install = path.join(apps, 'common', folder)
          let executable: string | undefined
          for await (const match of walkGames(install, 4)) {
            if (gameExe(match) && (!executable || score(match, folder, name) > score(executable, folder, name))) executable = match
          }
          if (executable) add({ source: 'steam', name, path: executable, executable, workingDir: path.dirname(executable) })
        }
      }
    }

    async function epic() {
      if (!roots.epic) return
      for await (const file of entries(300)(roots.epic, 0)) {
        if (!/\.item$/i.test(file)) continue
        try {
          const { DisplayName, InstallLocation, LaunchExecutable } = JSON.parse(await read(file))
          if (typeof DisplayName !== 'string' || typeof InstallLocation !== 'string' ||
              typeof LaunchExecutable !== 'string' || !absoluteLocal(InstallLocation)) continue
          const executable = path.resolve(InstallLocation, LaunchExecutable)
          if (!key(executable).startsWith(key(InstallLocation).replace(/\\$/, '') + '\\')) continue
          if (gameExe(executable) && await safeFile(executable))
            add({ source: 'epic', name: DisplayName, path: executable, executable, workingDir: path.dirname(executable) })
        } catch { /* Ignore invalid or partially written launcher manifests. */ }
      }
    }

    async function shortcuts() {
      const files = new Map<string, string>()
      if (roots.longshot && absoluteLocal(roots.longshot) && await safeFile(roots.longshot))
        files.set(key(roots.longshot), path.normalize(roots.longshot))
      const walk = entries(800)
      for (const dir of roots.shortcuts) {
        for await (const file of walk(dir, 3)) {
          if (files.size >= 200) break
          if (/\.lnk$/i.test(file) && !auxiliary.test(shortcutName(file))) files.set(key(file), file)
        }
      }
      if (!files.size || !active()) return
      const targets = await fs.shortcuts([...files.values()], controller.signal).catch(() => [])
      for (const { path: file, executable, workingDir } of targets) {
        if (!active()) return
        if (!files.has(key(file)) || !gameExe(executable) || !await safeFile(executable)) continue
        const dir = workingDir || path.dirname(executable)
        if (!absoluteLocal(dir) || !await fs.isDirectory(dir).catch(() => false)) continue
        if (/[\\/]Start Menu[\\/]/i.test(file) &&
            !/[\\/](?:[^\\/]*games?|steamapps|xboxgames|游戏)[\\/]/i.test(file + '\n' + executable)) continue
        add({ source: roots.longshot && key(file) === key(roots.longshot) ? 'longshot' : 'shortcut',
          name: shortcutName(file), path: file, executable, workingDir: dir })
      }
    }

    let timer: ReturnType<typeof setTimeout> | undefined
    try {
      await Promise.race([Promise.all([steam(), epic(), shortcuts()]),
        new Promise<void>(resolve => { timer = setTimeout(resolve, timeoutMs) })])
    } finally { clearTimeout(timer); controller.abort() }
    const priority = { longshot: 0, steam: 1, epic: 2, shortcut: 3 }
    const unique = new Map<string, Candidate>()
    for (const game of found.sort((a, b) => priority[a.source] - priority[b.source] || a.name.localeCompare(b.name))) {
      const target = key(game.executable)
      if (!unique.has(target)) unique.set(target, game)
    }
    return [...unique.values()].map(game => ({ ...game, alreadyImported: matchesImported(game, existing) }))
  }
}
