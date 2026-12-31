import { describe, expect, it } from 'vitest'
import { writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { ajv, schema } from '../src/core.js'
import { SlidingWindow } from '../src/middleware/auth.js'
import { config } from '../src/config/index.js'
import { detectEndpoints, detectGlobalIpv6Addresses, RemoteNetwork, validHttpsFeed, validRemoteHost } from '../src/network/remote.js'
import { base, device, fixture, pair, remoteAddress, session, temp } from './fixture.js'

const row = (address: string, internal = false, family = 'IPv4') => ({ address, internal, family })
const interfaces = {
  'ZeroTier One': [row('10.50.0.3')],
  'WireGuard Tunnel': [row('10.10.0.2')],
  EasyTier: [row('10.12.0.2')],
  Tailscale: [row('100.127.0.1'), row('fd7a:115c:a1e0::5', false, 'IPv6')],
  Ethernet: [row('192.168.2.9'), row('172.16.0.1'), row('100.64.0.2'), row('100.128.0.2'),
    row('169.254.0.1'), row('8.8.8.8'), row('10.0.0.9', true), row('192.168.2.9')],
  'vEthernet (WSL)': [row('172.17.0.1')],
  Docker: [row('192.168.10.2')],
  Loopback: [row('127.0.0.1')],
}
const remoteUrl = base + '/network/remote'
const endpointsUrl = base + '/network/endpoints'

describe('remote endpoints', () => {
  const v6 = (address: string) => row(address, false, 'IPv6')
  const dual = () => ({ Ethernet: [row('192.168.2.9'), v6('240E::A')] })
  const tlsConfig = () => ({ ...config({ NODE_ENV: 'test' }), dataDir: temp(), apolloDir: temp(), tlsPort: 19528 })

  it('limits global IPv6 to four unique lowercase addresses on physical interfaces', () => {
    expect(detectGlobalIpv6Addresses({
      inactive: undefined, Tailscale: [v6('2600::1')], ChatGPTSplit: [v6('2600::2')], Docker: [v6('2600::3')],
      Ethernet: [v6('::1'), v6('fe80::1'), v6('fd01::2'), v6('ff02::1'), v6('4000::1'), v6('2BAD::x'),
        row('2001::1', true, 'IPv6'), row('2001::2'), v6('240E::A'), v6('240e::a')],
      WiFi: [v6('240E::A'), v6('3fff::B'), v6('2001::3'), v6('2001::4'), v6('2001::5')],
    })).toEqual(['240e::a', '3fff::b', '2001::3', '2001::4'])
  })

  it('gates direct addresses on publishing, Apollo dual stack, wildcard bind, TLS port and pin', () => {
    const cfg = tlsConfig()
    const network = new RemoteNetwork(cfg, dual, 'pin')
    const direct = [{ address: '240e::a', companionPort: 19528, apolloPort: 47989, scheme: 'https', kind: 'ipv6' }]
    writeFileSync(join(cfg.dataDir, 'remote-network.json'), '{"enabled":false}')
    expect(network.read().ipv6DirectEnabled).toBe(true)
    expect(network.ipv6Endpoints()).toEqual([])
    expect(network.ipv6Endpoints(undefined, true)).toEqual(direct)
    expect(new RemoteNetwork({ ...cfg, host: '::' }, dual, 'pin').ipv6Endpoints(undefined, true)).toEqual(direct)
    for (const other of [new RemoteNetwork(cfg, dual), new RemoteNetwork({ ...cfg, tlsPort: 0 }, dual, 'pin'),
      new RemoteNetwork({ ...cfg, host: '127.0.0.1' }, dual, 'pin')]) {
      expect(other.ipv6Endpoints(undefined, true)).toEqual([])
    }
    network.save({ ipv6DirectEnabled: false })
    expect(network.ipv6Endpoints(undefined, true)).toEqual([])
    expect(() => network.save({ ipv6DirectEnabled: 1 })).toThrow('invalid_remote_config')
  })

  it('publishes IPv6 separately on paired sync without extending the v20.8 QR, claim or legacy endpoints', async () => {
    const cfg = tlsConfig()
    const { app } = fixture({ cfg, networkInterfaces: dual })
    const initial = (await app.inject(remoteUrl)).json()
    expect(initial).toMatchObject({ ipv6Addresses: ['240e::a'], ipv6Endpoints: [], apolloIpv6Enabled: false,
      apolloUpnpEnabled: false })
    writeFileSync(join(cfg.apolloDir, 'sunshine.conf'), 'address_family = both\nupnp = enabled\n')
    const { qr } = await session(app)
    expect(ajv.compile(schema('pair-qr'))(qr)).toBe(true)
    expect(qr).not.toHaveProperty('ipv6Endpoints')
    expect(qr.endpoints).toEqual(initial.endpoints)
    expect(qr.endpoints.map((e: { kind: string }) => e.kind)).toEqual(['lan'])
    const claim = (await app.inject({ method: 'POST', url: base + '/pair/claim', remoteAddress,
      payload: { ...device, pairToken: qr.pairToken } })).json()
    expect(claim.hostInfo.endpoints).toEqual(qr.endpoints)
    expect(claim.hostInfo).not.toHaveProperty('ipv6Endpoints')
    const headers = { authorization: 'Bearer ' + claim.deviceToken }
    const sync = async () => (await app.inject({ url: endpointsUrl, remoteAddress, headers })).json()
    const status = (await app.inject(remoteUrl)).json()
    expect(status).toMatchObject({ apolloIpv6Enabled: true, apolloUpnpEnabled: true,
      ipv6Endpoints: [{ address: '240e::a', scheme: 'https', kind: 'ipv6', companionPort: cfg.tlsPort, apolloPort: 47989 }] })
    expect(await sync()).toMatchObject({ endpoints: qr.endpoints, hostId: qr.hostId, tlsCertSha256: qr.tlsCertSha256,
      ipv6Endpoints: status.ipv6Endpoints })
    expect((await app.inject({ url: endpointsUrl, remoteAddress })).statusCode).toBe(401)
    const saved = await app.inject({ method: 'PUT', url: remoteUrl, payload: { ...initial.config, ipv6DirectEnabled: false } })
    expect(saved.json()).toMatchObject({ ipv6Endpoints: [], ipv6Addresses: ['240e::a'] })
    expect(await sync()).toMatchObject({ ipv6Endpoints: [], endpoints: qr.endpoints })
  })

  it('classifies RFC1918, CGNAT, and the named adapters in LAN-first order', () => {
    expect(detectEndpoints(interfaces, 12345).map(e => [e.kind, e.address, e.companionPort])).toEqual([
      ['lan', '192.168.2.9', 12345], ['lan', '172.16.0.1', 12345],
      ['vpn', '10.50.0.3', 12345], ['vpn', '10.10.0.2', 12345], ['vpn', '10.12.0.2', 12345],
      ['vpn', '100.127.0.1', 12345], ['vpn', '100.64.0.2', 12345],
    ])
  })

  it('restricts remote hosts to usable public IPv4s and RFC-1123 names', () => {
    for (const host of ['', '8.8.8.8', '1.1.1.1', 'pc-01.home.example', 'pc1.tail123.ts.net', 'EXAMPLE.com.'])
      expect(validRemoteHost(host), host).toBe(true)
    for (const host of ['localhost', 'a.localhost.', 'LOCALHOST.', '127.11.0.1', '0.0.0.0', '169.254.3.4',
      '224.0.0.1', '240.1.1.1', '255.255.255.255', '192.168.0.1', '100.64.1.1', '10.0.0.1',
      '172.31.1.1', '203.0.113.1', '127.1', '0177.0.0.1', '2130706433', '0x7f000001', '1.2.3.999',
      '::1', 'https://home.example', 'home.example/path', 'home.example:80', 'home.example\n',
      'home.example\u007f', ' HOME.example', 'a..example', 'bad_.example', '-pc.example', 'a'.repeat(64) + '.example'])
      expect(validRemoteHost(host), JSON.stringify(host)).toBe(false)
  })

  it('accepts only empty or absolute HTTPS feeds without credentials', () => {
    for (const url of ['', 'https://downloads.example/releases/manifest.json', 'HTTPS://example.net:8443/?id=v2'])
      expect(validHttpsFeed(url), url).toBe(true)
    for (const url of ['https:example.net', 'https:///example.net', 'https://', 'http://example.net', '//example.net',
      'https://example.net/a b', 'https://user:pass@example.net', 'https://example.net\\file', 'https://test\n.net'])
      expect(validHttpsFeed(url), JSON.stringify(url)).toBe(false)
  })

  it('persists the remote configuration, enforces local writes, and syncs bound devices', async () => {
    const { app, cfg } = fixture({ networkInterfaces: () => interfaces })
    const headers = await pair(app)
    const initial = (await app.inject(remoteUrl)).json()
    expect(initial.config).toEqual({
      enabled: true, ipv6DirectEnabled: true, remoteHost: '', remoteCompanionPort: 19528,
      remoteApolloPort: 47989, remoteScheme: 'https', updateFeedUrl: '',
    })
    expect(initial.requiredPorts).toEqual([
      { protocol: 'TCP', ports: [19527], purpose: 'companion' },
      { protocol: 'TCP', ports: [47984, 47989, 47990, 48010], purpose: 'apollo' },
      { protocol: 'UDP', ports: ['47998-48000', 48010], purpose: 'apollo' },
    ])
    expect((await app.inject({ url: remoteUrl, remoteAddress, headers })).statusCode).toBe(403)
    expect((await app.inject({ url: endpointsUrl, remoteAddress })).statusCode).toBe(401)
    const payload = { ...initial.config, remoteHost: 'pc.example.net', remoteScheme: 'https', remoteCompanionPort: 443,
      remoteApolloPort: 48989, updateFeedUrl: 'https://download.example.net/manifest.json' }
    const request = { method: 'PUT' as const, url: remoteUrl, payload }
    expect((await app.inject({ ...request, remoteAddress, headers })).statusCode).toBe(403)
    for (const patch of [{ remoteHost: 'localhost' }, { updateFeedUrl: 'http://example.net' },
      { remoteCompanionPort: 0 }, { remoteApolloPort: 65536 }, { remoteScheme: 'ftp' }, { enabled: 'true' }, { extra: 1 }]) {
      expect((await app.inject({ ...request, payload: { ...payload, ...patch } })).statusCode).toBe(400)
    }
    const saved = await app.inject(request)
    const endpoint = { address: 'pc.example.net', kind: 'remote', companionPort: 443, apolloPort: 48989, scheme: 'https' }
    expect(saved.statusCode).toBe(200)
    expect(saved.json().endpoints).toEqual([...initial.endpoints, endpoint])
    const restarted = fixture({ cfg, networkInterfaces: () => interfaces }).app
    expect((await restarted.inject(remoteUrl)).json().config).toEqual(payload)
    const sync = await restarted.inject({ url: endpointsUrl, headers, remoteAddress })
    expect(sync.json()).toMatchObject({ hostName: cfg.hostName, endpoints: [...initial.endpoints, endpoint] })
    const { qr } = await session(restarted)
    const claim = await restarted.inject({ method: 'POST', url: base + '/pair/claim', remoteAddress,
      payload: { ...device, pairToken: qr.pairToken } })
    expect(qr.ips).toContain('100.127.0.1')
    expect(qr.ips).not.toContain(endpoint.address)
    expect(qr.endpoints).toEqual([...initial.endpoints, endpoint])
    for (const key of ['hostInfo', 'apolloHost']) {
      expect(claim.json()[key]).toMatchObject({ ips: qr.ips, endpoints: qr.endpoints })
    }
    expect((await restarted.inject({ ...request, payload: { ...payload, enabled: false } })).json().endpoints)
      .toEqual(initial.endpoints)
  })

  it('rejects new public HTTP settings, including disabled ones, and stops advertising legacy HTTP settings', async () => {
    const { app, cfg } = fixture()
    const payload = { remoteHost: 'public.example.net', remoteScheme: 'http' }
    for (const enabled of [true, false]) {
      const result = await app.inject({ method: 'PUT', url: remoteUrl, payload: { ...payload, enabled } })
      expect(result.statusCode).toBe(400)
      expect(result.json()).toEqual({ error: 'remote_https_required' })
    }
    writeFileSync(join(cfg.dataDir, 'remote-network.json'), JSON.stringify(payload))
    const status = (await app.inject(remoteUrl)).json()
    expect(status.config).toMatchObject(payload)
    expect(status.endpoints.map((endpoint: { kind: string }) => endpoint.kind)).toEqual(['lan'])
    expect((await session(app)).qr.endpoints).toEqual(status.endpoints)
    expect((await app.inject({ method: 'PUT', url: remoteUrl, payload: { remoteHost: '', remoteScheme: 'http' } })).statusCode).toBe(200)
  })

  it('retains v1 compatibility, caps endpoints, and keeps the QR encodable with many interfaces', async () => {
    const { app } = fixture({ networkInterfaces: () => ({
      Ethernet: Array.from({ length: 40 }, (_, i) => row('192.168.3.' + (i + 1))),
    }) })
    const saved = await app.inject({ method: 'PUT', url: remoteUrl, payload: { remoteHost: 'test.example.net.' } })
    expect(saved.json().endpoints).toHaveLength(32)
    const { qr, uri } = await session(app)
    expect(qr.endpoints.at(-1)).toMatchObject({ address: 'test.example.net.' })
    expect(uri.length).toBeLessThanOrEqual(2953)
    const validate = ajv.compile(schema('pair-qr'))
    const { endpoints, ...legacy } = qr
    expect(validate({ ...legacy, ips: ['8.8.8.8', '100.64.0.2'] })).toBe(true)
    expect(validate({ ...legacy, ips: ['1.2.3.999'] })).toBe(false)
    expect(validate({ ...qr, endpoints: [endpoints[0], endpoints[0]] })).toBe(false)
    expect(validate({ ...qr, endpoints: Array.from({ length: 33 }, (_, i) => ({ ...endpoints[0], apolloPort: i + 1 })) })).toBe(false)
    const claim = await app.inject({ method: 'POST', url: base + '/pair/claim', remoteAddress,
      payload: { ...device, pairToken: qr.pairToken } })
    expect(claim.json().hostInfo.endpoints).toHaveLength(32)
  })

  it('offers the exact v1 field set and LAN addresses to strict legacy scanners using the same token', async () => {
    const { app } = fixture({ networkInterfaces: () => interfaces })
    const { qr, legacyUri } = await session(app)
    const legacy = JSON.parse(Buffer.from(legacyUri.slice('gc://pair?d='.length), 'base64url').toString('utf8'))
    const { endpoints: _endpoints, ...v1 } = qr
    expect(legacy).toEqual({ ...v1, ips: ['192.168.2.9', '172.16.0.1'] })
    const claim = (pairToken: string) => app.inject({ method: 'POST', url: base + '/pair/claim', remoteAddress,
      payload: { ...device, pairToken } })
    expect((await claim(legacy.pairToken)).statusCode).toBe(200)
    expect((await claim(qr.pairToken)).statusCode).toBe(401)
  })
})

describe('rate limits', () => {
  it('uses a rolling window and bounds new IPs without evicting actively blocked IPs', () => {
    let clock = 0
    const limit = new SlidingWindow(() => clock, 2, 2, 60_000)
    limit.record('a')
    clock = 5000
    limit.record('a')
    limit.record('b')
    expect(limit.retryAfter('a')).toBe(55)
    expect(limit.retryAfter('c')).toBe(60)
    clock = 60_000
    expect(limit.retryAfter('a')).toBe(0)
    expect(limit.retryAfter('c')).toBe(5)
    limit.record('a')
    clock = 65_000
    expect(limit.retryAfter('c')).toBe(0)
  })

  it('limits pair claims even with malformed bodies, normalizes mapped IPv4, and exempts loopback', async () => {
    let clock = 10
    const { app } = fixture({ now: () => clock })
    const claim = (ip: string, n?: number) => app.inject({ method: 'POST', url: base + '/pair/claim',
      remoteAddress: ip, payload: {}, headers: { 'x-forwarded-for': '8.8.8.' + n } })
    for (let n = 0; n < 20; n++) expect((await claim('192.168.2.5', n)).statusCode).toBe(400)
    const blocked = await claim('::ffff:192.168.2.5')
    expect(blocked.statusCode).toBe(429)
    expect(blocked.json()).toEqual({ error: 'too_many_requests' })
    expect(blocked.headers['retry-after']).toBe('60')
    const { qr } = await session(app)
    const valid = { method: 'POST' as const, url: base + '/pair/claim', payload: { ...device, pairToken: qr.pairToken } }
    expect((await app.inject({ ...valid, remoteAddress: '192.168.2.5' })).statusCode).toBe(429)
    expect((await claim('192.168.2.6')).statusCode).toBe(400)
    for (let n = 0; n < 21; n++)
      expect((await app.inject({ ...valid, payload: {}, remoteAddress: '::1' })).statusCode).toBe(400)
    clock += 60_000
    expect((await app.inject({ ...valid, remoteAddress: '192.168.2.5' })).statusCode).toBe(200)
  })

  it('counts bearer failures only and denies requests forwarded through loopback local access', async () => {
    let clock = 10
    const { app } = fixture({ now: () => clock })
    const headers = await pair(app)
    for (let n = 0; n < 22; n++)
      expect((await app.inject({ url: endpointsUrl, remoteAddress, headers })).statusCode).toBe(200)
    for (let n = 0; n < 20; n++)
      expect((await app.inject({ url: endpointsUrl, remoteAddress, headers: { authorization: 'Bearer bad' } })).statusCode).toBe(401)
    expect((await app.inject({ url: endpointsUrl, remoteAddress, headers })).statusCode).toBe(429)
    expect((await app.inject({ url: endpointsUrl, remoteAddress: '192.168.2.7', headers })).statusCode).toBe(200)
    expect((await app.inject({ url: remoteUrl, headers: { forwarded: 'for=192.168.2.8' } })).statusCode).toBe(403)
    expect((await app.inject({ url: endpointsUrl, headers: { host: 'pc.example.net' } })).statusCode).toBe(401)
    expect((await app.inject({ url: endpointsUrl, headers: { ...headers, host: 'pc.example.net' } })).statusCode).toBe(200)
    clock += 60_000
    expect((await app.inject({ url: endpointsUrl, remoteAddress, headers })).statusCode).toBe(200)
  })
})
