import { networkInterfaces } from 'node:os'
import { isIPv4 } from 'node:net'
import Bonjour from 'bonjour-service'
import type { Config } from '../config/index.js'

const virtual = /loopback|virtual|vEthernet|vmware|vbox|WSL|docker|tunnel|^tun|^tap|vpn|hyper-v|wireguard|tailscale|zerotier|hamachi|chatgptsplit|虚拟|回环/i
type Addresses = Record<string, { address: string; family: string; internal: boolean }[] | undefined>
export function lanIPs(interfaces: Addresses = networkInterfaces()) {
  const ips = new Set<string>()
  for (const [name, entries] of Object.entries(interfaces)) {
    if (virtual.test(name)) continue
    for (const { family, internal, address } of entries ?? []) {
      if (family !== 'IPv4' || internal || !isIPv4(address)) continue
      if (/^(10\.|172\.(1[6-9]|2\d|3[01])\.|192\.168\.)/.test(address)) ips.add(address)
    }
  }
  return [...ips]
}

export function serviceInfo(cfg: Config, hostId: string, count: number) {
  return {
    type: 'gameconnector', protocol: 'tcp' as const, port: cfg.port,
    name: cfg.hostName + '-' + hostId.slice(0, 8), host: cfg.hostName + '.local',
    disableIPv6: true,
    txt: { v: '1', hostId, name: cfg.hostName, apolloPort: '47989', pairedCount: String(count) },
  }
}

export function discovery(cfg: Config, hostId: string, ips: () => string[]) {
  let dns: Bonjour | undefined
  let published: Bonjour.Service | undefined
  return {
    publish(count: number) {
      if (!cfg.mdns || cfg.host === '127.0.0.1' || cfg.host === '::1') return
      const usable = ips().filter(ip => cfg.host === '0.0.0.0' || cfg.host === ip)
      published?.stop()
      if (!usable.length) return
      dns ??= new Bonjour({}, () => console.warn('mDNS unavailable'))
      const service = dns.publish(serviceInfo(cfg, hostId, count))
      // Bonjour builds records after probing. Keep its PTR/SRV/TXT records, restrict A to LAN.
      const records = service.records.bind(service)
      service.records = () => records().filter(r => r.type !== 'A' || usable.includes(r.data))
      published = service
    },
    async close() {
      const current = dns
      if (current) await new Promise<void>(resolve =>
        current.unpublishAll(() => current.destroy(resolve)))
    },
  }
}
