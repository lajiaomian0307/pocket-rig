import { spawn, type ChildProcess } from 'node:child_process'
import { createHash, randomUUID } from 'node:crypto'
import { EventEmitter, once } from 'node:events'
import { existsSync, readFileSync, statSync } from 'node:fs'
import { get } from 'node:https'
import { connect, createServer } from 'node:net'
import { join } from 'node:path'
import type { TLSSocket } from 'node:tls'
import { expect, it, vi } from 'vitest'
import { config } from '../src/config/index.js'
import { ajv, root, schema } from '../src/core.js'
import { P2pNetwork } from '../src/network/p2p.js'
import { loadOrCreateTlsIdentity } from '../src/network/tls.js'
import { base, device, fixture, remoteAddress, session, temp } from './fixture.js'

const p2pUrl = base + '/network/p2p'
const tlsPort = 19528
const pin = 'c'.repeat(64)
const defaultPeers = ['udp://161.33.207.13:51010', 'tcp://161.33.207.13:51010']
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
    ? [{ status: 'CONNECTED' }]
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

it('migrates the retired single default on load without changing the room or enabled flag', async () => {
  const { p2p, file, options } = setup()
  await p2p.save({ enabled: false, relayPeers: [legacyPeer] })
  const before = JSON.parse(readFileSync(file, 'utf8'))
  const loaded = new P2pNetwork(options)
  expect(await loaded.status()).toMatchObject({ enabled: false, relayPeers: defaultPeers })
  expect(JSON.parse(readFileSync(file, 'utf8'))).toEqual({ ...before, relayPeers: defaultPeers })
})

it('preserves custom relay lists even when they include the retired default', async () => {
  const { p2p, file, options } = setup()
  const custom = 'udp://relay.example.net:51010'
  for (const relayPeers of [[custom], [legacyPeer, custom]]) {
    await p2p.save({ relayPeers })
    const before = readFileSync(file, 'utf8')
    expect((await new P2pNetwork(options).status()).relayPeers).toEqual(relayPeers)
    expect(readFileSync(file, 'utf8')).toBe(before)
  }
})

it('rejects malformed payloads, invalid port ranges, unsafe characters and private relay literals', () => {
  const { p2p, file } = setup()
  const before = readFileSync(file, 'utf8')
  for (const peer of ['https://good.net:80', 'tcp://good.net:0', 'tcp://good.net:65536',
    'tcp://relay.example:1\n', 'tcp://relay .example:1', 'tcp://u@host:80', 'tcp://host:80/path',
    'tcp://host:80&cmd', 'tcp://127.0.0.1:80', 'tcp://169.254.169.254:80', 'tcp://192.168.0.4:80',
    'tcp://10.0.0.1:80', 'tcp://172.16.0.1:80', 'tcp://localhost:80', 'tcp://2130706433:80',
    'tcp://0x7f000001:80', 'tcp://bad..example:80']) {
    expect(() => p2p.save({ relayPeers: [peer] }), peer).toThrow('invalid_p2p_config')
  }
  for (const change of [{ enabled: 'false' }, { networkSecret: 'x' }, { relayPeers: [] },
    { relayPeers: Array(5).fill('tcp://host:80') }]) expect(() => p2p.save(change)).toThrow('invalid_p2p_config')
  expect(readFileSync(file, 'utf8')).toBe(before)
})

it('verifies host identity on loopback and LAN, confines forwarding and serializes restart and rotation', async () => {
  const { p2p, probe, spawnCore, hostId, options } = setup()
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
      '--proxy-networks', '192.168.1.101/32->10.126.127.1/32', '--tcp-whitelist', '19528', '47984', '47989', '48010',
      '--udp-whitelist', '47998-48000', '48010', '--relay-network-whitelist', descriptor.networkName,
      '--listeners', 'udp://0.0.0.0:0', 'tcp://0.0.0.0:0', '--rpc-portal', '127.0.0.1:19999',
      '--peers', ...defaultPeers,
    ])
    expect(args).not.toContain('19527')
    expect(args).not.toContain('47990')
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
    expect(await p2p.status()).toMatchObject({ relayConnected: true, natType: 'PortRestricted', peerCount: 1 })
  } finally { await p2p.close() }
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
  'forwards pinned HTTPS and blocks plaintext HTTP between two EasyTier cores, then reaps both', async () => {
    const binary = join(root, 'pc-hub/vendor/easytier/easytier-core.exe')
    expect(existsSync(binary)).toBe(true)
    const [httpPort, tlsPort, listener, httpsForward, httpForward, clientRpc] = await localPorts(6) as
      [number, number, number, number, number, number]
    const cfg = { ...config({ NODE_ENV: 'test' }), host: '127.0.0.1', port: httpPort, tlsPort,
      dataDir: temp(), apolloDir: temp() }
    const tls = loadOrCreateTlsIdentity(cfg.dataDir)
    let host: ChildProcess | undefined
    let client: ChildProcess | undefined
    let clientDone: Promise<void> | undefined
    const p2p = new P2pNetwork({
      dataDir: cfg.dataDir, httpPort: cfg.port, hostId: () => readFileSync(join(cfg.dataDir, 'host-id'), 'utf8').trim(),
      tlsPort, tlsCertSha256: tls.sha256, ips: () => [], binary: () => binary,
      spawnCore: (file, args) => {
        // Keep the production mapping and whitelists, and isolate rendezvous to this loopback test.
        const isolated = args.slice(0, args.indexOf('--peers'))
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
      if (!descriptor) throw Error('Expected active P2P descriptor')
      expect(descriptor.companionPort).toBe(tlsPort)
      // Let Windows choose the loopback interface for the local EasyTier peer.
      client = spawn(binary, [
        '--machine-id', randomUUID(), '--network-name', descriptor.networkName, '--network-secret', descriptor.networkSecret,
        '--ipv4', '10.126.126.2/24', '--no-tun', '--use-smoltcp', '--no-listener',
        '--bind-device', 'false',
        '--rpc-portal', '127.0.0.1:' + clientRpc,
        '--peers', 'tcp://127.0.0.1:' + listener,
        '--port-forward', `tcp://127.0.0.1:${httpsForward}/${descriptor.hostIp}:${tlsPort}`,
        `tcp://127.0.0.1:${httpForward}/${descriptor.hostIp}:${httpPort}`,
      ], { windowsHide: true, stdio: 'ignore' })
      clientDone = new Promise(resolve => client!.once('close', () => resolve()))
      await once(client, 'spawn')
      await expect.poll(async () => (await p2p.status()).peerCount, {
        interval: 250, timeout: 5000,
      }).toBe(1)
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
