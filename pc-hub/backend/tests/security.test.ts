import { readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'
import { createHash } from 'node:crypto'
import { describe, expect, it, vi } from 'vitest'
import { ajv, schema } from '../src/core.js'
import { base, device, fixture, pair, remoteAddress, session, type App } from './fixture.js'

const claimToken = (app: App, pairToken: string) => app.inject({ method: 'POST', url: base + '/pair/claim',
  remoteAddress, payload: { pairToken, ...device } })

describe('扫码授权', () => {
  it('uses the shared QR contract, rejects expired, wrong and simultaneous replay tokens', async () => {
    let clock = 1_700_000_000_000
    const { app, cfg } = fixture({ now: () => clock })
    const { qr, uri } = await session(app)
    expect(ajv.validate(schema('pair-qr'), qr)).toBe(true)
    expect(qr).toMatchObject({ v: 1, expiresAt: clock + 120000, companionPort: 19527, apolloHttpPort: 47989 })
    expect(Buffer.from(qr.pairToken, 'hex')).toHaveLength(32)
    expect(uri).toBe('gc://pair?d=' + Buffer.from(JSON.stringify(qr)).toString('base64url'))
    const claim = (pairToken: string) => claimToken(app, pairToken)
    clock += 1
    const next = await session(app)
    clock += 119999
    expect((await claim(qr.pairToken)).statusCode).toBe(401)
    expect((await claim('0000')).statusCode).toBe(401)
    const results = await Promise.all([claim(next.qr.pairToken), claim(next.qr.pairToken)])
    expect(results.map(r => r.statusCode).sort()).toEqual([200,401])
    expect(results.find(r => r.statusCode === 401)!.json()).toEqual({ error: 'invalid_pair_token' })
    const success = results.find(r => r.statusCode === 200)!.json()
    expect(success.hostInfo.hostId).toBe(qr.hostId)
    expect(success.apolloHost.apolloHttpPort).toBe(47989)
    const file = readFileSync(join(cfg.dataDir, 'devices.json'), 'utf8')
    expect(file).toContain(createHash('sha256').update(success.deviceToken).digest('hex'))
    for (const entry of readdirSync(cfg.dataDir)) {
      const raw = readFileSync(join(cfg.dataDir, entry), 'utf8')
      expect(raw).not.toContain(success.deviceToken)
      expect(raw).not.toContain(next.qr.pairToken)
    }
    expect((await app.inject(base + '/devices')).body).not.toMatch(/token|hash/i)
  })

  it('keeps five QR codes claimable with their own addresses and consumes each token only once', async () => {
    let address = '192.168.2.10'
    const { app } = fixture({ ips: () => [address] })
    const first = await session(app)
    address = '192.168.2.11'
    const others = await Promise.all(Array.from({ length: 4 }, () => session(app)))
    const result = await claimToken(app, first.qr.pairToken)
    expect(result.statusCode).toBe(200)
    expect(result.json().hostInfo).toMatchObject({ ips: first.qr.ips, endpoints: first.qr.endpoints })
    const replay = await claimToken(app, first.qr.pairToken)
    expect(replay.statusCode).toBe(401)
    expect(replay.json()).toEqual({ error: 'invalid_pair_token' })
    for (const { qr } of others) {
      const remaining = await claimToken(app, qr.pairToken)
      expect(remaining.statusCode).toBe(200)
      expect(remaining.json().hostInfo.ips).toEqual([address])
    }
  })

  it('evicts only the oldest QR when a sixth session is created at the same time', async () => {
    const { app } = fixture({ now: () => 1_700_000_000_000 })
    const first = await session(app)
    const latest = await Promise.all(Array.from({ length: 5 }, () => session(app)))
    const evicted = await claimToken(app, first.qr.pairToken)
    expect(evicted.statusCode).toBe(401)
    expect(evicted.json()).toEqual({ error: 'invalid_pair_token' })
    for (const { qr } of latest) expect((await claimToken(app, qr.pairToken)).statusCode).toBe(200)
  })

  it('invalidates all pending QR codes on P2P key rotation and accepts fresh sessions', async () => {
    const { app } = fixture({ p2pEnabled: true })
    const pending = await Promise.all(Array.from({ length: 5 }, () => session(app)))
    expect((await app.inject({ method: 'POST', url: base + '/network/p2p/rotate' })).statusCode).toBe(200)
    for (const { qr } of pending) {
      const result = await claimToken(app, qr.pairToken)
      expect(result.statusCode).toBe(401)
      expect(result.json()).toEqual({ error: 'invalid_pair_token' })
    }
    expect((await claimToken(app, (await session(app)).qr.pairToken)).statusCode).toBe(200)
  })

  it('rotates a re-paired device and revokes immediately across restarts', async () => {
    const { app, cfg } = fixture()
    const old = await pair(app)
    const current = await pair(app)
    const other = fixture({ cfg }).app
    const read = (headers: typeof old) => other.inject({ url: base + '/games', remoteAddress, headers })
    expect((await read(old)).statusCode).toBe(401)
    expect((await read(current)).statusCode).toBe(200)
    expect((await app.inject(base + '/devices')).json()).toHaveLength(1)
    expect((await app.inject({ method: 'DELETE', url: base + '/devices/realme8' })).statusCode).toBe(204)
    expect((await read(current)).statusCode).toBe(401)
    expect((await app.inject(base + '/devices')).json()).toEqual([])
    expect((await app.inject(base + '/health')).json()).toEqual((await other.inject(base + '/health')).json())
  })
})

describe('access boundaries', () => {
  it('denies all UI routes to paired LAN devices even with forged forwarding headers', async () => {
    const { app } = fixture()
    const headers = { ...await pair(app), 'x-forwarded-for': '127.0.0.1', 'x-real-ip': '::1', host: 'localhost' }
    for (const [method, path] of [
      ['GET','/devices'], ['DELETE','/devices/realme8'], ['POST','/pair/session'],
      ['POST','/games/import'], ['POST','/games/sync-apollo'], ['PATCH','/games/g'],
      ['DELETE','/games/g'], ['POST','/doctor/fix/allow_firewall'],
    ] as const) {
      const res = await app.inject({ method, url: base + path, remoteAddress, headers })
      expect(res.statusCode, path).toBe(403)
    }
    for (const addr of ['127.0.0.1','::1','::ffff:127.0.0.1']) {
      expect((await app.inject({ url: base + '/devices', remoteAddress: addr })).statusCode).toBe(200)
    }
    for (const h of [{ host: 'example.test' }, { origin: 'https://attacker.invalid' }]) {
      expect((await app.inject({ method: 'POST', url: base + '/pair/session', headers: h })).statusCode).toBe(403)
    }
    expect((await app.inject({ url: base + '/devices', remoteAddress: '127.0.0.2' })).statusCode).toBe(403)
  })

  it('protects all shared resources and leaves health public', async () => {
    const { app } = fixture()
    expect((await app.inject({ url: base + '/health', remoteAddress })).statusCode).toBe(200)
    const paired = await pair(app)
    for (const path of ['/games','/layouts','/layouts/g','/presets/devices','/doctor','/games/g/icon']) {
      const url = base + path
      for (const bad of ['', 'Bearer bad', 'Bearer ' + '0'.repeat(64)]) {
        expect((await app.inject({ url, headers: { authorization: bad }, remoteAddress })).statusCode).toBe(401)
      }
      const expected = path.endsWith('icon') ? 404 : 200
      expect((await app.inject({ url, remoteAddress, headers: paired })).statusCode).toBe(expected)
      expect((await app.inject(url)).statusCode).toBe(expected)
    }
  })

  it('requires bearer even locally, validates four digits and sanitizes Apollo failures', async () => {
    const pin = vi.fn().mockResolvedValueOnce(true).mockResolvedValueOnce(false)
      .mockRejectedValueOnce(new Error('admin:secret'))
    const { app } = fixture({ apollo: { pin } })
    const url = base + '/pair/apollo-pin'
    const payload = { pin: '0123', deviceName: device.deviceName }
    expect((await app.inject({ method: 'POST', url, payload })).statusCode).toBe(401)
    const headers = await pair(app)
    const send = (value: string | number) => app.inject({ method: 'POST', url, remoteAddress, headers,
      payload: { ...payload, pin: value } })
    expect((await send(1234)).statusCode).toBe(400)
    expect((await send('abc3')).statusCode).toBe(400)
    expect((await send('0123')).json()).toEqual({ apolloPaired: true })
    expect(pin).toHaveBeenCalledWith('0123', device.deviceName)
    for (let i = 0; i < 2; i++) {
      const res = await send('0123')
      expect(res.statusCode).toBe(502)
      expect(res.json()).toEqual({ error: 'apollo_pairing_failed' })
    }
    expect(pin).toHaveBeenCalledTimes(3)
  })
})
