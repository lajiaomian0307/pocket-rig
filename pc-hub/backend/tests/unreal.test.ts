import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { expect, it } from 'vitest'
import { GameConfigAdapterRegistry, UnrealIniAdapter } from '../src/games/adapters/index.js'
import type { GameEntry } from '../src/games/index.js'
import { temp } from './fixture.js'

const target = { width: 2560, height: 1440, fps: 144 }
const original = '[/Script/Engine.GameUserSettings]\r\nResolutionSizeX=1280 ; comment\r\nFullscreenMode=0\r\n' +
  'AudioQualityLevel=3\r\n[/Script/Other.Section]\r\nResolutionSizeX=750\r\n'

function ini(root: string, dir: string, bytes = Buffer.from(original), platform = 'Windows') {
  const file = join(root, dir, 'Saved', 'Config', platform, 'GameUserSettings.ini')
  mkdirSync(dirname(file), { recursive: true })
  writeFileSync(file, bytes)
  return file
}

function setup() {
  const workingDir = temp(), local = temp(), backup = temp()
  const game = {
    id: 'game_123', name: 'Fixture Game', executable: join(workingDir, 'FixtureGame.exe'), workingDir, updatedAt: 1,
  } as GameEntry
  return { game, local, backup, adapter: new UnrealIniAdapter(local) }
}

it.each(['utf8-bom', 'utf16le', 'utf16be'])('patches only Unreal settings and restores original %s bytes after repeated prepares', async format => {
  const { game, local, backup, adapter } = setup()
  const bytes = format === 'utf8-bom' ? Buffer.from('\uFEFF' + original) : Buffer.from('\uFEFF' + original, 'utf16le')
  if (format === 'utf16be') bytes.swap16()
  const file = ini(local, 'FixtureGame', bytes, 'WindowsNoEditor')
  expect(adapter.detect(game)).toEqual({ targetPath: file })
  expect(await adapter.apply(game, target, backup)).toMatchObject({ applied: true, adapterId: 'unreal-ini' })
  expect(await adapter.apply(game, { ...target, fps: 120 }, backup)).toMatchObject({ applied: true })
  const patched = readFileSync(file)
  if (format === 'utf16be') patched.swap16()
  const text = patched.toString(format === 'utf8-bom' ? 'utf8' : 'utf16le')
  for (const row of ['ResolutionSizeX=2560 ; comment', 'ResolutionSizeY=1440', 'LastUserConfirmedResolutionSizeX=2560',
    'LastUserConfirmedResolutionSizeY=1440', 'FullscreenMode=1', 'FrameRateLimit=120.000000', 'AudioQualityLevel=3',
    '[/Script/Other.Section]\r\nResolutionSizeX=750']) expect(text).toContain(row)
  expect(await adapter.restore(game.id, backup)).toEqual({ restored: true })
  expect(readFileSync(file)).toEqual(bytes)
  expect(existsSync(join(backup, game.id + '.json'))).toBe(false)
})

it('rejects ambiguous locations and ambiguous INI sections before creating a backup', async () => {
  const { game, local, backup, adapter } = setup()
  const bad = Buffer.from(original + '[/Script/Project.ProjectGameUserSettings]\n')
  const file = ini(game.workingDir, '', bad)
  expect(adapter.detect(game)).toEqual({ targetPath: file })
  await expect(adapter.apply(game, target, backup)).rejects.toThrow('Ambiguous')
  expect(readFileSync(file)).toEqual(bad)
  expect(existsSync(join(backup, game.id + '.json'))).toBe(false)
  ini(local, 'FixtureGame')
  expect(adapter.detect(game)).toBeNull()
})

it('retains a tampered backup without writing its content and restores a valid Unreal backup through the registry', async () => {
  const { game, adapter, backup } = setup()
  const file = ini(game.workingDir, '')
  const registry = new GameConfigAdapterRegistry(backup, () => [game], async () => ({
    gameId: game.id, running: false, windowReady: false, checkedAt: 0, stage: 'idle',
  }), [adapter])
  expect(await registry.prepareForStream(game, target)).toMatchObject({ applied: true })
  const backupFile = join(backup, 'runtime/config-backups', game.id + '.json')
  const valid = readFileSync(backupFile, 'utf8')
  const patched = readFileSync(file)
  writeFileSync(backupFile, JSON.stringify({ ...JSON.parse(valid), originalBase64: 'eA==' }))
  await expect(registry.restoreForGame(game.id)).rejects.toThrow('backup hash')
  expect(readFileSync(file)).toEqual(patched)
  expect(registry.pending(game.id)).toBe(true)
  writeFileSync(backupFile, valid)
  expect(await registry.restoreForGame(game.id)).toEqual({ restored: true })
  expect(readFileSync(file, 'utf8')).toBe(original)
})
