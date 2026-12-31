import { execFile, spawn, type ChildProcess } from 'node:child_process'
import { createHash, randomBytes } from 'node:crypto'
import { lookup } from 'node:dns/promises'
import { once } from 'node:events'
import { statSync } from 'node:fs'
import { get } from 'node:https'
import { connect, createServer, isIPv4, isIPv6 } from 'node:net'
import { networkInterfaces } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { connect as connectTls, type TLSSocket } from 'node:tls'
import { promisify } from 'node:util'
import { ajv, ApiError, atomicWrite, readJson, root } from '../core.js'
import { detectGlobalIpv6Addresses, detectProxyTun, externalIP, isProxyBenchmarkIp, isVirtualAdapter,
  privateIP, validHttpsFeed, validRemoteHost, type Interfaces } from './remote.js'

const hostIp = '10.126.127.1'
const apolloPort = 47989
const streamTcp = ['47984', String(apolloPort), '48010']
const streamUdp = ['47998-48000', '48010']
const defaultRelayPeers = [
  'udp://161.33.207.13:51010',
  'tcp://225284.xyz:11010',
  'tcp://161.33.207.13:51010',
  'ws://161.33.207.13:51011',
]
const legacyPools = [
  ['tcp://public.easytier.top:11010'],
  ['udp://161.33.207.13:51010', 'tcp://161.33.207.13:51010'],
  ['tcp://161.33.207.13:51010', 'udp://161.33.207.13:51010'],
]
const relayPattern = /^(tcp|udp|wss?):\/\/([A-Za-z0-9.-]{1,253})(?::([0-9]{1,5}))?(\/[A-Za-z0-9._~/-]{0,127})?$/
const identity = () => ({
  networkName: 'pr-' + randomBytes(12).toString('hex'),
  networkSecret: randomBytes(32).toString('hex'),
})

interface P2pConfig {
  enabled: boolean
  networkName: string
  networkSecret: string
  relayPeers: string[]
  kcpProxy?: boolean
  derpMapUrl?: string
}
type P2pChange = Partial<Pick<P2pConfig, 'enabled' | 'relayPeers' | 'kcpProxy' | 'derpMapUrl'>>
type CliCommand = 'peer' | 'connector'
export interface P2pDescriptor {
  provider: 'easytier'
  networkName: string
  networkSecret: string
  hostIp: string
  companionPort: number
  apolloPort: number
  peers: string[]
}
export interface P2pRelayState {
  url: string
  protocol: 'udp' | 'tcp' | 'ws' | 'wss'
  connected: boolean
  latencyMs: number | null
}
export interface P2pLinkQuality {
  mode: 'direct' | 'relay' | 'unknown'
  latencyMs: number | null
  lossPct: number | null
  tunnelProto: string | null
  ipv6: boolean
}
export interface P2pStatus {
  enabled: boolean
  kcpProxy: boolean
  derpMapUrl: string
  running: boolean
  binaryAvailable: boolean
  relayConnected: boolean
  connectedRelayCount: number
  totalRelayCount: number
  relays: P2pRelayState[]
  ipv6Available: boolean
  proxyTunDetected: boolean
  proxyTunAdapter: string | null
  p2pLink: P2pLinkQuality | null
  natType: string | null
  peerCount: number
  networkName: string
  relayPeers: string[]
  hostIp: string
  error: string | null
}
export type P2pService = Pick<P2pNetwork, 'start' | 'close' | 'status' | 'save' | 'rotate' | 'descriptor'> &
  Partial<Pick<P2pNetwork, 'linkQuality' | 'probeRelays'>>

const changeProperties = {
  enabled: { type: 'boolean' },
  kcpProxy: { type: 'boolean' },
  derpMapUrl: { type: 'string', maxLength: 2048 },
  relayPeers: { type: 'array', minItems: 1, maxItems: 8, uniqueItems: true,
    items: { type: 'string', minLength: 6, maxLength: 393 } },
}
const isPool = ajv.compile<string[]>(changeProperties.relayPeers)
const isChange = ajv.compile<P2pChange>({
  type: 'object', additionalProperties: false, properties: changeProperties,
})
const isConfig = ajv.compile<P2pConfig>({
  type: 'object', additionalProperties: false, required: ['enabled', 'networkName', 'networkSecret', 'relayPeers'],
  properties: {
    ...changeProperties,
    networkName: { type: 'string', pattern: '^pr-[a-f0-9]{16,32}$' },
    networkSecret: { type: 'string', pattern: '^[a-f0-9]{64}$' },
  },
})

function validRelayHost(host: string) {
  if (!isIPv4(host)) return !!host && !host.endsWith('.') && validRemoteHost(host)
  // Preserve the relay IP policy, including proxy DNS answers in the 198.18/15 benchmark range.
  const [a = 0, b = 0] = host.split('.').map(Number)
  return externalIP(a, b)
}

export function normalizeRelay(raw: string): string | null {
  const match = relayPattern.exec(raw)
  if (!match || match[0] !== raw) return null
  const protocol = match[1]!
  const host = match[2]!.toLowerCase().replace(/\.$/, '')
  const path = match[4] ?? ''
  if (!validRelayHost(host)) return null
  if ((protocol === 'tcp' || protocol === 'udp') && (!match[3] || path)) return null
  if (path.includes('//') || path.includes('..')) return null
  const port = Number(match[3] ?? (protocol === 'wss' ? 443 : 80))
  if (port < 1 || port > 65535) return null
  // The CLI serializes an empty WebSocket path as "/" and can omit the default port.
  const cleanPath = path.replace(/\/\.(?=\/|$)/g, '')
  return protocol + '://' + host + ':' + port + (cleanPath === '/' ? '' : cleanPath)
}

function normalizePool(raw: unknown): string[] {
  if (!isPool(raw)) throw new ApiError(400, 'invalid_p2p_config')
  const peers = new Set<string>()
  for (const input of raw) {
    const peer = normalizeRelay(input)
    if (!peer || peers.has(peer)) throw new ApiError(400, 'invalid_p2p_config')
    peers.add(peer)
  }
  return [...peers]
}

const globalIpv6 = (ip: string) => /^[23][0-9a-f]{3}:/i.test(ip) && isIPv6(ip)
export function hasGlobalIpv6(interfaces: Interfaces) {
  return detectGlobalIpv6Addresses(interfaces).length > 0
}

export function selectP2pListeners(ips: string[], interfaces: Interfaces, ipv6Available: boolean): string[] {
  const adapters = Object.entries(interfaces).filter(([name]) => !isVirtualAdapter(name))
  const lanIp = ips.find(ip => {
    if (!isIPv4(ip)) return false
    const [a = 0, b = 0] = ip.split('.').map(Number)
    return privateIP(a, b) && adapters.some(([, rows]) =>
      rows?.some(row => !row.internal && row.family === 'IPv4' && row.address === ip))
  })
  if (!lanIp) return ['udp://0.0.0.0:0', 'tcp://0.0.0.0:0']
  return ['udp://' + lanIp + ':0', 'tcp://' + lanIp + ':0',
    ...(ipv6Available ? ['udp://[::]:0', 'tcp://[::]:0'] : [])]
}

function relayProtocol(url: string) {
  return url.slice(0, url.indexOf(':')) as P2pRelayState['protocol']
}

interface ProbeResult { reachable: boolean; proxied: boolean; latencyMs: number | null }
const unreachable: ProbeResult = { reachable: false, proxied: false, latencyMs: null }
async function probeRelay(url: string, signal: AbortSignal): Promise<ProbeResult> {
  const match = relayPattern.exec(url)!
  const hostname = match[2]!
  const port = Number(match[3])
  const answers = await lookup(hostname, { all: true })
  signal.throwIfAborted()
  // Pin the checked address. Never let the socket perform a second, potentially different lookup.
  if (answers.some(({ address }) => isIPv4(address) ? !validRelayHost(address) : !globalIpv6(address)))
    throw new ApiError(400, 'invalid_p2p_config')
  const host = answers[0]?.address
  if (!host) return unreachable
  const tls = match[1] === 'wss'
  const start = performance.now()
  // A same-port TCP handshake is only an estimate for UDP. Sending a datagram alone proves nothing.
  const socket = tls
    ? connectTls({ host, port, rejectUnauthorized: true, ...(isIPv4(hostname) ? {} : { servername: hostname }) })
    : connect({ host, port })
  try {
    const reachable = await once(socket, tls ? 'secureConnect' : 'connect', { signal }).then(() => true, () => false)
    // A TUN may acknowledge the TCP handshake locally, even for a real destination IP.
    const proxied = isProxyBenchmarkIp(host) ||
      (typeof socket.localAddress === 'string' && isProxyBenchmarkIp(socket.localAddress))
    return { reachable, proxied, latencyMs: reachable ? Math.round((performance.now() - start) * 10) / 10 : null }
  } finally { socket.destroy() }
}

function isFile(path: string) {
  return statSync(path, { throwIfNoEntry: false })?.isFile() === true
}
function discoverBinary() {
  const paths = [process.env.GC_EASYTIER_BIN, join(root, 'pc-hub/vendor/easytier/easytier-core.exe'),
    join(root, 'vendor/easytier/easytier-core.exe')]
  const file = paths.find(path => path && isFile(path))
  return file && resolve(file)
}

function probeHost(ip: string, port: number, hostId: string, pin: string): Promise<boolean> {
  return new Promise(resolve => {
    const req = get({ hostname: ip, port, path: '/api/v1/health', rejectUnauthorized: false,
      agent: false, signal: AbortSignal.timeout(700) }, response => {
      const cert = (response.socket as TLSSocket).getPeerCertificate().raw
      if (response.statusCode !== 200 || !cert || createHash('sha256').update(cert).digest('hex') !== pin) {
        response.destroy()
        resolve(false)
        return
      }
      let data = ''
      response.setEncoding('utf8').on('data', chunk => {
        data += chunk
        if (data.length > 4096) { response.destroy(); resolve(false) }
      }).on('error', () => resolve(false)).on('aborted', () => resolve(false)).on('end', () => {
        try { resolve(JSON.parse(data).hostId === hostId) } catch { resolve(false) }
      })
    })
    req.on('error', () => resolve(false))
  })
}

async function freeRpcPort() {
  const socket = createServer()
  return new Promise<number>((resolve, reject) => {
    socket.once('error', reject).listen(0, '127.0.0.1', () => {
      const address = socket.address()
      socket.close(error => error || !address || typeof address === 'string'
        ? reject(Error('p2p_rpc_unavailable')) : resolve(address.port))
    })
  })
}

interface Options {
  dataDir: string
  hostId: () => string
  httpPort: number
  tlsPort: number
  tlsCertSha256?: string
  ips: () => string[]
  active?: boolean
  binary?: () => string | undefined
  probe?: typeof probeHost
  probeRelay?: typeof probeRelay
  interfaces?: () => Interfaces
  rpcPort?: () => Promise<number>
  spawnCore?: (file: string, args: string[]) => ChildProcess
  inspect?: (file: string, port: number, command: CliCommand) => Promise<unknown>
}
interface Core {
  process: ChildProcess
  done: Promise<void>
  file: string
  rpcPort: number
  inspection?: Promise<Partial<P2pStatus>>
  cached?: { result: Partial<P2pStatus>; expires: number }
  stopping: boolean
  running: boolean
}
interface Peer {
  ipv4?: string
  nat_type?: unknown
  cost?: unknown
  tunnel_proto?: unknown
  lat_ms?: unknown
  loss_rate?: unknown
}
function metric(value: unknown): number | null {
  if (typeof value === 'string' && /^\d+(?:\.\d+)?$/.test(value)) value = Number(value)
  return typeof value === 'number' && Number.isFinite(value) && value >= 0 ? value : null
}
function latency(row: Peer) {
  const ms = metric(row.lat_ms)
  return ms === null ? null : Number(ms.toFixed(1))
}
function parseLink(row: Peer): P2pLinkQuality {
  const loss = metric(typeof row.loss_rate === 'string' ? row.loss_rate.replace(/%$/, '') : row.loss_rate)
  const tunnelProto = typeof row.tunnel_proto === 'string' && /^[a-z0-9,_-]{1,24}$/.test(row.tunnel_proto) &&
    row.tunnel_proto !== '-' ? row.tunnel_proto : null
  return {
    mode: row.cost === 'p2p' ? 'direct' : typeof row.cost === 'string' && /^relay\b/i.test(row.cost) ? 'relay' : 'unknown',
    latencyMs: latency(row), lossPct: loss !== null && loss <= 100 ? loss : null,
    tunnelProto, ipv6: tunnelProto?.includes('6') ?? false,
  }
}

function relayStates(urls: string[], connected: Set<string>, foreign: Peer[]): P2pRelayState[] {
  // The CLI aggregates transports by peer, without a connector ID. Match a combined
  // "tcp,udp,ws" row to its host before attributing a separate TCP-only peer's RTT.
  const transports = new Map<string, Set<string>>()
  for (const url of urls) {
    if (!connected.has(url)) continue
    const host = relayPattern.exec(url)![2]!
    if (!transports.has(host)) transports.set(host, new Set())
    transports.get(host)!.add(relayProtocol(url))
  }
  const candidates = foreign.map(row => ({
    protocols: new Set(String(row.tunnel_proto).split(',').map(name => name.replace(/6$/, ''))),
    latencyMs: latency(row),
  }))
  return urls.map(url => {
    const protocol = relayProtocol(url)
    const state = { url, protocol, connected: connected.has(url), latencyMs: null }
    if (!state.connected) return state
    const group = transports.get(relayPattern.exec(url)![2]!)!
    const matches = candidates.filter(peer => peer.protocols.has(protocol))
    const exact = matches.filter(peer => peer.protocols.size === group.size && [...group].every(p => peer.protocols.has(p)))
    const peer = matches.length === 1 ? matches[0] : exact.length === 1 ? exact[0] : undefined
    return { ...state, latencyMs: peer?.latencyMs ?? null }
  })
}

const exec = promisify(execFile)
async function inspectCore(file: string, port: number, command: CliCommand): Promise<unknown> {
  if (!isFile(file)) return
  const { stdout } = await exec(file, ['-p', '127.0.0.1:' + port, '-o', 'json', command],
    { windowsHide: true, timeout: 1200, maxBuffer: 256 * 1024 })
  return JSON.parse(stdout)
}

function writeForwardingAcl(dataDir: string, tcpPorts: string[]) {
  const file = join(dataDir, 'p2p-forwarding.toml')
  // EasyTier's port whitelist does not cover every subnet-proxy path. Apply the same limits to Forward.
  atomicWrite(file, [
    '[[acl.acl_v1.chains]]',
    'name = "pocketrig_forwarding"',
    'chain_type = 3', // Forward
    'enabled = true',
    'default_action = 2', // Drop
    '',
    '[[acl.acl_v1.chains.rules]]',
    'name = "allow_tcp"',
    'enabled = true',
    'protocol = 1', // TCP
    'action = 1', // Allow
    'ports = ' + JSON.stringify(tcpPorts),
    '',
    '[[acl.acl_v1.chains.rules]]',
    'name = "allow_udp"',
    'enabled = true',
    'protocol = 2', // UDP
    'action = 1',
    'ports = ' + JSON.stringify(streamUdp),
    '',
  ].join('\n'))
  return file
}

export class P2pNetwork {
  private readonly file: string
  private config: P2pConfig
  private error: string | null = null
  private core?: Core
  private queue: Promise<unknown> = Promise.resolve()
  private ready = false
  private closed = false

  constructor(private readonly options: Options) {
    this.file = join(options.dataDir, 'p2p.json')
    this.config = { enabled: options.active !== false, ...identity(), relayPeers: [...defaultRelayPeers],
      kcpProxy: true, derpMapUrl: '' }
    if (options.active === false) return
    try {
      const stored = readJson(this.file)
      if (isConfig(stored) && validHttpsFeed(stored.derpMapUrl ?? '')) {
        this.config = { ...stored, relayPeers: normalizePool(stored.relayPeers) }
        if (legacyPools.some(pool => pool.length === stored.relayPeers.length &&
          pool.every((peer, i) => peer === stored.relayPeers[i]))) {
          this.config.relayPeers = [...defaultRelayPeers]
          this.write(this.config)
        }
      } else if (stored === undefined) this.write(this.config)
      else throw Error('Invalid P2P configuration')
    } catch {
      this.config.enabled = false
      this.error = 'p2p_config_unavailable'
    }
  }

  private write(config: P2pConfig) {
    atomicWrite(this.file, JSON.stringify(config, null, 2) + '\n')
  }

  private binary() {
    try { return (this.options.binary ?? discoverBinary)() } catch { return undefined }
  }

  private interfaces(): Interfaces {
    try { return (this.options.interfaces ?? networkInterfaces)() } catch { return {} }
  }

  private enqueue<T>(task: () => Promise<T>) {
    const pending = this.queue.then(task)
    this.queue = pending.catch(() => undefined)
    return pending
  }

  start() {
    return this.enqueue(async () => {
      this.ready = true
      await this.startCore()
    })
  }

  save(change: unknown) {
    if (!isChange(change) || !validHttpsFeed(change.derpMapUrl ?? '')) throw new ApiError(400, 'invalid_p2p_config')
    if (!Object.keys(change).length) return this.status()
    const patch = change.relayPeers ? { ...change, relayPeers: normalizePool(change.relayPeers) } : change
    return this.change(() => ({ ...this.config, ...patch }))
  }

  async probeRelays(rawPeers: unknown = this.config.relayPeers) {
    const peers = normalizePool(rawPeers)
    const signal = AbortSignal.timeout(2500)
    const timeout = new Promise<ProbeResult>(resolve => {
      signal.addEventListener('abort', () => resolve(unreachable), { once: true })
    })
    const probe = this.options.probeRelay ?? probeRelay
    const results = await Promise.all(peers.map(async url => {
      let result = unreachable
      try {
        result = await Promise.race([probe(url, signal), timeout])
      } catch (error) {
        if (error instanceof ApiError) throw error
      }
      return { url, protocol: relayProtocol(url), reachable: result.reachable, proxied: result.proxied,
        latencyMs: result.reachable ? metric(result.latencyMs) : null }
    }))
    results.sort((a, b) => Number(b.reachable) - Number(a.reachable) ||
      Number(a.proxied) - Number(b.proxied) ||
      (a.latencyMs ?? Infinity) - (b.latencyMs ?? Infinity))
    return { results, recommendedPeers: results.map(row => row.url) }
  }

  rotate() {
    return this.change(() => ({ ...this.config, ...identity() }))
  }

  private change(next: () => P2pConfig) {
    return this.enqueue(async () => {
      if (this.closed || this.options.active === false) throw new ApiError(503, 'p2p_unavailable')
      const config = next()
      try { this.write(config) } catch { throw new ApiError(500, 'p2p_config_unavailable') }
      await this.stopCore()
      this.config = config
      this.error = null
      await this.startCore()
      return this.status()
    })
  }

  close() {
    this.closed = true
    return this.enqueue(() => this.stopCore())
  }

  private async stopCore() {
    const core = this.core
    if (!core) return
    core.stopping = true
    const timer = setTimeout(() => core.process.kill('SIGKILL'), 1500)
    try {
      core.process.kill('SIGTERM')
      await core.done
      await core.inspection
    } finally { clearTimeout(timer) }
  }

  private async startCore() {
    if (!this.ready || this.closed || this.core || !this.config.enabled || this.options.active === false) return
    const file = this.binary()
    if (!file) return
    const { tlsPort, tlsCertSha256, httpPort } = this.options
    if (!tlsCertSha256 || tlsPort < 1 || [19527, 47990, httpPort].includes(tlsPort) ||
      streamTcp.includes(String(httpPort))) {
      this.error = 'p2p_tls_unavailable'
      return
    }
    try {
      const hostId = this.options.hostId()
      const probe = this.options.probe ?? probeHost
      const ips = this.options.ips()
      let target: string | undefined
      for (const ip of new Set(['127.0.0.1', ...ips.slice(0, 1)])) {
        if (isIPv4(ip) && await probe(ip, tlsPort, hostId, tlsCertSha256)) { target = ip; break }
      }
      if (!target) { this.error = 'p2p_target_unavailable'; return }
      const rpcPort = await (this.options.rpcPort ?? freeRpcPort)()
      if (this.closed) return
      const { networkName, networkSecret, relayPeers } = this.config
      const tcpPorts = [String(tlsPort), ...streamTcp]
      const forwardingAcl = writeForwardingAcl(this.options.dataDir, tcpPorts)
      const interfaces = this.interfaces()
      const listeners = selectP2pListeners(ips, interfaces, hasGlobalIpv6(interfaces))
      const args = [
        '--config-file', forwardingAcl,
        '--machine-id', hostId, '--network-name', networkName, '--network-secret', networkSecret,
        '--ipv4', '10.126.126.1/24', '--no-tun', '--use-smoltcp', '--latency-first',
        '--multi-thread', '--multi-thread-count', '4',
        '--default-protocol', 'udp', '--need-p2p',
        ...(listeners[0] === 'udp://0.0.0.0:0' ? [] : ['--bind-device', 'true']),
        ...(this.config.kcpProxy !== false ? ['--enable-kcp-proxy'] : []),
        ...(this.config.derpMapUrl ? ['--derp-map', this.config.derpMapUrl] : []),
        '--proxy-networks', target + '/32->' + hostIp + '/32',
        '--tcp-whitelist', ...tcpPorts, '--udp-whitelist', ...streamUdp,
        '--relay-network-whitelist', networkName, '--listeners', ...listeners,
        '--rpc-portal', '127.0.0.1:' + rpcPort, '--peers', ...relayPeers,
      ]
      const process = this.options.spawnCore?.(file, args) ?? spawn(file, args, { windowsHide: true, stdio: 'ignore' })
      const done = new Promise<void>(resolve => process.once('close', () => resolve()))
      const core: Core = { process, done, file, rpcPort, stopping: false, running: false }
      this.core = core
      this.error = null
      process.on('error', () => { this.error = 'p2p_start_failed' })
      process.once('exit', () => {
        core.running = false
        if (!core.stopping) this.error = 'p2p_core_exited'
      })
      void done.then(() => { if (this.core === core) delete this.core })
      await new Promise<void>(resolve => {
        process.once('spawn', () => { core.running = true; resolve() })
        process.once('error', () => resolve())
      })
    } catch {
      this.error = 'p2p_start_failed'
    }
  }

  descriptor(): P2pDescriptor | undefined {
    if (!this.config.enabled || !this.core?.running || this.core.stopping || this.closed ||
      !this.options.tlsCertSha256) return
    const { networkName, networkSecret, relayPeers } = this.config
    return { provider: 'easytier', networkName, networkSecret, hostIp, companionPort: this.options.tlsPort,
      apolloPort, peers: [...relayPeers] }
  }

  private async inspect(core: Core): Promise<Partial<P2pStatus>> {
    const file = join(dirname(core.file), 'easytier-cli.exe')
    const query = async (command: CliCommand) => (this.options.inspect ?? inspectCore)(file, core.rpcPort, command)
    const [peerResult, connectorResult] = await Promise.allSettled([query('peer'), query('connector')])
    const rows = peerResult.status === 'fulfilled' ? peerResult.value : undefined
    const peers: Peer[] = Array.isArray(rows) ? rows.filter(row => !!row && typeof row === 'object') : []
    const own = peers.find(row => row.cost === 'Local' && row.ipv4 === '10.126.126.1')
    const nat = own?.nat_type
    const connectors = connectorResult.status === 'fulfilled' ? connectorResult.value : undefined
    const foreign = peers.filter(row => row !== own && (!row.ipv4 || row.ipv4 === '0.0.0.0') &&
      typeof row.tunnel_proto === 'string' && !!row.tunnel_proto && row.tunnel_proto !== '-')
    // EasyTier v2.7.2 can omit the default protobuf enum CONNECTED (0). Require a live relay in that case.
    const connected = new Set<string>()
    if (Array.isArray(connectors)) {
      for (const row of connectors) {
        const raw = row?.url?.url ?? row?.url
        if (typeof raw !== 'string' || !(row.status === 'CONNECTED' ||
          (row.status === undefined && foreign.length))) continue
        const url = normalizeRelay(raw)
        if (url) connected.add(url)
      }
    }
    const relays = relayStates(this.config.relayPeers, connected, foreign)
    const connectedRelayCount = relays.filter(row => row.connected).length
    const clients = peers.filter(row => row !== own && typeof row.ipv4 === 'string' &&
      isIPv4(row.ipv4) && row.ipv4 !== '0.0.0.0')
    const room = clients.filter(row => row.ipv4!.startsWith('10.126.126.'))
    const client = (room.length ? room : clients).sort((a, b) =>
      (latency(a) ?? Infinity) - (latency(b) ?? Infinity))[0]
    return {
      relays, connectedRelayCount,
      relayConnected: connectedRelayCount > 0 || (!Array.isArray(connectors) && foreign.length > 0),
      natType: typeof nat === 'string' && /^[a-zA-Z0-9 _-]{1,48}$/.test(nat) ? nat : null,
      peerCount: clients.length, p2pLink: client ? parseLink(client) : null,
    }
  }

  private async live(): Promise<Partial<P2pStatus>> {
    const core = this.core
    if (!core?.running || core.stopping || this.closed) return {}
    if (core.cached && Date.now() < core.cached.expires) return core.cached.result
    core.inspection ??= this.inspect(core).then(result => {
      core.cached = { result, expires: Date.now() + 2500 }
      return result
    }).finally(() => { delete core.inspection })
    const result = await core.inspection
    return this.core === core && core.running && !core.stopping && !this.closed ? result : {}
  }

  async linkQuality(): Promise<P2pLinkQuality | null> {
    return (await this.live()).p2pLink ?? null
  }

  async status(): Promise<P2pStatus> {
    const core = this.core
    const live = await this.live()
    const running = !!this.core?.running && !this.core.stopping && !this.closed
    const interfaces = this.interfaces()
    const ipv6Available = hasGlobalIpv6(interfaces)
    const proxyTun = detectProxyTun(interfaces)
    return {
      enabled: this.config.enabled, running, binaryAvailable: !!this.binary(),
      kcpProxy: this.config.kcpProxy !== false, derpMapUrl: this.config.derpMapUrl ?? '',
      relayConnected: false, natType: null, peerCount: 0,
      connectedRelayCount: 0, totalRelayCount: this.config.relayPeers.length, ipv6Available, p2pLink: null,
      proxyTunDetected: proxyTun.detected, proxyTunAdapter: proxyTun.adapter,
      relays: this.config.relayPeers.map(url => ({ url, protocol: relayProtocol(url), connected: false, latencyMs: null })),
      ...(running && this.core === core && live),
      networkName: this.config.networkName, relayPeers: [...this.config.relayPeers],
      hostIp, error: this.error,
    }
  }
}
