import { execFileSync } from 'node:child_process'
import { copyFileSync, existsSync, readFileSync, readdirSync, unlinkSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { expect, it } from 'vitest'
import { scripts } from '../src/core.js'
import { temp } from './fixture.js'

// Execute the real bridge in a disposable directory, with no native entry points.
// The fake driver rejects any write to the panel's mode or an unvalidated path.
function isolatedBridge() {
  const dir = temp()
  const source = readFileSync(join(scripts, 'windows-display.cs'), 'utf8')
  const mock = readFileSync(join(import.meta.dirname, 'fixtures/display-api.cs'), 'utf8')
  const stub = source.replace(/\[DllImport[\s\S]*?(?=static void Check\()/, () => mock + '\n    ')
  expect(stub).not.toMatch(/DllImport|user32\.dll|static extern/i)
  expect(stub).toContain('GC_MOCK_SCENARIO')
  const cs = join(dir, 'windows-display.cs')
  const ps = join(dir, 'windows-bridge.ps1')
  const cache = join(dir, 'GameConnector/cache')
  writeFileSync(cs, stub)
  copyFileSync(join(scripts, 'windows-bridge.ps1'), ps)
  function run(scenario: string, op = 'ensure-extended-display') {
    const raw = execFileSync('powershell.exe',
      ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', ps, op],
      { windowsHide: true, timeout: 12000, encoding: 'utf8', stdio: 'pipe', env: {
        ...process.env, LOCALAPPDATA: dir, GC_MOCK_SCENARIO: scenario, GC_MAKE_VIRTUAL_PRIMARY: '1',
        GC_TARGET_WIDTH: '2560', GC_TARGET_HEIGHT: '1440', GC_TARGET_FPS: '144',
      } })
    return JSON.parse(raw)
  }
  return { run, cache, cs }
}

it.runIf(process.platform === 'win32')('splits a projected clone through the laptop source or native Extend, then reuses the DLL', () => {
  const { run, cache, cs } = isolatedBridge()
  const expected = { topology: 'extended', physicalActive: true, virtualIsPrimary: true,
    virtualDisplayWidth: 2560, virtualDisplayHeight: 1440, virtualDisplayHz: 144,
    physicalRect: { left: 2560, top: 0, right: 5120, bottom: 1600 } }
  expect(run('projected')).toMatchObject(expected)
  expect(existsSync(join(cache, 'GcDisplay.v9.dll'))).toBe(true)
  expect(readdirSync(cache)).toEqual(['GcDisplay.v9.dll'])
  unlinkSync(cs) // A fresh process must be able to load the warm cache without csc.
  expect(run('virtual')).toMatchObject(expected)
  expect(run('native')).toMatchObject(expected)
  expect(run('nearest')).toMatchObject({ ...expected, virtualDisplayHz: 120 })
  expect(run('current')).toMatchObject({ topology: 'extended', physicalActive: true,
    virtualIsPrimary: true, virtualDisplayWidth: 1920, virtualDisplayHz: 60, physicalRect: { left: 1920 } })
  expect(run('projected', 'display-topology').topology).toBe('cloned')
  expect(() => run('rejected')).toThrow(/Display API failed/)
}, 45000)

it.runIf(process.platform === 'win32')('falls back to an in-memory bridge when the cache directory is unavailable', () => {
  const { run, cache } = isolatedBridge()
  writeFileSync(join(cache, '..'), 'blocked')
  expect(run('projected', 'display-topology').topology).toBe('cloned')
  expect(existsSync(cache)).toBe(false)
})

it.runIf(process.platform === 'win32')('validates and applies only the physical path during emergency restore', () => {
  const { run } = isolatedBridge()
  expect(run('single-restore', 'restore-single-physical')).toMatchObject({
    topology: 'single_physical', physicalActive: true, virtualActive: false,
    physicalRect: { left: 0, top: 0, right: 2560, bottom: 1600 },
  })
  expect(() => run('single-denied', 'restore-single-physical')).toThrow(/Display\s+API failed/)
}, 20000)
