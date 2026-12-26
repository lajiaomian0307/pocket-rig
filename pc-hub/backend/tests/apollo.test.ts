import { existsSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it, vi } from 'vitest'
import { apolloClient } from '../src/apollo/client.js'
import { syncApps } from '../src/apollo/apps.js'
import { Games } from '../src/games/index.js'
import { base, fixture, temp } from './fixture.js'

describe('Apollo sync ownership and backups', () => {
  it('preserves Desktop, unknown keys, foreign markers and backup bytes, skips no-op resync', async () => {
    const dir = temp()
    const original = { env: { DATA: 'a' }, version: 2, custom: [1,2], apps: [
      { name: 'Desktop', uuid: 'keep', 'prep-cmd': [{ do: 'abc' }] },
      { name: '手工游戏', gc_id: 'someone-else', custom: 1 },
    ] }
    const file = join(dir, 'apps.json')
    const bytes = '\uFEFF' + JSON.stringify(original)
    writeFileSync(file, bytes)
    const exe = join(temp(), '带 空格.exe')
    writeFileSync(exe, '')
    const g = await new Games(temp(), dir, async () => { throw Error() }).import(exe)
    g.args = '--play "D:\\游戏 1" --profile default'
    const result = syncApps(dir, [g])
    expect(result.changed).toBe(true)
    expect(readFileSync(join(dir, result.backup!), 'utf8')).toBe(bytes)
    const before = readFileSync(file, 'utf8')
    const doc = JSON.parse(before)
    expect(doc).toMatchObject({ ...original, apps: expect.any(Array) })
    expect(doc.apps.slice(0,2)).toEqual(original.apps)
    expect(doc.apps[2]).toMatchObject({
      gc_id: 'gameconnector:' + g.id, uuid: expect.any(String), cmd: '', 'working-dir': g.workingDir,
      'virtual-display': true, detached: ['"' + exe + '" ' + g.args],
    })
    expect(syncApps(dir, [g]).changed).toBe(false)
    expect(readdirSync(dir)).toHaveLength(2)
    expect(readFileSync(file, 'utf8')).toBe(before)
    syncApps(dir, [{ ...g, launchMode: 'cmd', useVirtualDisplay: false }])
    const updated = JSON.parse(readFileSync(file, 'utf8')).apps
    expect(updated[2]).toMatchObject({ uuid: doc.apps[2].uuid, cmd: doc.apps[2].detached[0],
      detached: [], 'virtual-display': false })
    syncApps(dir, [])
    expect(JSON.parse(readFileSync(file, 'utf8'))).toEqual(original)
    expect(readdirSync(dir).filter(f => f.endsWith('.bak'))).toHaveLength(3)
    expect(readdirSync(dir).filter(f => f.endsWith('.tmp'))).toEqual([])
  })

  it('fails closed when apps.json is malformed, preserving original bytes', () => {
    const dir = temp()
    const target = join(dir, 'apps.json')
    for (const value of ['{bad','null','{"apps":{}}','{"apps":[null]}']) {
      writeFileSync(target, value)
      expect(() => syncApps(dir, [])).toThrow('invalid_apollo_apps')
      expect(readFileSync(target, 'utf8')).toBe(value)
    }
    expect(() => syncApps(join(dir, 'missing'), [])).toThrow('apollo_not_configured')
    expect(existsSync(join(dir, 'missing'))).toBe(false)
    expect(readdirSync(dir)).toEqual(['apps.json'])
  })
})

it('logs in, relays Apollo payload with session cookie and never changes global TLS', async () => {
  const original = process.env.NODE_TLS_REJECT_UNAUTHORIZED
  const request = vi.fn().mockResolvedValueOnce({ status: true, cookie: 'auth=test' })
    .mockResolvedValue({ status: true })
  const credentials = { username: 'admin', password: 'test-only' }
  const client = apolloClient(temp(), request, async () => credentials)
  expect(await client.pin('0012','手机')).toBe(true)
  expect(await client.pin('0034','手机')).toBe(true)
  expect(request.mock.calls).toEqual([
    ['/api/login', credentials],
    ['/api/pin', { pin: '0012', name: '手机' }, 'auth=test'],
    ['/api/pin', { pin: '0034', name: '手机' }, 'auth=test'],
  ])
  expect(process.env.NODE_TLS_REJECT_UNAUTHORIZED).toBe(original)
})

it('renews an expired Apollo session once and never resends a rejected PIN', async () => {
  const post = vi.fn()
    .mockResolvedValueOnce({ status: true, cookie: 'auth=one' })
    .mockResolvedValueOnce({ status: true })
    .mockResolvedValueOnce({ status: false, expired: true })
    .mockResolvedValueOnce({ status: true, cookie: 'auth=two' })
    .mockResolvedValueOnce({ status: true })
    .mockResolvedValueOnce({ status: false })
  const client = apolloClient(temp(), post, async () => ({ username: 'test', password: 'test' }))
  expect(await client.pin('1234', 'phone')).toBe(true)
  expect(await client.pin('2345', 'phone')).toBe(true)
  expect(await client.pin('3456', 'phone')).toBe(false)
  expect(post).toHaveBeenCalledTimes(6)
  expect(post).toHaveBeenLastCalledWith('/api/pin', { pin: '3456', name: 'phone' }, 'auth=two')
})

describe('V2 managed Apollo client: restart, closeApp, bootstrap and auto-reload', () => {
  it('recognizes ECONNRESET / socket hang up on restart, polls 47990 recovery and clears stale session', async () => {
    const resetError = Object.assign(new Error('socket hang up'), { code: 'ECONNRESET' })
    const post = vi.fn()
      .mockResolvedValueOnce({ status: true, cookie: 'auth=before' })
      .mockRejectedValueOnce(resetError)
      .mockResolvedValueOnce({ status: true, cookie: 'auth=after' })
      .mockResolvedValueOnce({ status: true })
    const probe = vi.fn()
      .mockResolvedValueOnce(false)
      .mockResolvedValueOnce(false)
      .mockResolvedValueOnce(true)
    const sleep = vi.fn().mockResolvedValue(undefined)
    const creds = { username: 'gc_core_1234abcd', password: 'secret' }
    const client = apolloClient(temp(), post, async () => creds, probe, sleep)

    expect(await client.restart()).toBe(true)
    expect(sleep).toHaveBeenCalledTimes(3)
    expect(sleep).toHaveBeenCalledWith(400)
    expect(probe).toHaveBeenCalledTimes(3)
    // Session was invalidated across restart, so closeApp re-authenticates cleanly.
    expect(await client.closeApp()).toBe(true)
    expect(post.mock.calls).toEqual([
      ['/api/login', creds],
      ['/api/restart', {}, 'auth=before'],
      ['/api/login', creds],
      ['/api/apps/close', {}, 'auth=after'],
    ])
  })

  it('returns false when restart recovery times out after 8s and renews expired session on closeApp', async () => {
    const post = vi.fn()
      .mockResolvedValueOnce({ status: true, cookie: 'auth=s1' })
      .mockResolvedValueOnce({ status: true })
    const probe = vi.fn().mockResolvedValue(false)
    const sleep = vi.fn().mockResolvedValue(undefined)
    const client = apolloClient(temp(), post, async () => ({ username: 'u', password: 'p' }), probe, sleep)

    expect(await client.restart()).toBe(false)
    expect(probe).toHaveBeenCalledTimes(20)
    expect(sleep).toHaveBeenCalledTimes(20)

    const postClose = vi.fn()
      .mockResolvedValueOnce({ status: true, cookie: 'auth=old' })
      .mockResolvedValueOnce({ status: false, expired: true })
      .mockResolvedValueOnce({ status: true, cookie: 'auth=new' })
      .mockResolvedValueOnce({ status: true })
    const client2 = apolloClient(temp(), postClose, async () => ({ username: 'u', password: 'p' }))
    expect(await client2.verify()).toBe(true)
    expect(await client2.closeApp()).toBe(true)
    expect(postClose).toHaveBeenCalledTimes(4)
    expect(postClose).toHaveBeenLastCalledWith('/api/apps/close', {}, 'auth=new')
  })

  it('handles all three POST /core/bootstrap scenarios without overwriting existing user state or leaking secrets', async () => {
    // Scenario A: apollo.dpapi exists and apollo.verify() succeeds
    const verifyA = vi.fn().mockResolvedValue(true)
    const execA = vi.fn()
    const { app: appA, cfg: cfgA } = fixture({ apollo: { pin: async () => false, verify: verifyA }, bootstrapExec: execA })
    writeFileSync(join(cfgA.dataDir, 'apollo.dpapi'), 'existing-encrypted-blob')
    const resA = await appA.inject({ method: 'POST', url: base + '/core/bootstrap' })
    expect(resA.statusCode).toBe(200)
    expect(resA.json()).toEqual({ mode: 'managed', ready: true, initialized: false })
    expect(verifyA).toHaveBeenCalledTimes(1)
    expect(execA).not.toHaveBeenCalled()
    expect(readFileSync(join(cfgA.dataDir, 'apollo.dpapi'), 'utf8')).toBe('existing-encrypted-blob')

    // Scenario C: sunshine_state.json already has a manual username, apollo.dpapi missing
    const execC = vi.fn()
    const restartC = vi.fn()
    const { app: appC, cfg: cfgC } = fixture({
      apollo: { pin: async () => false, restart: restartC },
      bootstrapExec: execC,
    })
    const stateJson = JSON.stringify({ username: 'manual_admin', root: { named_devices: ['GT8 Pro'] } })
    writeFileSync(join(cfgC.apolloDir, 'sunshine_state.json'), stateJson)
    const statusBeforeC = (await appC.inject(base + '/apollo/status')).json()
    expect(statusBeforeC).toMatchObject({
      credentialsConfigured: false, hasExistingState: true, managedReady: false,
    })
    expect(JSON.stringify(statusBeforeC)).not.toContain('manual_admin')
    const resC = await appC.inject({ method: 'POST', url: base + '/core/bootstrap' })
    expect(resC.statusCode).toBe(200)
    expect(resC.json()).toEqual({
      mode: 'external_auth_needed', ready: false, reason: 'existing_credentials_need_bind',
    })
    expect(execC).not.toHaveBeenCalled()
    expect(restartC).not.toHaveBeenCalled()
    expect(readFileSync(join(cfgC.apolloDir, 'sunshine_state.json'), 'utf8')).toBe(stateJson)

    // Scenario B: fresh / uninitialized sunshine_state.json (no username) -> silent zero-web initialization
    const apolloRoot = temp()
    const apolloConfigDir = join(apolloRoot, 'config')
    mkdirSync(apolloConfigDir, { recursive: true })
    const fakeBinary = join(apolloRoot, 'sunshine.exe')
    writeFileSync(fakeBinary, '')
    writeFileSync(join(apolloConfigDir, 'sunshine_state.json'), JSON.stringify({ root: { uniqueid: 'dev-1' } }))

    let capturedCreds: { username: string; password: string } | undefined
    const restartB = vi.fn().mockResolvedValue(true)
    const execB = vi.fn(async opts => {
      capturedCreds = { username: opts.username, password: opts.password }
      writeFileSync(opts.credentialFile, 'dpapi-protected')
    })
    const baseCfg = fixture().cfg
    const { app: appB } = fixture({
      cfg: { ...baseCfg, dataDir: temp(), apolloDir: apolloConfigDir },
      apollo: { pin: async () => false, restart: restartB },
      bootstrapExec: execB,
    })
    const resB = await appB.inject({ method: 'POST', url: base + '/core/bootstrap' })
    expect(resB.statusCode).toBe(200)
    expect(resB.json()).toEqual({ mode: 'managed', ready: true, initialized: true })
    expect(capturedCreds?.username).toMatch(/^gc_core_[0-9a-f]{8}$/)
    expect(Buffer.from(capturedCreds!.password, 'base64url')).toHaveLength(32)
    expect(resB.body).not.toContain(capturedCreds!.username)
    expect(resB.body).not.toContain(capturedCreds!.password)
    expect(restartB).toHaveBeenCalledTimes(1)
    expect((await appB.inject(base + '/apollo/status')).json()).toEqual({
      credentialsConfigured: true,
      configDir: apolloConfigDir,
      managedReady: true,
      hasExistingState: false,
      binaryPath: fakeBinary, runtimeMode: 'stopped', enginePid: null,
    })
  })

  it('automatically reloads Apollo when sync-apollo writes changes and skips restart when unchanged', async () => {
    const restart = vi.fn().mockResolvedValue(true)
    const { app, cfg } = fixture({ apollo: { pin: async () => false, restart } })
    writeFileSync(join(cfg.dataDir, 'apollo.dpapi'), 'encrypted')
    const exe = join(temp(), 'Game.exe')
    writeFileSync(exe, '')
    await app.inject({ method: 'POST', url: base + '/games/import', payload: { path: exe } })

    const first = await app.inject({ method: 'POST', url: base + '/games/sync-apollo' })
    expect(first.statusCode).toBe(200)
    expect(first.json()).toEqual({ changed: true, managed: 1, backup: null, reloaded: true })
    expect(restart).toHaveBeenCalledTimes(1)

    const second = await app.inject({ method: 'POST', url: base + '/games/sync-apollo' })
    expect(second.statusCode).toBe(200)
    expect(second.json()).toEqual({ changed: false, managed: 1, reloaded: false })
    expect(restart).toHaveBeenCalledTimes(1)
  })
})
