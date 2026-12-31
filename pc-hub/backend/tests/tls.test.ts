import { createHash, X509Certificate } from 'node:crypto'
import { readFileSync, statSync, writeFileSync } from 'node:fs'
import { request, Server } from 'node:https'
import { createServer } from 'node:net'
import { join } from 'node:path'
import type { TLSSocket } from 'node:tls'
import { expect, it, vi } from 'vitest'
import { config } from '../src/config/index.js'
import { loadOrCreateTlsIdentity } from '../src/network/tls.js'
import { base, device, fixture, temp } from './fixture.js'

it('configures TLS independently, disabling it by default only in tests', () => {
  expect(config({}).tlsPort).toBe(19528)
  expect(config({ GC_PORT: '20000' }).tlsPort).toBe(20001)
  expect(config({ NODE_ENV: 'test' }).tlsPort).toBe(0)
  expect(config({ NODE_ENV: 'test', GC_TLS_PORT: '20002' }).tlsPort).toBe(20002)
  expect(config({ GC_TLS_PORT: '0' }).tlsPort).toBe(0)
  for (const value of ['-1', '0.5', '19527', '65536', 'invalid'])
    expect(() => config({ GC_TLS_PORT: value })).toThrow('Invalid GC_TLS_PORT')
})

it('generates a self-signed P-256 leaf, persists the PEM pair at 0600, and keeps the DER pin stable', () => {
  const dir = temp()
  const identity = loadOrCreateTlsIdentity(dir)
  const cert = new X509Certificate(identity.certPem)
  expect(cert.publicKey.asymmetricKeyType).toBe('ec')
  expect(cert.publicKey.asymmetricKeyDetails?.namedCurve).toBe('prime256v1')
  expect(cert.verify(cert.publicKey)).toBe(true)
  expect(cert.ca).toBe(false)
  expect(cert.keyUsage).toContain('1.3.6.1.5.5.7.3.1')
  expect(cert.checkIP('127.0.0.1')).toBe('127.0.0.1')
  expect(Date.parse(cert.validFrom)).toBeLessThan(Date.now())
  expect(Date.parse(cert.validTo)).toBeGreaterThan(Date.now())
  expect(identity.sha256).toMatch(/^[a-f0-9]{64}$/)
  expect(identity.sha256).toBe(createHash('sha256').update(cert.raw).digest('hex'))
  for (const [file, contents] of [['key.pem', identity.keyPem], ['cert.pem', identity.certPem]] as const) {
    const path = join(dir, 'tls', file)
    expect(readFileSync(path, 'utf8')).toBe(contents)
    if (process.platform !== 'win32') expect(statSync(path).mode & 0o777).toBe(0o600)
  }
  expect(loadOrCreateTlsIdentity(dir)).toEqual(identity)
  expect(loadOrCreateTlsIdentity(temp()).sha256).not.toBe(identity.sha256)
})

it('fails on a mismatched persisted key without rotating the published certificate', () => {
  const dir = temp()
  const identity = loadOrCreateTlsIdentity(dir)
  const { keyPem } = loadOrCreateTlsIdentity(temp())
  writeFileSync(join(dir, 'tls/key.pem'), keyPem)
  expect(() => loadOrCreateTlsIdentity(dir)).toThrow('Invalid persisted TLS identity')
  expect(readFileSync(join(dir, 'tls/cert.pem'), 'utf8')).toBe(identity.certPem)
})

it.each(['EADDRNOTAVAIL', 'EAFNOSUPPORT', 'EINVAL'])('retries HTTPS on IPv4 only after %s and suppresses IPv6 publication', async code => {
  const cfg = { ...config({ NODE_ENV: 'test' }), dataDir: temp(), apolloDir: temp(), tlsPort: 19528 }
  writeFileSync(join(cfg.apolloDir, 'sunshine.conf'), 'address_family = both\n')
  const { app } = fixture({ cfg, networkInterfaces: () => ({
    Ethernet: [{ address: '240e::1', family: 'IPv6', internal: false }],
  }) })
  const listen = vi.spyOn(Server.prototype, 'listen')
    .mockImplementationOnce(function (this: Server) {
      const error = Object.assign(Error(code), { code })
      if (code === 'EINVAL') throw error
      queueMicrotask(() => this.emit('error', error))
      return this
    })
    .mockImplementationOnce(function (this: Server) {
      queueMicrotask(() => this.emit('listening'))
      return this
    })
  try {
    await app.listenTls()
    expect(listen.mock.calls).toEqual([[{ port: cfg.tlsPort, host: '::', ipv6Only: false }], [cfg.tlsPort, cfg.host]])
    expect((await app.inject(base + '/network/remote')).json()).toMatchObject({ ipv6Addresses: ['240e::1'], ipv6Endpoints: [] })
    expect((await app.inject(base + '/network/endpoints')).json().ipv6Endpoints).toEqual([])
  } finally { listen.mockRestore() }
})

it.each([['0.0.0.0', 'EADDRINUSE'], ['127.0.0.1', 'EADDRNOTAVAIL'], ['::', 'EAFNOSUPPORT']])(
  'does not widen explicit host %s or mask a bind failure %s', async (host, code) => {
    const cfg = { ...config({ NODE_ENV: 'test' }), dataDir: temp(), apolloDir: temp(), host, tlsPort: 19528 }
    const { app } = fixture({ cfg })
    const listen = vi.spyOn(Server.prototype, 'listen').mockImplementation(function (this: Server) {
      queueMicrotask(() => this.emit('error', Object.assign(Error(code), { code })))
      return this
    })
    try {
      await expect(app.listenTls()).rejects.toMatchObject({ code })
      expect(listen).toHaveBeenCalledTimes(1)
      if (host !== '0.0.0.0') expect(listen).toHaveBeenCalledWith(cfg.tlsPort, host)
    } finally { listen.mockRestore() }
  })

it('shares a live pair session and device across HTTP and HTTPS, presenting the QR fingerprint', async () => {
  const probe = createServer()
  await new Promise<void>((resolve, reject) => probe.once('error', reject).listen(0, '127.0.0.1', resolve))
  const address = probe.address()
  if (!address || typeof address === 'string') throw Error('Expected a localhost port')
  const tlsPort = address.port
  await new Promise<void>((resolve, reject) => probe.close(error => error ? reject(error) : resolve()))
  const cfg = { ...config({ NODE_ENV: 'test' }), dataDir: temp(), apolloDir: temp(), host: '127.0.0.1', tlsPort }
  const { app } = fixture({ cfg })
  const ca = readFileSync(join(cfg.dataDir, 'tls/cert.pem'), 'utf8')
  const http = await app.listen({ port: 0, host: cfg.host })
  await app.listenTls()

  const httpsJson = <T>(path: string, payload?: object, host = '127.0.0.1', authorization?: string) => new Promise<{
    status: number; fingerprint: string; data: T
  }>((resolve, reject) => {
    const body = payload && JSON.stringify(payload)
    const req = request({ hostname: cfg.host, servername: 'localhost', port: tlsPort, path: base + path, ca, agent: false,
      method: payload ? 'POST' : 'GET', headers: {
        Host: host, ...(authorization && { authorization }),
        ...(body && { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) }),
      } }, response => {
      const peer = (response.socket as TLSSocket).getPeerCertificate()
      const fingerprint = createHash('sha256').update(peer.raw).digest('hex')
      let text = ''
      response.setEncoding('utf8').on('data', chunk => { text += chunk }).on('end', () => {
        resolve({ status: response.statusCode!, data: JSON.parse(text) as T, fingerprint })
      }).on('error', reject)
    })
    req.on('error', reject).end(body)
  })
  const session = await (await fetch(http + base + '/pair/session', { method: 'POST' })).json()
  expect(session).toMatchObject({ tlsPort, tlsCertSha256: session.qr.tlsCertSha256 })
  const claim = await httpsJson<{ hostInfo: object; deviceToken: string }>('/pair/claim', { ...device, pairToken: session.qr.pairToken })
  expect(claim.status).toBe(200)
  expect(session.qr.tlsCertSha256).toBe(claim.fingerprint)
  const pin = { tlsCertSha256: claim.fingerprint, tlsPort }
  expect(claim.data.hostInfo).toMatchObject(pin)
  expect(claim.data).toMatchObject(pin)
  expect((await httpsJson('/network/endpoints')).status).toBe(401)
  expect((await httpsJson('/network/endpoints', undefined, cfg.host, 'Bearer ' + claim.data.deviceToken)).data).toMatchObject(pin)
  const remote = await (await fetch(http + base + '/network/remote')).json()
  expect(remote).toMatchObject({ ...pin, config: { remoteScheme: 'https', remoteCompanionPort: tlsPort } })
  expect((await httpsJson('/devices', undefined, 'public.example.net')).status).toBe(403)
  expect((await httpsJson('/devices')).status).toBe(403)
  expect((await httpsJson('/network/p2p')).status).toBe(403)
  expect((await httpsJson('/apollo/network-mode')).status).toBe(403)
  expect((await httpsJson('/apollo/network-mode', { ipv6Enabled: true })).status).toBe(403)
  expect((await (await fetch(http + base + '/devices')).json())[0]).toMatchObject(device)
  await expect(fetch(`https://127.0.0.1:${tlsPort}${base}/health`)).rejects.toThrow()
  await app.close()
  await expect(httpsJson('/health')).rejects.toThrow(/ECONNREFUSED/)
  await expect(fetch(http + base + '/health')).rejects.toThrow()
})
