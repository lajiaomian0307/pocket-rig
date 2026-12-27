import { writeFileSync } from 'node:fs'
import { join, win32 } from 'node:path'
import { expect, it, vi } from 'vitest'
import { Games, type GameEntry } from '../src/games/index.js'
import { createGameScanner, type GameCandidate } from '../src/games/scanner.js'
import { base, fixture, pair, remoteAddress, temp } from './fixture.js'

const steam = 'C:/Steam'
const library = 'E:/Library'
const epic = 'C:/ProgramData/Manifests'
const shortcuts = 'C:/Desktop'
const longshot = 'D:/Games/Longshot/Longshot.lnk'
const windows = (file: string) => win32.normalize(file)

function fakeIO(files: Record<string, string>, targets: Record<string, string> = {}) {
  const contents = new Map(Object.entries(files).map(([file, data]) => [windows(file), data]))
  const folders = new Map<string, Map<string, boolean>>()
  for (const file of contents.keys()) {
    let parent = win32.dirname(file)
    let child = file
    let directory = false
    while (child !== parent) {
      if (!folders.has(parent)) folders.set(parent, new Map())
      folders.get(parent)!.set(win32.basename(child), directory)
      child = parent
      parent = win32.dirname(child)
      directory = true
    }
  }
  return {
    async *entries(dir: string) {
      for (const [name, directory] of folders.get(windows(dir)) ?? []) {
        yield { name, isDirectory: () => directory, isFile: () => !directory }
      }
    },
    read: async (file: string) => contents.get(windows(file)) ?? '',
    isFile: async (file: string) => contents.has(windows(file)),
    isDirectory: async (dir: string) => folders.has(windows(dir)),
    shortcuts: vi.fn(async (files: string[]) => Object.entries(targets)
      .filter(([file]) => files.some(path => windows(path) === windows(file)))
      .map(([path, executable]) => ({ path: windows(path), executable: windows(executable), workingDir: '' }))),
  }
}

it('discovers Steam libraries, Epic manifests, the Longshot shortcut and local game shortcuts', async () => {
  const steamGame = library + '/steamapps/common/SteamGame'
  const epicGame = 'E:/Epic/EpicGame'
  const file = 'E:/Games/Retro/Retro.exe'
  const lnk = shortcuts + '/Games/Retro.lnk'
  const launch = 'D:/Games/Longshot/LongshotLauncher.exe'
  const io = fakeIO({
    [steam + '/steamapps/libraryfolders.vdf']: '"libraryfolders" { "1" { "path" "E:\\Library" } }',
    [library + '/steamapps/appmanifest_11.acf']: '"AppState" { "name" "Steam Game" "installdir" "SteamGame" }',
    [library + '/steamapps/appmanifest_12.acf']: '"AppState" { "name" "Unsafe" "installdir" "../outside" }',
    [steamGame + '/Binaries/Win64/SteamGame-Win64-Shipping.exe']: '',
    [steamGame + '/Setup.exe']: '',
    [steamGame + '/UnityCrashHandler64.exe']: '',
    [steamGame + '/_CommonRedist/SteamGame.exe']: '',
    [epic + '/123.item']: JSON.stringify({ DisplayName: 'Epic Game', InstallLocation: epicGame, LaunchExecutable: 'Epic.exe' }),
    [epic + '/ignore.item']: 'bad json',
    [epic + '/outside.item']: JSON.stringify({ DisplayName: 'Wrong', InstallLocation: epicGame, LaunchExecutable: '../Wrong.exe' }),
    [epicGame + '/Epic.exe']: '',
    ['E:/Epic/Wrong.exe']: '',
    [file]: '', [lnk]: '', [longshot]: '', [launch]: '', [shortcuts + '/Twin.lnk']: '',
    [shortcuts + '/Uninstall Retro.lnk']: '', [shortcuts + '/Installer.lnk']: '',
    [shortcuts + '/Games/Deep/a/b/Excluded.lnk']: '',
  }, {
    [lnk]: file, [longshot]: launch, [shortcuts + '/Twin.lnk']: epicGame + '/Epic.exe',
    [shortcuts + '/Uninstall Retro.lnk']: file, [shortcuts + '/Installer.lnk']: file,
    [shortcuts + '/Games/Deep/a/b/Excluded.lnk']: file,
  })
  const result = await createGameScanner({ steam: [steam], epic, shortcuts: [shortcuts], longshot }, io)([
    { sourcePath: 'C:/Other/Epic.lnk', executable: (epicGame + '/Epic.exe').toUpperCase() } as GameEntry,
  ])
  expect(result.map(row => [row.source, row.name, row.alreadyImported])).toEqual([
    ['longshot', 'Longshot', false], ['steam', 'Steam Game', false], ['epic', 'Epic Game', true], ['shortcut', 'Retro', false],
  ])
  expect(result[1]?.executable).toBe(windows(steamGame + '/Binaries/Win64/SteamGame-Win64-Shipping.exe'))
  expect(io.shortcuts.mock.calls[0]?.[0]).toEqual(expect.arrayContaining([windows(lnk), windows(longshot)]))
  expect(io.shortcuts.mock.calls[0]?.[0].join()).not.toMatch(/Uninstall|Installer|Excluded/)
})

it('bounds enumeration and returns partial results if a launcher stalls', async () => {
  const huge = Array.from({ length: 3000 }, (_, n) => [shortcuts + '/' + n + '.lnk', ''])
  const io = fakeIO(Object.fromEntries(huge))
  const stalled = vi.fn(async () => new Promise<string>(() => {}))
  const result = await createGameScanner({ steam: [steam], shortcuts: [shortcuts] }, { ...io, read: stalled }, 200)([])
  expect(result).toEqual([])
  expect(stalled).toHaveBeenCalledTimes(1)
  expect(io.shortcuts.mock.calls[0]?.[0]).toHaveLength(200)
})

it('keeps discovery and batch import local, reports partial failure, avoids duplicates and optionally syncs Apollo', async () => {
  const dir = temp(), apolloDir = temp()
  const source = join(dir, 'fixture.exe')
  writeFileSync(source, '')
  const games = new Games(dir, apolloDir, async () => { throw Error() })
  const sync = vi.spyOn(games, 'sync').mockReturnValue({ changed: false, managed: 1, backup: null })
  const candidate: GameCandidate = {
    source: 'steam', name: 'Fixture Title', path: source, executable: source, workingDir: dir, alreadyImported: false,
  }
  const scanner = vi.fn(async () => [candidate])
  const { app } = fixture({ games, gameScanner: scanner })
  const discover = base + '/games/discover', batch = base + '/games/import-batch'
  const payload = { paths: [source, join(dir, 'unknown.exe')], syncApollo: true }
  const headers = await pair(app)
  expect((await app.inject({ url: discover, remoteAddress, headers })).statusCode).toBe(403)
  expect((await app.inject({ method: 'POST', url: batch, payload, remoteAddress, headers })).statusCode).toBe(403)
  expect((await app.inject({ url: discover })).json()).toEqual([candidate])
  expect(games.list()).toEqual([])
  expect((await app.inject({ method: 'POST', url: batch, payload })).json()).toMatchObject({
    imported: [{ name: 'Fixture Title', executable: source }], failures: [{ error: 'unknown_candidate' }],
    sync: { changed: false, reloaded: false, managed: 1 },
  })
  expect(sync).toHaveBeenCalledOnce()
  expect(scanner).toHaveBeenCalledOnce()
  expect((await app.inject({ method: 'POST', url: batch, payload: { paths: [source] } })).statusCode).toBe(200)
  expect(games.list()).toHaveLength(1)
  expect((await app.inject({ url: discover })).json()[0]).toMatchObject({ alreadyImported: true })
})
