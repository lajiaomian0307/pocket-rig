import { existsSync, readdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it, vi } from 'vitest'
import { powershell } from '../src/core.js'
import { Games } from '../src/games/index.js'
import { createGameStatusChecker } from '../src/games/status.js'
import { base, fixture, pair, remoteAddress, temp } from './fixture.js'

describe('V2 stream stop and game window status APIs', () => {
  it('enforces shared auth on POST /stream/stop and maps unreachable Apollo to 502', async () => {
    const closeApp = vi.fn()
      .mockResolvedValueOnce(true)
      .mockResolvedValueOnce(false)
      .mockRejectedValueOnce(new Error('internal secret token'))
    const { app } = fixture({ apollo: { pin: async () => false, closeApp } })
    const url = base + '/stream/stop'

    // Unauthenticated LAN device -> 401
    expect((await app.inject({ method: 'POST', url, remoteAddress })).statusCode).toBe(401)
    expect((await app.inject({
      method: 'POST', url, remoteAddress, headers: { authorization: 'Bearer invalid' },
    })).statusCode).toBe(401)

    // Paired mobile device -> 200
    const headers = await pair(app)
    const stoppedRes = await app.inject({ method: 'POST', url, remoteAddress, headers })
    expect(stoppedRes.statusCode).toBe(200)
    expect(stoppedRes.json()).toEqual({ stopped: true })

    // Local loopback -> 200 (also accepts empty JSON object {})
    const localRes = await app.inject({ method: 'POST', url, payload: {} })
    expect(localRes.statusCode).toBe(200)
    expect(localRes.json()).toEqual({ stopped: false })

    // Rejects unexpected body fields
    expect((await app.inject({ method: 'POST', url, payload: { force: true } })).statusCode).toBe(400)

    // Apollo unreachable -> 502 without leaking upstream error details
    const errRes = await app.inject({ method: 'POST', url, remoteAddress, headers })
    expect(errRes.statusCode).toBe(502)
    expect(errRes.json()).toEqual({ error: 'apollo_unreachable' })
    expect(errRes.body).not.toContain('secret')
  })

  it('enforces auth, gameId validation, 404 lookup and stage transitions on GET /games/:gameId/status', async () => {
    const clock = () => 1_798_270_000_000
    const run = vi.fn()
      .mockResolvedValueOnce('{"running":false,"windowReady":false}')
      .mockResolvedValueOnce('{"running":true,"windowReady":false}')
      .mockResolvedValueOnce('{"running":true,"windowReady":true}')
    const games = new Games(temp(), temp(), async () => { throw Error() })
    const exe = join(temp(), 'LongshotTest.exe')
    writeFileSync(exe, '')
    const game = await games.import(exe)

    const { app } = fixture({
      now: clock,
      games,
      gameStatus: createGameStatusChecker(clock, run),
    })

    const statusUrl = base + '/games/' + game.id + '/status'

    // Unauthenticated LAN caller -> 401
    expect((await app.inject({ url: statusUrl, remoteAddress })).statusCode).toBe(401)

    const headers = await pair(app)

    // Invalid gameId format -> 400
    expect((await app.inject({ url: base + '/games/bad$id/status', remoteAddress, headers })).statusCode).toBe(400)

    // Unknown gameId -> 404
    expect((await app.inject({ url: base + '/games/game_missing_99/status', remoteAddress, headers })).statusCode).toBe(404)

    // Registered game transitions: idle -> launching -> ready
    const idle = await app.inject({ url: statusUrl, remoteAddress, headers })
    expect(idle.statusCode).toBe(200)
    expect(idle.json()).toEqual({
      gameId: game.id, running: false, windowReady: false, stage: 'idle', checkedAt: 1_798_270_000_000,
    })

    const launching = await app.inject({ url: statusUrl, remoteAddress, headers })
    expect(launching.json()).toEqual({
      gameId: game.id, running: true, windowReady: false, stage: 'launching', checkedAt: 1_798_270_000_000,
    })

    const ready = await app.inject({ url: statusUrl })
    expect(ready.json()).toEqual({
      gameId: game.id, running: true, windowReady: true, stage: 'ready', checkedAt: 1_798_270_000_000,
    })
  })

  it('bounds hung game-status probe within timeout and degrades gracefully to idle', async () => {
    const slowRunner = vi.fn((_file, _env, _args, _stdin, signal?: AbortSignal) => new Promise<string>((_res, rej) => {
      signal?.addEventListener('abort', () => rej(new Error('Timed out')))
    }))
    const checker = createGameStatusChecker(() => 12345, slowRunner, 60)
    const dir = temp()
    const exe = join(dir, 'SlowGame.exe')
    writeFileSync(exe, '')
    const game = await new Games(temp(), temp(), async () => { throw Error() }).import(exe)
    const res = await checker(game)
    expect(res).toEqual({ gameId: game.id, running: false, windowReady: false, stage: 'idle', checkedAt: 12345 })
  })

  it('exposes POST /desktop/shortcut exclusively to local callers', async () => {
    const createShortcut = vi.fn().mockResolvedValue({ shortcutPath: 'C:\\Users\\Test\\Desktop\\Game Connector.lnk', created: true })
    const { app } = fixture({ createShortcut })
    const headers = await pair(app)
    expect((await app.inject({ method: 'POST', url: base + '/desktop/shortcut', remoteAddress, headers })).statusCode).toBe(403)
    const ok = await app.inject({ method: 'POST', url: base + '/desktop/shortcut' })
    expect(ok.statusCode).toBe(200)
    expect(ok.json()).toEqual({ shortcutPath: 'C:\\Users\\Test\\Desktop\\Game Connector.lnk', created: true })
  })
})

describe.runIf(process.platform === 'win32')('Windows PowerShell bridge game-status & desktop shortcut verification', () => {
  const longshotDir = 'D:\\Games\\Longshot'
  const longshotExe = join(longshotDir, 'LongshotLauncher.exe')

  it.runIf(existsSync(longshotExe))('probes real D:\\Games\\Longshot status as idle when not running', async () => {
    const games = new Games(temp(), temp(), async () => { throw Error() })
    const game = await games.import(longshotDir)
    const checker = createGameStatusChecker(() => 1_798_270_111_000)
    const status = await checker(game)
    expect(status).toEqual({
      gameId: game.id,
      running: false,
      windowReady: false,
      stage: 'idle',
      checkedAt: 1_798_270_111_000,
    })
  })

  it('rejects untrusted, UNC, relative or non-executable parameters in windows-bridge.ps1 game-status', async () => {
    for (const [exe, dir] of [
      ['\\\\attacker\\share\\evil.exe', 'C:\\Games'],
      ['..\\relative\\game.exe', 'C:\\Games'],
      ['C:\\Games\\script.bat', 'C:\\Games'],
      ['C:\\Games\\"quote".exe', 'C:\\Games'],
      ['C:\\Games\\game.exe', '\\\\attacker\\share'],
      ['', 'C:\\Games'],
    ] as const) {
      await expect(
        powershell('windows-bridge.ps1', { GC_GAME_EXE: exe, GC_GAME_WORKDIR: dir }, ['game-status']),
      ).rejects.toThrow()
    }
  })

  it('verifies create-desktop-shortcut.ps1 -WhatIf writes nothing and real TargetDir creation is idempotent', async () => {
    const targetDir = temp()
    const whatIfOut = await powershell('create-desktop-shortcut.ps1', {}, ['-TargetDir', targetDir, '-WhatIf'])
    expect(whatIfOut).toContain('Game Connector.lnk')
    expect(readdirSync(targetDir)).toEqual([])

    const firstRaw = await powershell('create-desktop-shortcut.ps1', {}, ['-TargetDir', targetDir, '-Json'])
    const first = JSON.parse(firstRaw)
    expect(first).toMatchObject({
      shortcutPath: join(targetDir, 'Game Connector.lnk'),
      created: true,
      upToDate: true,
    })
    expect(first.targetPath).toMatch(/electron\.exe$/i)
    expect(existsSync(first.shortcutPath)).toBe(true)

    const second = JSON.parse(await powershell('create-desktop-shortcut.ps1', {}, ['-TargetDir', targetDir, '-Json']))
    expect(second).toMatchObject({
      shortcutPath: join(targetDir, 'Game Connector.lnk'),
      created: false,
      upToDate: true,
    })
  })
})
