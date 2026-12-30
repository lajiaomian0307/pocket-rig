import { once } from 'node:events'
import { existsSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from 'node:fs'
import { createServer, get, type ClientRequest, type IncomingMessage } from 'node:http'
import { createServer as createHttpsServer, request, type RequestOptions } from 'node:https'
import { join } from 'node:path'
import { describe, expect, it, vi } from 'vitest'
import { apolloClient, probeStreamBusy } from '../src/apollo/client.js'
import { syncApps } from '../src/apollo/apps.js'
import { sanitizeApolloDeviceName, sanitizeApolloStateDevices } from '../src/apollo/isolation.js'
import { Games } from '../src/games/index.js'
import { loadOrCreateTlsIdentity } from '../src/network/tls.js'
import { base, fixture, pair, remoteAddress, temp } from './fixture.js'

vi.mock('node:http', { spy: true })
vi.mock('node:https', { spy: true })

describe('read-only Apollo stream probe', () => {
  const free = '<state>SUNSHINE_SERVER_FREE</state>'
  const busy = '<state>SUNSHINE_SERVER_BUSY</state>'
  const zero = '<currentgame>0</currentgame>'
  const xml = (fields: string) => '<?xml version="1.0"?><root status_code="200">' + fields + '</root>'

  it('trusts connected clients over anonymous FREE and still honors explicit BUSY after disconnect', async () => {
    const { keyPem, certPem } = loadOrCreateTlsIdentity(temp())
    let connected = true
    let state = free
    let name = 'phone'
    const admin = createHttpsServer({ key: keyPem, cert: certPem }, (req, res) => {
      if (req.method !== 'GET' || req.url !== '/api/clients/list' || req.headers.cookie !== 'auth=test')
        return res.writeHead(403).end()
      res.end(JSON.stringify({ status: true, named_certs: [{ connected: false }, { name, connected }] }))
    })
    const info = createServer((_req, res) => res.end(xml('<PairStatus>0</PairStatus>' + zero + state)))
    // Route both production requests to isolated, ephemeral loopback ports.
    type Send = (options: RequestOptions, callback: (res: IncomingMessage) => void) => ClientRequest
    const https = await vi.importActual<typeof import('node:https')>('node:https')
    const http = await vi.importActual<typeof import('node:http')>('node:http')
    await once(admin.listen(0, '127.0.0.1'), 'listening')
    await once(info.listen(0, '127.0.0.1'), 'listening')
    try {
      const a = admin.address(), b = info.address()
      if (!a || !b || typeof a === 'string' || typeof b === 'string') throw Error('Missing ports')
      vi.mocked<Send>(request).mockImplementation((opts, cb) => https.request({ ...opts, port: a.port }, cb))
      vi.mocked<Send>(get).mockImplementation((opts, cb) => http.get({ ...opts, port: b.port }, cb))
      const client = apolloClient(temp(), async () => ({ status: true, cookie: 'auth=test' }),
        async () => ({ username: 'test', password: 'test' }))
      expect(await client.isStreamBusy()).toBe(true)
      expect(request).toHaveBeenCalledWith(expect.objectContaining({
        hostname: '127.0.0.1', port: 47990, agent: false, rejectUnauthorized: false, signal: expect.any(AbortSignal),
      }), expect.any(Function))
      connected = false
      expect(await client.isStreamBusy()).toBe(false)
      state = ''
      expect(await client.isStreamBusy()).toBe(false)
      state = busy
      expect(await client.isStreamBusy()).toBe(true)
      name = '中'.repeat(22000)
      expect(await client.isStreamBusy()).toBeNull()
    } finally {
      vi.mocked(request).mockReset()
      vi.mocked(get).mockReset()
      await Promise.all([once(admin.close(), 'close'), once(info.close(), 'close')])
    }
  })

  it('requires explicit idle and gives either busy indicator priority', async () => {
    let body = ''
    const server = createServer((req, res) => {
      if (req.method !== 'GET' || req.url !== '/serverinfo' || req.headers.cookie) res.statusCode = 400
      res.end(body)
    })
    await once(server.listen(0, '127.0.0.1'), 'listening')
    try {
      const address = server.address()
      if (!address || typeof address === 'string') throw Error('Missing port')
      for (const [source, expected] of [
        [xml(busy + zero), true], [xml('<currentgame>7</currentgame>'), true],
        [xml(free + '<currentgame>42</currentgame>'), true], [xml(free + zero), false], [xml(free), false],
        [xml(zero), null], [xml('<state>UNKNOWN</state>'), null], [xml(free + '<currentgame>-1</currentgame>'), null],
        [xml(free + '<currentgame>0x0</currentgame>'), null], [xml(free + '<currentgame/>'), null],
        [xml(free + busy), null], [xml(free + '<currentgame>0'), null], [xml('<!--' + free + '-->'), null],
        ['<root>' + free, null], ['not xml', null], [xml('<name>' + '中'.repeat(22000) + '</name>' + free), null],
        [xml(free + '</other>'), null], [xml(free) + 'bad trailer', null], [xml(free) + '<root/>', null],
        ['<root status_code="503">' + free + '</root>', null], [xml('<data>' + free + '</data>'), null],
      ] as const) {
        body = source
        expect(await probeStreamBusy(address.port), source.slice(0, 140)).toBe(expected)
      }
    } finally { await once(server.close(), 'close') }
  })

  it('returns unknown on non-200, abort, timeout and connection refusal', async () => {
    let mode = 'error'
    const server = createServer((_req, res) => {
      if (mode === 'error') res.writeHead(503).end(xml(free))
      if (mode === 'abort') res.destroy()
      if (mode === 'timeout') res.write(xml(free))
    })
    await once(server.listen(0, '127.0.0.1'), 'listening')
    const address = server.address()
    if (!address || typeof address === 'string') throw Error('Missing port')
    try {
      for (mode of ['error', 'abort', 'timeout']) expect(await probeStreamBusy(address.port)).toBeNull()
    } finally { await once(server.close(), 'close') }
    expect(await probeStreamBusy(address.port)).toBeNull()
  })
})

describe('authenticated Apollo stream state', () => {
  const credentials = async () => ({ username: 'test', password: 'test' })
  const active = { statusCode: 200, body: JSON.stringify({ status: 'true', named_certs: [{ connected: true }] }) }

  it.each([401, 403])('renews an expired cookie once on HTTP %i and reuses the new session', async statusCode => {
    const post = vi.fn().mockResolvedValueOnce({ status: true, cookie: 'auth=old' })
      .mockResolvedValueOnce({ status: true, cookie: 'auth=new' })
    const getClients = vi.fn().mockResolvedValueOnce({ statusCode, body: '' }).mockResolvedValue(active)
    const client = apolloClient(temp(), post, credentials, undefined, undefined, getClients)
    expect(await client.verify()).toBe(true)
    expect(await client.isStreamBusy()).toBe(true)
    expect(await client.isStreamBusy()).toBe(true)
    expect(post).toHaveBeenCalledTimes(2)
    expect(getClients.mock.calls).toEqual([['auth=old'], ['auth=new'], ['auth=new']])
  })

  it('returns unknown after a repeated authentication challenge without looping', async () => {
    const post = vi.fn().mockResolvedValue({ status: true, cookie: 'auth=test' })
    const getClients = vi.fn().mockResolvedValue({ statusCode: 403, body: active.body })
    const client = apolloClient(temp(), post, credentials, undefined, undefined, getClients)
    expect(await client.isStreamBusy()).toBeNull()
    expect(getClients).toHaveBeenCalledTimes(2)
    expect(post).toHaveBeenCalledTimes(2)
  })

  it('never infers idle on missing credentials, login failure or an untrusted client list', async () => {
    const post = vi.fn().mockResolvedValue({ status: false })
    const getClients = vi.fn()
    const missing = async () => { throw Error('missing credentials') }
    for (const load of [missing, credentials]) {
      const client = apolloClient(temp(), post, load, undefined, undefined, getClients)
      expect(await client.isStreamBusy()).toBeNull()
    }
    expect(getClients).not.toHaveBeenCalled()
    post.mockResolvedValue({ status: true, cookie: 'auth=test' })
    const empty = apolloClient(temp(), post, async () => ({ username: 'test', password: '' }),
      undefined, undefined, async () => active)
    expect(await empty.isStreamBusy()).toBeNull()
    const client = apolloClient(temp(), post, credentials, undefined, undefined, getClients)
    getClients.mockRejectedValueOnce(Error('timeout')).mockResolvedValueOnce({ ...active, statusCode: 503 })
    expect(await client.isStreamBusy()).toBeNull()
    expect(await client.isStreamBusy()).toBeNull()
    for (const body of ['{bad', 'null', '[]', '{"status":true}', '{"status":true,"named_certs":{}}',
      '{"status":false,"named_certs":[]}', '{"status":1,"named_certs":[]}', '{"named_certs":[]}',
      '{"status":true,"named_certs":[null]}', '{"status":true,"named_certs":[[]]}']) {
      getClients.mockResolvedValueOnce({ statusCode: 200, body })
      expect(await client.isStreamBusy(), body).toBeNull()
    }
  })
})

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
      elevated: false,
      virtualDisplayApiAvailable: null,
      lastVirtualDisplayError: null,
      nonAsciiDevices: [],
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

describe('V7 ASCII EDID sanitizer, virtual display log health and lossless state migration', () => {
  it('sanitizes arbitrary device names into 1..13 pure ASCII descriptors', () => {
    expect(sanitizeApolloDeviceName('真我GT8 Pro')).toBe('GT8 Pro')
    expect(sanitizeApolloDeviceName('真我 GT8 Pro')).toBe('GT8 Pro')
    expect(sanitizeApolloDeviceName('Realme GT8 Pro 5G')).toBe('Realme GT8 Pr')
    expect(sanitizeApolloDeviceName('RMX5200')).toBe('RMX5200')
    expect(sanitizeApolloDeviceName('客厅手机')).toBe('GamePhone')
    expect(sanitizeApolloDeviceName('   ---   ')).toBe('GamePhone')
    expect(sanitizeApolloDeviceName('Realme   GT8---Pro')).toBe('Realme GT8-Pr')
    for (const sample of ['真我GT8 Pro', '客厅手机', 'A'.repeat(40), '---Phone---', '']) {
      const out = sanitizeApolloDeviceName(sample)
      expect(out).toMatch(/^[A-Za-z0-9 -]{1,13}$/)
      expect(out).not.toMatch(/^[ -]|[ -]$/)
    }
  })

  it('reports elevation, latest sunshine.log virtual display health and migrates sunshine_state.json preserving uuid and cert', async () => {
    const restart = vi.fn().mockResolvedValue(true)
    const { app, cfg } = fixture({
      isElevated: () => false,
      apollo: { pin: async () => false, restart },
    })
    writeFileSync(join(cfg.dataDir, 'apollo.dpapi'), 'encrypted')

    const originalState = '\uFEFF' + JSON.stringify({
      username: 'gc_core_abcd1234',
      password: 'hashed-password',
      salt: 'random-salt',
      root: {
        uniqueid: 'host-uid-1',
        named_devices: [
          {
            name: '真我GT8 Pro',
            uuid: 'uuid-phone-1',
            cert: '-----BEGIN CERTIFICATE-----\nCERT1\n-----END CERTIFICATE-----',
            perm: 16777215,
            always_use_virtual_display: true,
          },
          {
            name: '客厅手机',
            uuid: 'uuid-phone-2',
            cert: 'CERT2',
          },
          {
            name: '卧室手机',
            uuid: 'uuid-phone-3',
            cert: 'CERT3',
          },
          {
            name: 'RMX5200',
            uuid: 'uuid-phone-4',
            cert: 'CERT4',
          },
        ],
      },
    }, null, 4)
    const statePath = join(cfg.apolloDir, 'sunshine_state.json')
    writeFileSync(statePath, originalState)

    writeFileSync(join(cfg.apolloDir, 'sunshine.log'), [
      '[2026-12-26 22:31:53.059]: Info: Display mode for client [真我GT8 Pro] requested to [1920x1080x144]',
      '[2026-12-26 22:31:54.480]: Warning: Virtual Display creation failed, or cannot get created display name in time!',
      '[2026-12-26 22:31:54.481]: Info: Trying to apply display device settings. API is available: false',
    ].join('\r\n'))

    const statusBefore = (await app.inject(base + '/apollo/status')).json()
    expect(statusBefore).toMatchObject({
      elevated: false,
      virtualDisplayApiAvailable: false,
      lastVirtualDisplayError: 'Virtual Display creation failed, or cannot get created display name in time!',
      nonAsciiDevices: [
        { name: '真我GT8 Pro', sanitizedName: 'GT8 Pro' },
        { name: '客厅手机', sanitizedName: 'GamePhone' },
        { name: '卧室手机', sanitizedName: 'GamePhone-2' },
      ],
    })
    expect(JSON.stringify(statusBefore)).not.toContain('CERT1')
    expect(JSON.stringify(statusBefore)).not.toContain('hashed-password')

    // Paired LAN devices cannot invoke local migration endpoint
    const headers = await pair(app)
    expect((await app.inject({ method: 'POST', url: base + '/apollo/sanitize-devices', remoteAddress, headers })).statusCode).toBe(403)
    expect((await app.inject({ method: 'POST', url: base + '/apollo/sanitize-devices', payload: { extra: 1 } })).statusCode).toBe(400)

    const migrateRes = await app.inject({ method: 'POST', url: base + '/apollo/sanitize-devices' })
    expect(migrateRes.statusCode).toBe(200)
    const body = migrateRes.json()
    expect(body).toMatchObject({
      changed: true,
      reloaded: true,
      migrated: [
        { from: '真我GT8 Pro', to: 'GT8 Pro' },
        { from: '客厅手机', to: 'GamePhone' },
        { from: '卧室手机', to: 'GamePhone-2' },
      ],
    })
    expect(body.backup).toMatch(/^sunshine_state\.json\..+\.bak$/)
    expect(readFileSync(join(cfg.apolloDir, body.backup), 'utf8')).toBe(originalState)

    const updatedRaw = readFileSync(statePath, 'utf8')
    expect(updatedRaw.startsWith('\uFEFF')).toBe(true)
    const updatedDoc = JSON.parse(updatedRaw.slice(1))
    expect(updatedDoc.username).toBe('gc_core_abcd1234')
    expect(updatedDoc.password).toBe('hashed-password')
    expect(updatedDoc.salt).toBe('random-salt')
    expect(updatedDoc.root.named_devices).toEqual([
      {
        name: 'GT8 Pro',
        uuid: 'uuid-phone-1',
        cert: '-----BEGIN CERTIFICATE-----\nCERT1\n-----END CERTIFICATE-----',
        perm: 16777215,
        always_use_virtual_display: true,
      },
      { name: 'GamePhone', uuid: 'uuid-phone-2', cert: 'CERT2' },
      { name: 'GamePhone-2', uuid: 'uuid-phone-3', cert: 'CERT3' },
      { name: 'RMX5200', uuid: 'uuid-phone-4', cert: 'CERT4' },
    ])

    // Second run is a clean no-op
    expect((await app.inject({ method: 'POST', url: base + '/apollo/sanitize-devices' })).json()).toEqual({
      changed: false, backup: null, migrated: [], reloaded: false,
    })
    expect(restart).toHaveBeenCalledTimes(1)

    // Subsequent healthy stream session in sunshine.log clears error state
    writeFileSync(join(cfg.apolloDir, 'sunshine.log'), [
      '[2026-12-26 22:31:53.059]: Info: Display mode for client [bad] requested to [1920x1080x144]',
      '[2026-12-26 22:31:54.480]: Warning: Virtual Display creation failed, or cannot get created display name in time!',
      '[2026-12-26 22:40:00.000]: Info: Display mode for client [GT8 Pro] requested to [1920x1080x144]',
      '[2026-12-26 22:40:00.250]: Info: Trying to apply display device settings. API is available: true',
    ].join('\r\n'))
    expect((await app.inject(base + '/apollo/status')).json()).toMatchObject({
      virtualDisplayApiAvailable: true,
      lastVirtualDisplayError: null,
      nonAsciiDevices: [],
    })

    // Malformed state fails closed without altering original bytes
    const malformedDir = temp()
    writeFileSync(join(malformedDir, 'sunshine_state.json'), '{broken')
    expect(() => sanitizeApolloStateDevices(malformedDir)).toThrow('invalid_apollo_state')
    expect(readFileSync(join(malformedDir, 'sunshine_state.json'), 'utf8')).toBe('{broken')
  })
})
