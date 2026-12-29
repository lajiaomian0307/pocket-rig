import { execFile, spawn, type ChildProcess } from 'node:child_process'
import { createHash, randomBytes } from 'node:crypto'
import { statSync } from 'node:fs'
import { get } from 'node:https'
import { createServer, isIPv4 } from 'node:net'
import { dirname, join, resolve } from 'node:path'
import type { TLSSocket } from 'node:tls'
import { promisify } from 'node:util'
import { ajv, ApiError, atomicWrite, readJson, root } from '../core.js'

const hostIp = '10.126.127.1'
const apolloPort = 47989
const streamTcp = ['47984', String(apolloPort), '48010']
const streamUdp = ['47998-48000', '48010']
const defaultRelayPeers = ['udp://161.33.207.13:51010', 'tcp://161.33.207.13:51010']
const relayPattern = /^(tcp|udp|wss?):\/\/([A-Za-z0-9._-]{1,253}):([0-9]{1,5})$/
const identity = () => ({
  networkName: 'pr-' + randomBytes(12).toString('hex'),
  networkSecret: randomBytes(32).toString('hex'),
})

interface P2pConfig {
  enabled: boolean
  networkName: string
  networkSecret: string
  relayPeers: string[]
}
interface P2pChange { enabled?: boolean; relayPeers?: string[] }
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
export interface P2pStatus {
  enabled: boolean
  running: boolean
  binaryAvailable: boolean
  relayConnected: boolean
  natType: string | null
  peerCount: number
  networkName: string
  relayPeers: string[]
  hostIp: string
  error: string | null
}
export type P2pService = Pick<P2pNetwork, 'start' | 'close' | 'status' | 'save' | 'rotate' | 'descriptor'>

const changeProperties = {
  enabled: { type: 'boolean' },
  relayPeers: { type: 'array', minItems: 1, maxItems: 4, uniqueItems: true,
    items: { type: 'string', minLength: 8, maxLength: 265 } },
}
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

function validRelay(peer: string) {
  const match = relayPattern.exec(peer)
  if (!match || match[0] !== peer || Number(match[3]) < 1 || Number(match[3]) > 65535) return false
  const host = match[2]!.toLowerCase().replace(/\.$/, '')
  if (isIPv4(host)) {
    const [first, second] = host.split('.').map(Number)
    return first !== 0 && first !== 10 && first !== 127 && first! < 224 &&
      !(first === 169 && second === 254) && !(first === 192 && second === 168) &&
      !(first === 172 && second! >= 16 && second! <= 31)
  }
  return host !== 'localhost' && !host.endsWith('.localhost') &&
    !/(?:^|\.)(?:\d+|0x[0-9a-f]+)$/.test(host) &&
    host.split('.').every(label => /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/.test(label))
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
  stopping: boolean
  running: boolean
}
interface Peer {
  ipv4?: string
  nat_type?: unknown
  cost?: unknown
  tunnel_proto?: unknown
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
    this.config = { enabled: options.active !== false, ...identity(), relayPeers: [...defaultRelayPeers] }
    if (options.active === false) return
    try {
      const stored = readJson(this.file)
      if (isConfig(stored) && stored.relayPeers.every(validRelay)) {
        this.config = stored
        if (stored.relayPeers.length === 1 && stored.relayPeers[0] === 'tcp://public.easytier.top:11010') {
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
    if (!isChange(change) || (change.relayPeers && !change.relayPeers.every(validRelay))) {
      throw new ApiError(400, 'invalid_p2p_config')
    }
    if (change.enabled === undefined && change.relayPeers === undefined) return this.status()
    return this.change(() => ({ ...this.config, ...change }))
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
      let target: string | undefined
      for (const ip of new Set(['127.0.0.1', ...this.options.ips().slice(0, 1)])) {
        if (isIPv4(ip) && await probe(ip, tlsPort, hostId, tlsCertSha256)) { target = ip; break }
      }
      if (!target) { this.error = 'p2p_target_unavailable'; return }
      const rpcPort = await (this.options.rpcPort ?? freeRpcPort)()
      if (this.closed) return
      const { networkName, networkSecret, relayPeers } = this.config
      const tcpPorts = [String(tlsPort), ...streamTcp]
      const forwardingAcl = writeForwardingAcl(this.options.dataDir, tcpPorts)
      const args = [
        '--config-file', forwardingAcl,
        '--machine-id', hostId, '--network-name', networkName, '--network-secret', networkSecret,
        '--ipv4', '10.126.126.1/24', '--no-tun', '--use-smoltcp', '--latency-first',
        '--proxy-networks', target + '/32->' + hostIp + '/32',
        '--tcp-whitelist', ...tcpPorts, '--udp-whitelist', ...streamUdp,
        '--relay-network-whitelist', networkName, '--listeners', 'udp://0.0.0.0:0', 'tcp://0.0.0.0:0',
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
    const hasForeignPeer = !!own && peers.some(row => row !== own && (!row.ipv4 || row.ipv4 === '0.0.0.0') &&
      typeof row.tunnel_proto === 'string' && !!row.tunnel_proto && row.tunnel_proto !== '-')
    // EasyTier v2.7.2 can omit the default protobuf enum CONNECTED (0). Require a live relay in that case.
    const relayConnected = Array.isArray(connectors)
      ? connectors.some(row => row?.status === 'CONNECTED' ||
        (row && typeof row === 'object' && 'url' in row && row.status === undefined && hasForeignPeer))
      : hasForeignPeer
    return {
      relayConnected,
      natType: typeof nat === 'string' && /^[a-zA-Z0-9 _-]{1,48}$/.test(nat) ? nat : null,
      peerCount: own ? peers.filter(row => row !== own && typeof row.ipv4 === 'string' &&
        isIPv4(row.ipv4) && row.ipv4 !== '0.0.0.0').length : 0,
    }
  }

  async status(): Promise<P2pStatus> {
    const core = this.core
    let live = {}
    if (core?.running && !core.stopping) {
      core.inspection ??= this.inspect(core).finally(() => { delete core.inspection })
      live = await core.inspection
    }
    const running = !!this.core?.running && !this.core.stopping && !this.closed
    return {
      enabled: this.config.enabled, running, binaryAvailable: !!this.binary(),
      relayConnected: false, natType: null, peerCount: 0,
      ...(running && this.core === core && live),
      networkName: this.config.networkName, relayPeers: [...this.config.relayPeers],
      hostIp, error: this.error,
    }
  }
}
