import { existsSync, readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { expect, it, vi } from 'vitest'
import { powershell } from '../src/core.js'
import { Games } from '../src/games/index.js'
import { launchGame } from '../src/games/launch.js'
import { base, fixture, remoteAddress, pair, temp } from './fixture.js'

it('serves only local build assets and SPA routes, never falls back for API or unknown files', async () => {
  const frontend = temp()
  writeFileSync(join(frontend, 'index.html'), '<title>Game Connector</title>')
  writeFileSync(join(frontend, 'app.js'), 'test()')
  writeFileSync(join(frontend, '.env'), 'not public')
  const { app } = fixture({ frontend })
  expect((await app.inject('/')).body).toContain('Game Connector')
  expect((await app.inject('/pair')).headers['content-security-policy']).toContain("frame-ancestors 'none'")
  expect((await app.inject('/app.js?hash=2')).body).toBe('test()')
  for (const url of ['/api/unknown', '/api/v1/nope', '/unknown.css', '/%2e%2e/file.js']) {
    expect((await app.inject(url)).statusCode).toBe(404)
  }
  expect((await app.inject('/.env')).body).not.toContain('not public')
  const headers = await pair(app)
  for (const [method, url] of [
    ['GET','/'], ['GET','/app.js'], ['GET','/pair'], ['GET',base + '/apollo/status'],
    ['POST',base + '/apollo/credentials'], ['POST',base + '/core/bootstrap'],
    ['POST',base + '/apollo/restart'], ['POST',base + '/apollo/sanitize-devices'], ['POST',base + '/desktop/shortcut'],
    ['POST',base + '/games/x/launch-test'], ['GET',base + '/local/status'], ['POST',base + '/doctor/refresh'],
  ] as const) {
    expect((await app.inject({ method, url, headers, remoteAddress })).statusCode, url).toBe(403)
  }
  expect((await app.inject({ method: 'POST', url: base + '/pair/session',
    headers: { host: '127.0.0.1:19527', origin: 'http://127.0.0.1:8080' } })).statusCode).toBe(403)
})

it.runIf(process.platform === 'win32')('protects Unicode credentials, replaces atomically and sanitizes verification failures', async () => {
  const verify = vi.fn().mockRejectedValueOnce(new Error('不应泄露')).mockResolvedValueOnce(false).mockResolvedValueOnce(true)
  const { app, cfg } = fixture({ apollo: { pin: async () => false, verify } })
  const status = base + '/apollo/status'
  expect((await app.inject(status)).json()).toEqual({
    credentialsConfigured: false, configDir: cfg.apolloDir, managedReady: false, hasExistingState: false, binaryPath: null, runtimeMode: 'not_installed', enginePid: null,
    elevated: false, virtualDisplayApiAvailable: null, lastVirtualDisplayError: null, nonAsciiDevices: [],
  })
  const save = (payload: object) => app.inject({ method: 'POST', url: base + '/apollo/credentials', payload })
  expect((await save({ username: 'u', password: '' })).statusCode).toBe(400)
  const file = join(cfg.dataDir, 'apollo.dpapi')
  for (const reason of ['apollo_unreachable', 'login_failed', null]) {
    const credentials = { username: '管理员 & %', password: '测试"引号 $secret ' + reason }
    const result = await save(credentials)
    expect(result.json()).toEqual(reason ? { saved: true, verified: false, reason } : { saved: true, verified: true })
    expect((await app.inject(status)).json()).toEqual({
      credentialsConfigured: true, configDir: cfg.apolloDir, managedReady: reason === null,
      hasExistingState: false, binaryPath: null, runtimeMode: 'not_installed', enginePid: null,
      elevated: false, virtualDisplayApiAvailable: null, lastVirtualDisplayError: null, nonAsciiDevices: [],
    })
    expect(readFileSync(file).includes(Buffer.from(credentials.username))).toBe(false)
    expect(readFileSync(file).includes(Buffer.from(credentials.password))).toBe(false)
    expect(JSON.parse(await powershell('windows-bridge.ps1', { GC_INPUT_FILE: file }, ['credential']))).toEqual(credentials)
  }
  expect(readdirSync(cfg.dataDir).filter(f => f.includes('.tmp'))).toEqual([])
})

it('launches only the recorded game without accepting client-side path or argument overrides', async () => {
  const launch = vi.fn()
  const games = new Games(temp(), temp(), async () => { throw Error() })
  const file = join(temp(), 'Demo app.exe')
  writeFileSync(file, '')
  const game = await games.import(file)
  games.edit(game.id, { args: '--param "含 空格" & echo' })
  const { app } = fixture({ games, launch })
  const url = base + '/games/' + game.id + '/launch-test'
  expect((await app.inject({ method: 'POST', url: base + '/games/unknown/launch-test' })).statusCode).toBe(404)
  expect((await app.inject({ method: 'POST', url, payload: { path: file } })).statusCode).toBe(400)
  expect((await app.inject({ method: 'POST', url: url + '?args=override' })).statusCode).toBe(400)
  expect((await app.inject({ method: 'POST', url })).json()).toEqual({ launched: true })
  expect(launch).toHaveBeenCalledTimes(1)
  expect(launch).toHaveBeenCalledWith(games.list()[0])
  await expect(launchGame({ ...game, executable: 'C:\\Windows\\System32\\cmd.exe' })).rejects.toThrow('invalid_game_target')
})

it.runIf(process.platform === 'win32')('passes quoted Unicode arguments and shell characters literally to a benign registered fixture', async () => {
  const cwd = temp()
  const games = new Games(temp(), temp(), async () => { throw Error() })
  const game = await games.import(process.execPath)
  writeFileSync(join(cwd, 'argv fixture.cjs'),
    "require('node:fs').writeFileSync('result.json',JSON.stringify(process.argv.slice(2)))")
  games.edit(game.id, { workingDir: cwd, args: '"argv fixture.cjs" "中文 文件" "&" "|literal|" --test' })
  const { app } = fixture({ games })
  const response = await app.inject({ method: 'POST', url: base + '/games/' + game.id + '/launch-test' })
  expect(response.statusCode).toBe(200)
  const file = join(cwd, 'result.json')
  await vi.waitFor(() => expect(existsSync(file)).toBe(true), { timeout: 5000 })
  expect(JSON.parse(readFileSync(file, 'utf8'))).toEqual(['中文 文件', '&', '|literal|', '--test'])
})
