import { isIPv4, isIPv6 } from 'node:net'
import { networkInterfaces } from 'node:os'
import { join } from 'node:path'
import { readApolloNetworkMode } from '../apollo/encoding.js'
import type { Config } from '../config/index.js'
import { ajv, ApiError, atomicWrite, readJson } from '../core.js'

export interface Endpoint {
  address: string
  companionPort: number
  apolloPort: number
  scheme: 'http' | 'https'
  kind: 'lan' | 'vpn' | 'remote' | 'ipv6'
}

interface RemoteConfig {
  enabled: boolean
  ipv6DirectEnabled: boolean
  remoteHost: string
  remoteCompanionPort: number
  remoteApolloPort: number
  remoteScheme: Endpoint['scheme']
  updateFeedUrl: string
}

export type Interfaces = Record<string, { address: string; family: string; internal: boolean }[] | undefined>
const vpnAdapter = /tailscale|zero[ -]?tier|wireguard|easy[ -]?tier/i
const virtualAdapter = /loopback|virtual|vethernet|vmware|vbox|wsl|docker|tunnel|^tun|^tap|vpn|hyper-v|hamachi|chatgptsplit|虚拟|环回/i
export const isVirtualAdapter = (name: string) => virtualAdapter.test(name) || vpnAdapter.test(name)
const apolloPort = 47989
const port = { type: 'integer', minimum: 1, maximum: 65535 }
const isConfig = ajv.compile<Partial<RemoteConfig>>({
  type: 'object', additionalProperties: false,
  properties: {
    enabled: { type: 'boolean' }, remoteHost: { type: 'string', maxLength: 253 },
    ipv6DirectEnabled: { type: 'boolean' },
    remoteCompanionPort: port, remoteApolloPort: port, remoteScheme: { enum: ['http', 'https'] },
    updateFeedUrl: { type: 'string', maxLength: 2048 },
  },
})

export const privateIP = (a: number, b: number) => a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168)
const cgnat = (a: number, b: number) => a === 100 && b >= 64 && b <= 127
const usableIP = (a: number, b: number) => a > 0 && a !== 127 && !(a === 169 && b === 254) && a < 224
export const externalIP = (a: number, b: number) => usableIP(a, b) && !privateIP(a, b) && !cgnat(a, b)

export function isProxyBenchmarkIp(ip: string): boolean {
  if (!isIPv4(ip)) return false
  const [a, b] = ip.split('.').map(Number)
  return a === 198 && (b === 18 || b === 19)
}

export function detectProxyTun(interfaces: Interfaces): { detected: boolean; adapter: string | null } {
  for (const [name, entries] of Object.entries(interfaces)) {
    if (entries?.some(row => !row.internal && row.family === 'IPv4' && isProxyBenchmarkIp(row.address)))
      return { detected: true, adapter: name }
  }
  return { detected: false, adapter: null }
}

export function validRemoteHost(host: string) {
  if (host === '') return true
  if (isIPv4(host)) {
    const [a = 0, b = 0, c = 0, d = 0] = host.split('.').map(Number)
    return externalIP(a, b)
      && !(a === 192 && ((b === 0 && ((c === 0 && d !== 9 && d !== 10) || c === 2)) || (b === 88 && c === 99)))
      && !(a === 198 && (b === 18 || b === 19 || (b === 51 && c === 100)))
      && !(a === 203 && b === 0 && c === 113)
  }
  const labels = host.toLowerCase().replace(/\.$/, '').split('.')
  return host.length <= 253 && !/[\s\p{Cc}]/u.test(host) && labels.at(-1) !== 'localhost'
    && !/^(?:\d+|0x[0-9a-f]*)$/.test(labels.at(-1)!)
    && labels.every(label => /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/.test(label))
}

export function validHttpsFeed(value: string) {
  if (value === '') return true
  if (value.length > 2048 || !/^https:\/\/[^/?#@]+(?:[/?#]|$)/i.test(value) || /[\\\s\p{Cc}]/u.test(value)) return false
  try {
    const url = new URL(value)
    return url.protocol === 'https:' && !!url.hostname && !url.username && !url.password
  } catch { return false }
}

export function detectGlobalIpv6Addresses(interfaces: Interfaces): string[] {
  const addresses = new Set<string>()
  for (const [name, entries] of Object.entries(interfaces)) {
    if (isVirtualAdapter(name)) continue
    for (const { address, family, internal } of entries ?? []) {
      if (internal || family !== 'IPv6' || !/^[23][0-9a-f]{3}:/i.test(address) ||
        address.includes('%') || !isIPv6(address)) continue
      addresses.add(address.toLowerCase())
      if (addresses.size === 4) return [...addresses]
    }
  }
  return [...addresses]
}

export function detectEndpoints(interfaces: Interfaces, companionPort: number): Endpoint[] {
  const lan: Endpoint[] = []
  const vpn: Endpoint[] = []
  for (const [name, entries] of Object.entries(interfaces)) {
    const namedVpn = vpnAdapter.test(name)
    for (const { address, family, internal } of entries ?? []) {
      if (family !== 'IPv4' || internal || !isIPv4(address)) continue
      const [a = 0, b = 0] = address.split('.').map(Number)
      if (!usableIP(a, b)) continue
      const target = namedVpn || cgnat(a, b) ? vpn : !virtualAdapter.test(name) && privateIP(a, b) ? lan : undefined
      if (!target) continue
      target.push({ address, companionPort, apolloPort, scheme: 'http', kind: target === lan ? 'lan' : 'vpn' })
    }
  }
  const byAddress = new Map<string, Endpoint>()
  for (const endpoint of [...lan, ...vpn]) {
    if (!byAddress.has(endpoint.address)) byAddress.set(endpoint.address, endpoint)
  }
  return [...byAddress.values()]
}

export class RemoteNetwork {
  private readonly file: string

  constructor(private readonly cfg: Config, private readonly interfaces = networkInterfaces as () => Interfaces,
    private readonly tlsCertSha256?: string, private readonly ipv6Listening = () => true) {
    this.file = join(cfg.dataDir, 'remote-network.json')
  }

  read(): RemoteConfig {
    const saved = readJson(this.file)
    return this.validate(saved === undefined ? {} : saved)
  }

  private validate(value: unknown): RemoteConfig {
    if (!isConfig(value)) throw new ApiError(400, 'invalid_remote_config')
    const config: RemoteConfig = {
      enabled: true, ipv6DirectEnabled: true, remoteHost: '',
      remoteCompanionPort: this.cfg.tlsPort || Math.min(this.cfg.port + 1, 65535),
      remoteApolloPort: apolloPort, remoteScheme: 'https', updateFeedUrl: '', ...value,
    }
    if (!validRemoteHost(config.remoteHost)) throw new ApiError(400, 'invalid_remote_host')
    if (!validHttpsFeed(config.updateFeedUrl)) throw new ApiError(400, 'invalid_update_feed_url')
    return config
  }

  save(value: unknown) {
    const config = this.validate(value)
    if (config.remoteHost && config.remoteScheme !== 'https') throw new ApiError(400, 'remote_https_required')
    atomicWrite(this.file, JSON.stringify(config, null, 2) + '\n')
    return this.status(config)
  }

  endpoints(config = this.read()): Endpoint[] {
    const detected = detectEndpoints(this.interfaces(), this.cfg.port)
      .filter(endpoint => ['0.0.0.0', '::', endpoint.address].includes(this.cfg.host))
    // Legacy plaintext configurations remain editable, but stop advertising them immediately.
    if (!config.enabled || !config.remoteHost || config.remoteScheme !== 'https') return detected.slice(0, 32)
    return [...detected.slice(0, 31), {
      address: config.remoteHost, companionPort: config.remoteCompanionPort, apolloPort: config.remoteApolloPort,
      scheme: config.remoteScheme, kind: 'remote',
    }]
  }

  ipv6Endpoints(config = this.read(), apolloIpv6Enabled = false,
    addresses = detectGlobalIpv6Addresses(this.interfaces())): Endpoint[] {
    if (!config.ipv6DirectEnabled || !apolloIpv6Enabled || this.cfg.tlsPort <= 0 || !this.tlsCertSha256 ||
        !['0.0.0.0', '::'].includes(this.cfg.host) || !this.ipv6Listening()) return []
    return addresses.map(address => ({
      address, companionPort: this.cfg.tlsPort, apolloPort, scheme: 'https', kind: 'ipv6',
    }))
  }

  get tlsInfo() {
    return { tlsPort: this.cfg.tlsPort, ...(this.tlsCertSha256 && { tlsCertSha256: this.tlsCertSha256 }) }
  }

  status(config = this.read()) {
    const { ipv6Enabled, upnpEnabled } = readApolloNetworkMode(this.cfg.apolloDir)
    const ipv6Addresses = detectGlobalIpv6Addresses(this.interfaces())
    return {
      ipv6Addresses, ipv6Endpoints: this.ipv6Endpoints(config, ipv6Enabled, ipv6Addresses),
      apolloIpv6Enabled: ipv6Enabled, apolloUpnpEnabled: upnpEnabled,
      config, endpoints: this.endpoints(config), ...this.tlsInfo, requiredPorts: [
        { protocol: 'TCP', ports: [this.cfg.port, ...(this.cfg.tlsPort ? [this.cfg.tlsPort] : [])], purpose: 'companion' },
        { protocol: 'TCP', ports: [47984, 47989, 47990, 48010], purpose: 'apollo' },
        { protocol: 'UDP', ports: ['47998-48000', 48010], purpose: 'apollo' },
      ],
    }
  }
}
