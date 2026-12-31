import { spawn, type ChildProcess } from 'node:child_process'
import { createHash, randomUUID } from 'node:crypto'
import type { LookupAddress } from 'node:dns'
import { lookup } from 'node:dns/promises'
import { EventEmitter, once } from 'node:events'
import { existsSync, readFileSync, statSync, writeFileSync } from 'node:fs'
import { get } from 'node:https'
import { connect, createServer } from 'node:net'
import { join } from 'node:path'
import { connect as connectTls, type TLSSocket } from 'node:tls'
import { expect, it, vi } from 'vitest'
import { config } from '../src/config/index.js'
import { ajv, root, schema } from '../src/core.js'
import { hasGlobalIpv6, normalizeRelay, P2pNetwork, selectP2pListeners } from '../src/network/p2p.js'
import { detectProxyTun, isProxyBenchmarkIp, type Interfaces } from '../src/network/remote.js'
import { loadOrCreateTlsIdentity } from '../src/network/tls.js'
import { base, device, fixture, pair, remoteAddress, session, temp } from './fixture.js'

vi.mock('node:dns/promises', { spy: true })
vi.mock('node:tls', { spy: true })

const p2pUrl = base + '/network/p2p'
const tlsPort = 19528
const pin = 'c'.repeat(64)
const defaultPeers = ['udp://161.33.207.13:51010', 'tcp://225284.xyz:11010',
  'tcp://161.33.207.13:51010', 'ws://161.33.207.13:51011']
const oldPeers = ['udp://161.33.207.13:51010', 'tcp://161.33.207.13:51010']
const legacyPeer = 'tcp://public.easytier.top:11010'

function fakeProcess() {
  const child = new EventEmitter()
  const kill = vi.fn(() => {
    queueMicrotask(() => { child.emit('exit'); child.emit('close') })
    return true
  })
  queueMicrotask(() => child.emit('spawn'))
  return Object.assign(child, { kill }) as unknown as ChildProcess
}

function setup(overrides: Partial<ConstructorParameters<typeof P2pNetwork>[0]> = {}) {
  const dataDir = temp()
  const hostId = randomUUID()
  const probe = vi.fn(async (ip: string, port: number, expected: string) => {
    const actual = ip === '127.0.0.1' ? 'different host' : hostId
    return port === tlsPort && actual === expected
  })
  const spawnCore = vi.fn((_file: string, _args: string[]) => fakeProcess())
  const inspect = vi.fn(async (_file: string, _port: number, command: 'peer' | 'connector') => command === 'connector'
    ? [{ url: defaultPeers[0], status: 'CONNECTED' }]
    : [
      { ipv4: '10.126.126.1', cost: 'Local', nat_type: 'FullCone' },
      { ipv4: '10.126.126.2', cost: 'p2p' },
    ])
  const options = { dataDir, hostId: () => hostId, httpPort: 19527, tlsPort, tlsCertSha256: pin,
    ips: () => ['192.168.1.101'], probe, spawnCore, binary: () => 'easytier-core.exe',
    rpcPort: async () => 19999, inspect, ...overrides }
  const p2p = new P2pNetwork(options)
  const file = join(options.dataDir, 'p2p.json')
  return { p2p, file, options, probe, spawnCore, inspect, hostId }
}

it('persists a random private room and rotates both credentials while retaining settings', async () => {
  const { p2p, file, options } = setup()
  const first = JSON.parse(readFileSync(file, 'utf8'))
  expect(first).toMatchObject({ enabled: true, relayPeers: defaultPeers })
  expect(first.networkName).toMatch(/^pr-[a-f0-9]{24}$/)
  expect(first.networkSecret).toMatch(/^[a-f0-9]{64}$/)
  expect(JSON.parse(readFileSync(setup().file, 'utf8')).networkSecret).not.toBe(first.networkSecret)
  if (process.platform !== 'win32') expect(statSync(file).mode & 0o777).toBe(0o600)
  const relayPeers = ['tcp://relay.example.net:65535', 'udp://8.8.8.8:1', 'ws://relay.example.com:80', 'wss://relay.example.com:443']
  await p2p.save({ enabled: false, relayPeers })
  await p2p.rotate()
  const next = JSON.parse(readFileSync(file, 'utf8'))
  expect(next).toMatchObject({ enabled: false, relayPeers })
  expect(next.networkName).not.toBe(first.networkName)
  expect(next.networkSecret).not.toBe(first.networkSecret)
  const loaded = new P2pNetwork(options)
  expect(await loaded.status()).toMatchObject({ enabled: false, networkName: next.networkName, relayPeers })
})

it.each([[legacyPeer], oldPeers, [...oldPeers].reverse()].map(peers => ({ peers })))(
  'migrates only exact historical defaults $peers without changing the room or enabled flag', async ({ peers }) => {
    const { p2p, file, options } = setup()
    await p2p.save({ enabled: false, relayPeers: peers })
    const before = JSON.parse(readFileSync(file, 'utf8'))
    const loaded = new P2pNetwork(options)
    expect(await loaded.status()).toMatchObject({ enabled: false, relayPeers: defaultPeers })
    expect(JSON.parse(readFileSync(file, 'utf8'))).toEqual({ ...before, relayPeers: defaultPeers })
  })

it('preserves custom relay lists even when they include the retired default', async () => {
  const { p2p, file, options } = setup()
  const custom = 'udp://relay.example.net:51010'
  for (const relayPeers of [[custom], [legacyPeer, custom], [...oldPeers, custom], oldPeers.slice(0, 1)]) {
    await p2p.save({ relayPeers })
    const before = readFileSync(file, 'utf8')
    expect((await new P2pNetwork(options).status()).relayPeers).toEqual(relayPeers)
    expect(readFileSync(file, 'utf8')).toBe(before)
  }
})

it('keeps custom files byte-for-byte while normalizing the in-memory relay and QR pool', async () => {
  const { file, options } = setup()
  const stored = JSON.parse(readFileSync(file, 'utf8'))
  const json = JSON.stringify({ ...stored, relayPeers: ['tcp://PUBLIC.EASYTIER.TOP:11010'] })
  writeFileSync(file, json)
  expect((await new P2pNetwork(options).status()).relayPeers).toEqual([legacyPeer])
  expect(readFileSync(file, 'utf8')).toBe(json)
  const input = ['wss://Example.NET', 'wss://My.Domain:443/ET_v1/part-2.~', 'ws://Host/et', 'ws://host:080/',
    ...defaultPeers]
  const peers = ['wss://example.net:443', 'wss://my.domain:443/ET_v1/part-2.~', 'ws://host:80/et', 'ws://host:80',
    ...defaultPeers]
  const p2p = new P2pNetwork(options)
  const cfg = { ...config({ NODE_ENV: 'test' }), dataDir: temp(), apolloDir: temp(), tlsPort }
  const { app } = fixture({ p2p, cfg })
  await p2p.save({ relayPeers: input })
  await p2p.start()
  expect(p2p.descriptor()?.peers).toEqual(peers)
  expect(JSON.parse(readFileSync(file, 'utf8')).relayPeers).toEqual(peers)
  const { qr } = await session(app)
  expect(qr.p2p.peers).toEqual(peers)
  const valid = ajv.compile(schema('pair-qr'))
  const validate = (peers: string[]) => valid({ ...qr, p2p: { ...qr.p2p, peers } })
  expect(validate(input)).toBe(true)
  expect(validate(peers)).toBe(true)
  expect(validate([...input, 'wss://ninth'])).toBe(false)
  for (const uri of ['wss://host/../x', 'ws://host//x', 'wss://host/?token', 'ws://host/#x',
    'ws://host/%20', 'tcp://host:80/path', 'udp://host:9/', 'udp://host', 'ws://host/' + 'a'.repeat(128)])
    expect(validate([uri]), uri).toBe(false)
  expect(normalizeRelay('ws://host/' + 'a'.repeat(127))).toBe('ws://host:80/' + 'a'.repeat(127))
})

it('retains the preferred WSS relays in an oversized QR and delivers the entire pool on claim', async () => {
  const { p2p } = setup()
  const cfg = { ...config({ NODE_ENV: 'test' }), dataDir: temp(), apolloDir: temp(), tlsPort }
  const { app } = fixture({ p2p, cfg })
  const host = ('a'.repeat(63) + '.').repeat(3) + 'example.net'
  const relayPeers = Array.from({ length: 8 }, (_, i) => 'wss://' + host + ':443/' + 'b'.repeat(126) + i)
  await p2p.save({ relayPeers })
  await p2p.start()
  const { qr, uri } = await session(app)
  expect(uri.length).toBeLessThanOrEqual(2953)
  expect(qr.p2p.peers.length).toBeGreaterThan(0)
  expect(qr.p2p.peers.length).toBeLessThan(8)
  expect(qr.p2p.peers).toEqual(relayPeers.slice(0, qr.p2p.peers.length))
  const claim = await app.inject({ method: 'POST', url: base + '/pair/claim', remoteAddress,
    payload: { ...device, pairToken: qr.pairToken } })
  expect(claim.json().hostInfo.p2p.peers).toEqual(relayPeers)
})

it('rejects malformed payloads, invalid port ranges, unsafe characters and private relay literals', () => {
  const { p2p, file } = setup()
  const before = readFileSync(file, 'utf8')
  for (const peer of ['https://good.net:80', 'tcp://good.net:0', 'tcp://good.net:65536',
    'tcp://relay.example:1\n', 'tcp://relay .example:1', 'tcp://u@host:80', 'tcp://host:80/path',
    'tcp://host:80&cmd', 'tcp://127.0.0.1:80', 'tcp://169.254.169.254:80', 'tcp://192.168.0.4:80',
    'tcp://10.0.0.1:80', 'tcp://172.16.0.1:80', 'tcp://localhost:80', 'tcp://2130706433:80',
    'tcp://0x7f000001:80', 'tcp://bad..example:80', 'wss://localhost', 'wss://a.localhost./x',
    'ws://127.1', 'wss://127.0.0.1', 'wss://100.64.0.1', 'ws://224.0.0.2', 'ws://0.0.0.0', 'ws://user@domain',
    'wss://host:65536', 'wss://host:0/et', 'ws://my.0x1', 'wss://-bad.host', 'wss://host/ex ample',
    'wss://host/../etc', 'ws://domain/path..txt', 'ws://host//et', 'ws://host/et//a', 'wss://host/%2f',
    'wss://host?a=b', 'wss://host/et#ref', 'ws://host/a\n', 'wss://host/' + 'a'.repeat(128),
    'tcp://host', 'udp://host:80/test']) {
    expect(() => p2p.save({ relayPeers: [peer] }), peer).toThrow('invalid_p2p_config')
  }
  for (const change of [{ enabled: 'false' }, { networkSecret: 'x' }, { relayPeers: [] },
    { relayPeers: ['wss://HOST', 'wss://host:443/'] }, { relayPeers: Array(5).fill('tcp://host:80') },
    { relayPeers: Array.from({ length: 9 }, (_, i) => 'ws://host/' + i) }])
    expect(() => p2p.save(change)).toThrow('invalid_p2p_config')
  expect(readFileSync(file, 'utf8')).toBe(before)
})

it('verifies host identity on loopback and LAN, confines forwarding and serializes restart and rotation', async () => {
  const { p2p, probe, spawnCore, hostId, options } = setup({
    interfaces: () => ({ Ethernet: [v4('192.168.1.101'), v6('240e::1')], ChatGPTSplit: [v4('198.18.0.1')] }),
  })
  expect(p2p.descriptor()).toBeUndefined()
  await p2p.start()
  try {
    expect(probe.mock.calls).toEqual([['127.0.0.1', tlsPort, hostId, pin], ['192.168.1.101', tlsPort, hostId, pin]])
    const args = spawnCore.mock.calls[0]![1]
    const descriptor = p2p.descriptor()!
    expect(descriptor).toMatchObject({ provider: 'easytier', hostIp: '10.126.127.1', companionPort: tlsPort, apolloPort: 47989 })
    expect(args).toEqual([
      '--config-file', join(options.dataDir, 'p2p-forwarding.toml'),
      '--machine-id', hostId, '--network-name', descriptor.networkName, '--network-secret', descriptor.networkSecret,
      '--ipv4', '10.126.126.1/24', '--no-tun', '--use-smoltcp', '--latency-first',
      '--multi-thread', '--multi-thread-count', '4',
      '--default-protocol', 'udp', '--need-p2p',
      '--bind-device', 'true', '--enable-kcp-proxy',
      '--proxy-networks', '192.168.1.101/32->10.126.127.1/32', '--tcp-whitelist', '19528', '47984', '47989', '48010',
      '--udp-whitelist', '47998-48000', '48010', '--relay-network-whitelist', descriptor.networkName,
      '--listeners', 'udp://192.168.1.101:0', 'tcp://192.168.1.101:0', 'udp://[::]:0', 'tcp://[::]:0',
      '--rpc-portal', '127.0.0.1:19999',
      '--peers', ...defaultPeers,
    ])
    expect(args).not.toContain('19527')
    expect(args).not.toContain('47990')
    expect(args).not.toContain('--enable-udp-fec')
    const forwarding = readFileSync(join(options.dataDir, 'p2p-forwarding.toml'), 'utf8')
    expect(forwarding).toContain('default_action = 2')
    expect(forwarding).toContain('ports = ["19528","47984","47989","48010"]')
    expect(forwarding).toContain('ports = ["47998-48000","48010"]')
    expect(forwarding).not.toContain(descriptor.networkSecret)
    expect(await p2p.status()).toMatchObject({ running: true, relayConnected: true, natType: 'FullCone', peerCount: 1 })
    const [rotated, stopped] = await Promise.all([p2p.rotate(), p2p.save({ enabled: false })])
    expect(rotated).toMatchObject({ running: true, enabled: true })
    expect(rotated.networkName).not.toBe(descriptor.networkName)
    expect(stopped).toMatchObject({ running: false, enabled: false })
    expect(spawnCore).toHaveBeenCalledTimes(2)
    for (const result of spawnCore.mock.results) expect(result.value.kill).toHaveBeenCalledWith('SIGTERM')
    expect(p2p.descriptor()).toBeUndefined()
  } finally { await p2p.close() }
})

const connector = { url: { url: 'udp://161.33.207.13:51010' } }
const relay = { ipv4: '0.0.0.0', tunnel_proto: 'udp' }
const own = { ipv4: '10.126.126.1', cost: 'Local', nat_type: 'FullCone' }
const v4 = (address: string, internal = false) => ({ address, family: 'IPv4', internal })
const v6 = (address: string, internal = false) => ({ address, family: 'IPv6', internal })

it('defaults legacy rooms to KCP, leaves fallback unbound and persists independent KCP and DERP changes', async () => {
  const { file, options, spawnCore } = setup({ interfaces: () => ({ ChatGPTSplit: [v4('192.168.1.101')] }) })
  const legacy = JSON.parse(readFileSync(file, 'utf8'))
  delete legacy.kcpProxy
  delete legacy.derpMapUrl
  writeFileSync(file, JSON.stringify(legacy))
  const room = new P2pNetwork(options)
  const args = () => spawnCore.mock.calls.at(-1)![1]
  const derpMapUrl = 'https://relay.example.net:8443/derp/map?region=cn'
  try {
    await room.start()
    expect(await room.status()).toMatchObject({ kcpProxy: true, derpMapUrl: '', networkName: legacy.networkName })
    expect(args()).toContain('udp://0.0.0.0:0')
    expect(args()).not.toContain('--bind-device')
    expect(args()).toContain('--enable-kcp-proxy')
    expect(args()).not.toContain('--derp-map')
    await room.save({ kcpProxy: false })
    expect(args()).not.toContain('--enable-kcp-proxy')
    await room.save({ derpMapUrl })
    expect(args().slice(args().indexOf('--derp-map'), args().indexOf('--derp-map') + 2)).toEqual(['--derp-map', derpMapUrl])
    expect(await new P2pNetwork(options).status()).toMatchObject({ kcpProxy: false, derpMapUrl })
    expect(room.descriptor()).not.toHaveProperty('derpMapUrl')
    expect(room.descriptor()).not.toHaveProperty('kcpProxy')
    await room.save({ kcpProxy: true, derpMapUrl: '' })
    expect(args()).toContain('--enable-kcp-proxy')
    expect(args()).not.toContain('--derp-map')
  } finally { await room.close() }
})

it('rejects invalid DERP URLs on writes and on disk before launching the core', async () => {
  const { file, options, p2p, spawnCore } = setup()
  const before = readFileSync(file, 'utf8')
  for (const derpMapUrl of ['http://relay.net', 'https:relay.net', 'https:///relay.net', 'https://user@relay.net',
    'https://user:password@relay.net', 'https://@relay.net', 'https://relay.net/\nmap', 'https://relay.net/\u0000',
    'file:///config.json', 'https://relay.net\\map', 'https://relay.net/' + 'a'.repeat(2048), 1, null]) {
    expect(() => p2p.save({ derpMapUrl })).toThrow('invalid_p2p_config')
  }
  expect(() => p2p.save({ kcpProxy: 'true' })).toThrow('invalid_p2p_config')
  expect(readFileSync(file, 'utf8')).toBe(before)
  writeFileSync(file, JSON.stringify({ ...JSON.parse(before), derpMapUrl: 'http://relay.net' }))
  const invalid = new P2pNetwork(options)
  await invalid.start()
  expect(await invalid.status()).toMatchObject({ enabled: false, error: 'p2p_config_unavailable' })
  expect(spawnCore).not.toHaveBeenCalled()
})

it('binds the first matching private physical IPv4 and only adds dual-stack listeners when available', () => {
  const interfaces = {
    Ethernet: [v4('169.254.1.2'), v4('8.8.8.8'), v4('100.64.0.1'), v4('10.0.0.1', true), v4('192.168.1.2')],
    WiFi: [v4('172.31.4.5')], 'vEthernet (WSL)': [v4('172.24.0.1')], EasyTier: [v4('10.126.126.1')],
    ChatGPTSplit: [v4('198.18.0.1')], mismatched: [v6('192.168.1.9')], inactive: undefined,
  }
  const invalid = ['172.24.0.1', '10.126.126.1', '10.0.0.1', '10.1.2.3', '198.18.0.1',
    '169.254.1.2', '8.8.8.8', '100.64.0.1', '192.168.1.9']
  const ips = [...invalid, '172.31.4.5', '192.168.1.2']
  const lan = ['udp://172.31.4.5:0', 'tcp://172.31.4.5:0']
  expect(selectP2pListeners(ips, interfaces, false)).toEqual(lan)
  expect(selectP2pListeners(ips, interfaces, true)).toEqual([...lan, 'udp://[::]:0', 'tcp://[::]:0'])
  const fallback = ['udp://0.0.0.0:0', 'tcp://0.0.0.0:0']
  expect(selectP2pListeners(invalid, interfaces, true)).toEqual(fallback)
  expect(selectP2pListeners(ips, {}, false)).toEqual(fallback)
  expect(selectP2pListeners([], interfaces, true)).toEqual(fallback)
})

it('reports the first non-internal proxy TUN adapter and refreshes status when it disappears', async () => {
  for (const address of ['198.18.0.0', '198.19.255.255']) expect(isProxyBenchmarkIp(address)).toBe(true)
  for (const address of ['198.17.255.255', '198.20.0.0', '198.18.0.256', '198.18.example', '::1'])
    expect(isProxyBenchmarkIp(address)).toBe(false)
  const interfaces: Interfaces = {
    inactive: undefined, internal: [v4('198.18.0.1', true)], mismatched: [v6('198.19.0.1')],
    Ethernet: [v4('192.168.1.101')], ChatGPTSplit: [v4('198.19.0.2')], Clash: [v4('198.18.0.1')],
  }
  expect(detectProxyTun(interfaces)).toEqual({ detected: true, adapter: 'ChatGPTSplit' })
  const { p2p } = setup({ interfaces: () => interfaces })
  expect(await p2p.status()).toMatchObject({ proxyTunDetected: true, proxyTunAdapter: 'ChatGPTSplit' })
  delete interfaces.ChatGPTSplit
  delete interfaces.Clash
  expect(detectProxyTun(interfaces)).toEqual({ detected: false, adapter: null })
  expect(await p2p.status()).toMatchObject({ proxyTunDetected: false, proxyTunAdapter: null })
})

it('detects only global unicast IPv6 on non-virtual, non-internal adapters', async () => {
  expect(hasGlobalIpv6({
    Ethernet: ['::1', 'fe80::1', 'fc00::1', 'fdab::2', '2::1', '4000::1', '2000:bad'].map(ip => v6(ip)),
    WiFi: [v6('3000::1', true)], Tailscale: [v6('2001::1')], 'vEthernet (WSL)': [v6('2401::5')],
    'EasyTier VPN': [v6('2001::1')], '虚拟网卡': [v6('2001::3')], inactive: undefined,
  })).toBe(false)
  expect(hasGlobalIpv6({ WiFi: [v6('3fff::1234')] })).toBe(true)
  const { p2p } = setup({ interfaces: () => ({ Ethernet: [v6('240e:1234::1')] }) })
  expect(await p2p.status()).toMatchObject({ ipv6Available: true, p2pLink: null, connectedRelayCount: 0,
    totalRelayCount: 4, relayConnected: false })
})

it('matches both connector URL shapes and WebSocket roots, and shares one inspection with link polling', async () => {
  const inspect = vi.fn(async (_file: string, _port: number, command: 'peer' | 'connector') => command === 'connector'
    ? [connector, { url: defaultPeers[1], status: 'CONNECTED' }, { url: defaultPeers[2], status: 'CONNECTING' },
      { url: { url: defaultPeers[3] + '/' } }, { url: 'tcp://other.net:80', status: 'CONNECTED' }, null]
    : [own, { ...relay, tunnel_proto: 'ws,udp', lat_ms: '130.26' }, { tunnel_proto: 'tcp', lat_ms: 'bad' },
      { ipv4: '10.126.126.3', cost: 'relay', lat_ms: '141' },
      { ipv4: '10.126.126.2', cost: 'p2p', lat_ms: '38.96', loss_rate: '0.0%', tunnel_proto: 'udp6' },
      { ipv4: '192.168.1.1', cost: 'relay', lat_ms: 1 }])
  const { p2p } = setup({ inspect })
  try {
    await p2p.start()
    const [status, link] = await Promise.all([p2p.status(), p2p.linkQuality()])
    expect(status).toMatchObject({ peerCount: 3, relayConnected: true, connectedRelayCount: 3, totalRelayCount: 4 })
    expect(status.relays).toEqual([
      { url: defaultPeers[0], protocol: 'udp', connected: true, latencyMs: 130.3 },
      { url: defaultPeers[1], protocol: 'tcp', connected: true, latencyMs: null },
      { url: defaultPeers[2], protocol: 'tcp', connected: false, latencyMs: null },
      { url: defaultPeers[3], protocol: 'ws', connected: true, latencyMs: 130.3 },
    ])
    expect(link).toEqual({ mode: 'direct', latencyMs: 39, lossPct: 0, tunnelProto: 'udp6', ipv6: true })
    expect(status.p2pLink).toEqual(link)
    expect(await p2p.linkQuality()).toEqual(link)
    expect(inspect).toHaveBeenCalledTimes(2)
    await p2p.rotate()
    expect(inspect).toHaveBeenCalledTimes(4)
    await p2p.save({ enabled: false })
    expect(await p2p.linkQuality()).toBeNull()
  } finally { await p2p.close() }
})

it.each([
  { protocols: 'tcp,udp,ws', expected: [164.6, 184.6, 164.6, 164.6] },
  { protocols: 'tcp', expected: [null, null, null, null] },
])('attributes relay RTT only when TCP and $protocols are distinguishable', async ({ protocols, expected }) => {
  const { p2p } = setup({ inspect: async (_file, _port, command) => command === 'connector'
    ? defaultPeers.map(url => ({ url: { url: url.startsWith('ws:') ? url + '/' : url } }))
    : [own, { ...relay, tunnel_proto: 'tcp', lat_ms: '184.59' },
      { ...relay, tunnel_proto: protocols, lat_ms: '164.64' }] })
  try {
    await p2p.start()
    const status = await p2p.status()
    expect(status.connectedRelayCount).toBe(4)
    expect(status.relays.map(row => row.latencyMs)).toEqual(expected)
  } finally { await p2p.close() }
})

it.each([
  { client: { cost: 'relay', lat_ms: 160, loss_rate: '4.25%', tunnel_proto: 'tcp' },
    expected: { mode: 'relay', latencyMs: 160, lossPct: 4.25, tunnelProto: 'tcp', ipv6: false } },
  { client: { cost: 'Relay (2)', lat_ms: 'NaN', loss_rate: 100, tunnel_proto: 'udp,tcp' },
    expected: { mode: 'relay', latencyMs: null, lossPct: 100, tunnelProto: 'udp,tcp', ipv6: false } },
  { client: { cost: 'relayFake', lat_ms: -1, loss_rate: '101%', tunnel_proto: 'udp6<script>' },
    expected: { mode: 'unknown', latencyMs: null, lossPct: null, tunnelProto: null, ipv6: false } },
  { client: { cost: 'p2p', lat_ms: '', loss_rate: '-1%', tunnel_proto: '6'.repeat(25) },
    expected: { mode: 'direct', latencyMs: null, lossPct: null, tunnelProto: null, ipv6: false } },
  { client: null, expected: null },
])('sanitizes client link quality for $client', async ({ client, expected }) => {
  const { p2p } = setup({ inspect: async (_file, _port, command) => command === 'connector' ? [connector] :
    [own, relay, { ipv4: 'invalid' }, ...(client ? [{ ...client, ipv4: '10.126.126.2' }] : [])] })
  try {
    await p2p.start()
    expect((await p2p.status()).p2pLink).toEqual(expected)
  } finally { await p2p.close() }
})

it.each([
  { name: 'omitted status with active relay', row: connector, peers: [relay], connected: true },
  { name: 'omitted status without relay', row: connector, peers: [], connected: false },
  { name: 'inactive relay', row: connector, peers: [{ tunnel_proto: '-' }], connected: false },
  { name: 'missing URL', row: {}, peers: [relay], connected: false },
  { name: 'disconnected', row: { ...connector, status: 'DISCONNECTED' }, peers: [relay], connected: false },
  { name: 'connecting', row: { ...connector, status: 'CONNECTING' }, peers: [relay], connected: false },
])('handles EasyTier v2.7.2 connector JSON: $name', async ({ row, peers, connected }) => {
  const { p2p } = setup({ inspect: async (_file, _port, command) => command === 'connector'
    ? [row] : [{ ipv4: '10.126.126.1', cost: 'Local' }, ...peers] })
  try {
    await p2p.start()
    expect((await p2p.status()).relayConnected).toBe(connected)
  } finally { await p2p.close() }
})

it('uses connector status and retains peer data when the connector command is unavailable', async () => {
  const clock = vi.spyOn(Date, 'now')
  const inspect = vi.fn(async (_file: string, _port: number, command: 'peer' | 'connector') => {
    if (command === 'connector') return [{ status: 'DISCONNECTED' }]
    return [
      { ipv4: '10.126.126.1', cost: 'Local', nat_type: 'PortRestricted' },
      { ipv4: '', tunnel_proto: 'tcp' },
      { ipv4: '10.126.126.2', cost: 'p2p' },
    ]
  })
  const { p2p } = setup({ inspect })
  try {
    await p2p.start()
    expect(await p2p.status()).toMatchObject({ relayConnected: false, natType: 'PortRestricted', peerCount: 1 })
    expect(inspect).toHaveBeenCalledWith('easytier-cli.exe', 19999, 'connector')
    inspect.mockImplementation(async (_file, _port, command) => {
      if (command === 'connector') throw Error('Connector command unavailable')
      return [
        { ipv4: '10.126.126.1', cost: 'Local', nat_type: 'PortRestricted' },
        { ipv4: '', tunnel_proto: 'tcp' },
        { ipv4: '10.126.126.2', cost: 'p2p' },
      ]
    })
    expect((await p2p.status()).relayConnected).toBe(false)
    clock.mockReturnValue(Date.now() + 2501)
    expect(await p2p.status()).toMatchObject({ relayConnected: true, connectedRelayCount: 0,
      natType: 'PortRestricted', peerCount: 1 })
  } finally { clock.mockRestore(); await p2p.close() }
})

it('keeps the desktop available without the binary, a verified TLS target or a safe port', async () => {
  const missing = setup({ binary: () => undefined })
  const mismatch = setup({ probe: async () => false })
  const reserved = setup({ tlsPort: 47990 })
  const noTls = setup({ tlsPort: 0 })
  const noCli = setup({ inspect: async () => { throw Error('Unavailable CLI') } })
  try {
    for (const { p2p } of [missing, mismatch, reserved, noTls, noCli]) await p2p.start()
    expect(await missing.p2p.status()).toMatchObject({ enabled: true, binaryAvailable: false, running: false })
    expect(await mismatch.p2p.status()).toMatchObject({ error: 'p2p_target_unavailable', running: false })
    expect(await reserved.p2p.status()).toMatchObject({ error: 'p2p_tls_unavailable', running: false })
    expect(await noTls.p2p.status()).toMatchObject({ error: 'p2p_tls_unavailable', running: false })
    expect(await noCli.p2p.status()).toMatchObject({ running: true, relayConnected: false, natType: null, peerCount: 0 })
  } finally { await Promise.all([missing, mismatch, reserved, noTls, noCli].map(({ p2p }) => p2p.close())) }
})

it('probes a validated local draft in parallel, sorts it stably and never saves or rotates it', async () => {
  const probeRelay = vi.fn(async (url: string, signal: AbortSignal) => {
    expect(signal.aborted).toBe(false)
    if (url.startsWith('udp:')) throw Error('refused')
    return { reachable: true, proxied: false, latencyMs: url.startsWith('wss:') ? 8.2 : 19 }
  })
  const { p2p, file, spawnCore } = setup({ probeRelay })
  const { app } = fixture({ p2p })
  const before = readFileSync(file, 'utf8')
  const url = p2pUrl + '/probe'
  const relayPeers = ['udp://relay.net:90', 'tcp://relay.net:90', 'ws://relay.net/et', 'wss://RELAY.NET/et']
  const response = await app.inject({ method: 'POST', url, payload: { relayPeers } })
  expect(response.statusCode).toBe(200)
  expect(response.json()).toEqual({
    results: [
      { url: 'wss://relay.net:443/et', protocol: 'wss', reachable: true, proxied: false, latencyMs: 8.2 },
      { url: 'tcp://relay.net:90', protocol: 'tcp', reachable: true, proxied: false, latencyMs: 19 },
      { url: 'ws://relay.net:80/et', protocol: 'ws', reachable: true, proxied: false, latencyMs: 19 },
      { url: 'udp://relay.net:90', protocol: 'udp', reachable: false, proxied: false, latencyMs: null },
    ],
    recommendedPeers: ['wss://relay.net:443/et', 'tcp://relay.net:90', 'ws://relay.net:80/et', 'udp://relay.net:90'],
  })
  for (const payload of [undefined, {}]) {
    const result = await app.inject({ method: 'POST', url, ...(payload && { payload }) })
    expect(result.json().recommendedPeers).toEqual([...defaultPeers.slice(1), defaultPeers[0]])
  }
  expect(probeRelay).toHaveBeenCalledTimes(12)
  expect(readFileSync(file, 'utf8')).toBe(before)
  expect(spawnCore).not.toHaveBeenCalled()
})

it('blocks remote probes and rejects the entire unsafe pool before any connections', async () => {
  const probeRelay = vi.fn(async () => ({ reachable: true, proxied: false, latencyMs: 1 }))
  const { p2p } = setup({ probeRelay })
  const { app } = fixture({ p2p })
  const url = p2pUrl + '/probe'
  const headers = await pair(app)
  for (const request of [{ remoteAddress }, { remoteAddress, headers }, { headers: { forwarded: 'for=1.2.3.4' } }])
    expect((await app.inject({ method: 'POST', url, ...request })).statusCode).toBe(403)
  for (const payload of [{ enabled: true }, { relayPeers: null }, { relayPeers: [] },
    { relayPeers: ['tcp://relay.net:90', 'wss://127.0.0.1'] }, { relayPeers: ['ws://169.254.169.254/latest'] },
    { relayPeers: ['udp://100.127.255.255:1'] }, { relayPeers: ['ws://host', 'ws://HOST:80'] },
    { relayPeers: Array.from({ length: 9 }, (_, i) => 'ws://relay.net/' + i) }]) {
    const response = await app.inject({ method: 'POST', url, payload })
    expect(response.statusCode).toBe(400)
    expect(response.json().error).toBe('invalid_p2p_config')
  }
  expect(probeRelay).not.toHaveBeenCalled()
})

it('rejects mixed private DNS answers and pins the checked address with TLS SNI for WSS probes', async () => {
  const { p2p } = setup()
  const peer = 'wss://relay.example/et'
  const lookupAll = vi.mocked<(host: string, options: { all: true }) => Promise<LookupAddress[]>>(lookup)
  const proxy = { family: 4, address: '198.18.0.68' }
  for (const target of [{ family: 4, address: '192.168.2.1' }, { family: 6, address: 'fd00::1' },
    { family: 6, address: '::ffff:127.0.0.1' }]) {
    lookupAll.mockResolvedValueOnce([proxy, target])
    await expect(p2p.probeRelays([peer])).rejects.toMatchObject({ statusCode: 400, message: 'invalid_p2p_config' })
  }
  expect(connectTls).not.toHaveBeenCalled()
  lookupAll.mockResolvedValueOnce([proxy])
  const socket = Object.assign(new EventEmitter(), { destroy: vi.fn() })
  vi.mocked(connectTls).mockImplementationOnce(() => {
    queueMicrotask(() => socket.emit('secureConnect'))
    return socket as unknown as TLSSocket
  })
  const result = await p2p.probeRelays([peer])
  expect(connectTls).toHaveBeenCalledExactlyOnceWith({
    host: proxy.address, port: 443, rejectUnauthorized: true, servername: 'relay.example',
  })
  expect(result.results).toMatchObject([{ protocol: 'wss', reachable: true, proxied: true, latencyMs: expect.any(Number) }])
  expect(socket.destroy).toHaveBeenCalledOnce()
})

it('ranks direct connections ahead of 0 ms FakeIP and TUN sockets, then unreachable relays', async () => {
  const { p2p } = setup()
  const lookupAll = vi.mocked<(host: string, options: { all: true }) => Promise<LookupAddress[]>>(lookup)
  const clock = vi.spyOn(performance, 'now').mockReturnValue(0)
  const peers = ['wss://fake.example:443', 'wss://tun.example:443', 'wss://down.example:443', 'wss://lan.example:443']
  try {
    for (const [i, address] of ['198.18.0.5', '8.8.8.8', '1.1.1.1', '9.9.9.9'].entries()) {
      lookupAll.mockResolvedValueOnce([{ family: 4, address }])
      vi.mocked(connectTls).mockImplementationOnce(() => {
        const socket = Object.assign(new EventEmitter(), {
          localAddress: i === 1 ? '198.19.0.1' : '192.168.1.101', destroy: vi.fn(),
        })
        if (i === 3) setImmediate(() => { clock.mockReturnValue(45); socket.emit('secureConnect') })
        else queueMicrotask(() => i === 2 ? socket.emit('error', Error('offline')) : socket.emit('secureConnect'))
        return socket as unknown as TLSSocket
      })
    }
    const { results, recommendedPeers } = await p2p.probeRelays(peers)
    expect(recommendedPeers).toEqual([peers[3], peers[0], peers[1], peers[2]])
    expect(results).toMatchObject([
      { reachable: true, proxied: false, latencyMs: 45 },
      { reachable: true, proxied: true, latencyMs: 0 },
      { reachable: true, proxied: true, latencyMs: 0 },
      { reachable: false, proxied: false, latencyMs: null },
    ])
  } finally { clock.mockRestore() }
})

it('bounds even a stuck relay probe and preserves completed results', async () => {
  const { p2p } = setup({ probeRelay: async url => url.startsWith('udp:') ? new Promise(() => {}) :
    { reachable: true, proxied: false, latencyMs: 0 } })
  const result = await p2p.probeRelays(oldPeers)
  expect(result.results).toMatchObject([{ reachable: true, latencyMs: 0 }, { reachable: false, latencyMs: null }])
}, 4500)

it('exposes only sanitized P2P quality on paired telemetry and tolerates link failure', async () => {
  let now = 1000
  const { p2p } = setup({ inspect: async (_file, _port, command) => command === 'connector' ? [connector] :
    [own, relay, { ipv4: '10.126.126.2', cost: 'p2p', tunnel_proto: 'udp6', lat_ms: '35.6', loss_rate: '1%' }] })
  const { app } = fixture({ p2p, now: () => now, gpuProbe: async () => 'RTX, 10, 40, 100, 450' })
  const url = base + '/host/telemetry'
  expect((await app.inject({ url, remoteAddress })).statusCode).toBe(401)
  const headers = await pair(app)
  const read = async () => (await app.inject({ url, remoteAddress, headers })).json()
  expect((await read()).p2pLink).toBeNull()
  await p2p.start()
  now += 2001
  const local = (await app.inject(p2pUrl)).json()
  const telemetry = await read()
  expect(telemetry.p2pLink).toEqual({ mode: 'direct', latencyMs: 35.6, lossPct: 1, tunnelProto: 'udp6', ipv6: true })
  expect(telemetry.p2pLink).toEqual(local.p2pLink)
  for (const key of ['relays', 'networkSecret', 'networkName', 'relayPeers']) expect(telemetry).not.toHaveProperty(key)
  vi.spyOn(p2p, 'linkQuality').mockRejectedValue(Error('CLI failure'))
  now += 2001
  expect(await read()).toMatchObject({ p2pLink: null, gpu: { name: 'RTX' }, memory: { totalMb: expect.any(Number) },
    display: { topology: 'unknown' } })
})

it('protects local settings and publishes descriptors only with TLS and a valid pairing', async () => {
  const { p2p } = setup()
  const cfg = { ...config({ NODE_ENV: 'test' }), dataDir: temp(), apolloDir: temp(), tlsPort }
  const { app } = fixture({ cfg, p2p })
  const validQR = ajv.compile(schema('pair-qr'))
  const old = await session(app)
  expect(validQR(old.qr)).toBe(true)
  expect(old.qr).not.toHaveProperty('p2p')
  await p2p.start()
  const { qr, legacyUri, uri } = await session(app)
  expect(validQR(qr)).toBe(true)
  expect(qr.p2p).toEqual(p2p.descriptor())
  expect(validQR({ ...qr, p2p: { ...qr.p2p, peers: [] } })).toBe(false)
  expect(validQR({ ...qr, p2p: { ...qr.p2p, networkSecret: 'invalid' } })).toBe(false)
  expect(uri.length).toBeLessThanOrEqual(2953)
  expect(validQR(JSON.parse(Buffer.from(legacyUri.slice('gc://pair?d='.length), 'base64url').toString()))).toBe(true)
  expect(legacyUri).not.toContain(qr.p2p.networkSecret)
  const legacy = JSON.parse(Buffer.from(legacyUri.slice('gc://pair?d='.length), 'base64url').toString())
  expect(legacy).not.toHaveProperty('p2p')
  expect(legacy).not.toHaveProperty('endpoints')
  expect(legacy.pairToken).toBe(qr.pairToken)
  const status = await app.inject(p2pUrl)
  expect(status.json()).toMatchObject({ running: true, binaryAvailable: true })
  expect(status.body).not.toContain('networkSecret')
  expect(status.body).not.toContain(qr.p2p.networkSecret)
  const claim = await app.inject({ method: 'POST', url: base + '/pair/claim', remoteAddress,
    payload: { ...device, pairToken: qr.pairToken } })
  expect(claim.statusCode).toBe(200)
  expect(claim.json().hostInfo.p2p).toEqual(qr.p2p)
  const headers = { authorization: 'Bearer ' + claim.json().deviceToken }
  const endpoints = base + '/network/endpoints'
  expect((await app.inject({ url: endpoints, remoteAddress })).statusCode).toBe(401)
  expect((await app.inject(endpoints)).json()).not.toHaveProperty('p2p')
  expect((await app.inject({ url: endpoints, remoteAddress, headers })).json().p2p).toEqual(qr.p2p)
  for (const request of [
    { method: 'GET' as const, url: p2pUrl },
    { method: 'PUT' as const, url: p2pUrl, payload: { enabled: false } },
    { method: 'POST' as const, url: p2pUrl + '/rotate' },
  ]) expect((await app.inject({ ...request, remoteAddress, headers })).statusCode).toBe(403)
  const pending = await session(app)
  const rotate = await app.inject({ method: 'POST', url: p2pUrl + '/rotate' })
  expect(rotate.json().networkName).not.toBe(qr.p2p.networkName)
  expect(rotate.body).not.toContain('networkSecret')
  expect((await app.inject({ method: 'POST', url: base + '/pair/claim', remoteAddress,
    payload: { ...device, pairToken: pending.qr.pairToken } })).statusCode).toBe(401)
  expect((await app.inject({ method: 'PUT', url: p2pUrl, payload: { enabled: false } })).json())
    .toMatchObject({ enabled: false, running: false })
  expect((await app.inject({ url: endpoints, remoteAddress, headers })).json()).not.toHaveProperty('p2p')
})

async function localPorts(count: number) {
  const sockets = Array.from({ length: count }, () => createServer())
  await Promise.all(sockets.map(socket => once(socket.listen(0, '127.0.0.1'), 'listening')))
  try {
    return sockets.map(socket => {
      const address = socket.address()
      if (!address || typeof address === 'string') throw Error('Expected local TCP port')
      return address.port
    })
  } finally { await Promise.all(sockets.map(socket => once(socket.close(), 'close'))) }
}

function pinnedHealth(port: number, certPem: string) {
  return new Promise<{ hostId: string; pin: string; status: number }>((resolve, reject) => {
    get({ hostname: '127.0.0.1', port, path: base + '/health', ca: certPem, servername: 'localhost',
      agent: false, signal: AbortSignal.timeout(1500) }, response => {
      const cert = (response.socket as TLSSocket).getPeerCertificate()
      let body = ''
      response.setEncoding('utf8').on('data', chunk => { body += chunk }).on('error', reject).on('end', () => {
        try {
          resolve({ hostId: JSON.parse(body).hostId, pin: createHash('sha256').update(cert.raw).digest('hex'),
            status: response.statusCode! })
        } catch (error) { reject(error) }
      })
    }).on('error', reject)
  })
}

it.runIf(process.platform === 'win32' && process.env.GC_TEST_EASYTIER === '1')(
  'forwards pinned HTTPS and blocks plaintext HTTP between two EasyTier cores with KCP, then reaps both', async () => {
    const binary = join(root, 'pc-hub/vendor/easytier/easytier-core.exe')
    expect(existsSync(binary)).toBe(true)
    const [httpPort, tlsPort, listener, httpsForward, httpForward, clientRpc] = await localPorts(6) as
      [number, number, number, number, number, number]
    const cfg = { ...config({ NODE_ENV: 'test' }), host: '127.0.0.1', port: httpPort, tlsPort,
      dataDir: temp(), apolloDir: temp() }
    const tls = loadOrCreateTlsIdentity(cfg.dataDir)
    let host: ChildProcess | undefined
    let hostArgs: string[] = []
    let client: ChildProcess | undefined
    let clientDone: Promise<void> | undefined
    const p2p = new P2pNetwork({
      dataDir: cfg.dataDir, httpPort: cfg.port, hostId: () => readFileSync(join(cfg.dataDir, 'host-id'), 'utf8').trim(),
      tlsPort, tlsCertSha256: tls.sha256, ips: () => [], binary: () => binary,
      spawnCore: (file, args) => {
        // Keep the production mapping and whitelists, and isolate rendezvous to this loopback test.
        const isolated = args.slice(0, args.indexOf('--peers'))
        hostArgs = isolated
        isolated.splice(isolated.indexOf('--listeners') + 1, 2, 'tcp://127.0.0.1:' + listener)
        return host = spawn(file, isolated, { windowsHide: true, stdio: 'ignore' })
      },
    })
    const { app } = fixture({ cfg, p2p })
    try {
      const direct = await app.listen({ host: cfg.host, port: httpPort })
      await app.listenTls()
      const directResponse = await fetch(direct + base + '/health', { signal: AbortSignal.timeout(1500) })
      expect(directResponse.status).toBe(200)
      const { hostId } = await directResponse.json()
      await expect.poll(() => p2p.status(), {
        interval: 250, timeout: 12000,
      }).toMatchObject({ enabled: true, running: true, binaryAvailable: true, natType: expect.any(String) })
      const descriptor = p2p.descriptor()
      expect(hostArgs).toContain('--enable-kcp-proxy')
      expect(hostArgs).not.toContain('--bind-device')
      if (!descriptor) throw Error('Expected active P2P descriptor')
      expect(descriptor.companionPort).toBe(tlsPort)
      // Let Windows choose the loopback interface for the local EasyTier peer.
      client = spawn(binary, [
        '--machine-id', randomUUID(), '--network-name', descriptor.networkName, '--network-secret', descriptor.networkSecret,
        '--ipv4', '10.126.126.2/24', '--no-tun', '--use-smoltcp', '--no-listener',
        '--bind-device', 'false', '--enable-kcp-proxy',
        '--rpc-portal', '127.0.0.1:' + clientRpc,
        '--peers', 'tcp://127.0.0.1:' + listener,
        '--port-forward', `tcp://127.0.0.1:${httpsForward}/${descriptor.hostIp}:${tlsPort}`,
        `tcp://127.0.0.1:${httpForward}/${descriptor.hostIp}:${httpPort}`,
      ], { windowsHide: true, stdio: 'ignore' })
      clientDone = new Promise(resolve => client!.once('close', () => resolve()))
      await once(client, 'spawn')
      await expect.poll(async () => (await p2p.status()).peerCount, {
        interval: 250, timeout: 8000,
      }).toBe(1)
      expect(await p2p.linkQuality()).toMatchObject({ mode: 'direct', ipv6: false })
      const health = { hostId, pin: tls.sha256, status: 200 }
      await expect.poll(() => pinnedHealth(httpsForward, tls.certPem).catch((error: Error) => error.message), {
        interval: 250, timeout: 12000,
      }).toEqual(health)
      const socket = connect({ host: '127.0.0.1', port: httpForward, signal: AbortSignal.timeout(1000) })
      try { await once(socket, 'connect') } finally { socket.destroy() }
      await expect(fetch(`http://127.0.0.1:${httpForward}${base}/health`, {
        signal: AbortSignal.timeout(1800),
      })).rejects.toThrow()
      expect(await pinnedHealth(httpsForward, tls.certPem)).toEqual(health)
      console.info('EasyTier host PID %d and client PID %d: HTTPS 200 with matching pin; listening HTTP forward blocked',
        host!.pid, client.pid)
    } finally {
      client?.kill()
      try { await clientDone } finally { await app.close() }
    }
    for (const child of [host, client]) {
      expect(child?.pid).toBeTypeOf('number')
      expect(() => process.kill(child!.pid!, 0)).toThrow(/ESRCH/)
    }
    expect((await p2p.status()).running).toBe(false)
    console.info('EasyTier host and client reaped (ESRCH)')
  }, 30000)
