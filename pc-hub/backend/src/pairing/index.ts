import { createHash, randomBytes, randomUUID } from 'node:crypto'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import type { Config } from '../config/index.js'
import { ajv, ApiError, atomicWrite, schema, Table } from '../core.js'
import type { P2pDescriptor } from '../network/p2p.js'
import type { Endpoint } from '../network/remote.js'

export interface Claim { pairToken: string; deviceId: string; deviceName: string; model: string }
interface Device extends Omit<Claim, 'pairToken'> { pairedAt: number; tokenHash: string }

const digest = (token: string) => createHash('sha256').update(token).digest('hex')
const token = () => randomBytes(32).toString('hex')
const isQR = ajv.compile(schema('pair-qr'))
const validHash = /^[a-f0-9]{64}$/

export class Pairing {
  readonly hostId: string
  private readonly devices: Table<Device>
  private sessions: Array<{ hash: string; expiresAt: number; ips: string[]; endpoints: Endpoint[] }> = []

  constructor(private cfg: Config, private now: () => number, private endpoints: () => Endpoint[],
    private readonly tlsInfo: { tlsPort: number; tlsCertSha256?: string },
    private readonly p2p?: () => P2pDescriptor | undefined) {
    const path = join(cfg.dataDir, 'host-id')
    if (!existsSync(path)) atomicWrite(path, randomUUID())
    this.hostId = readFileSync(path, 'utf8').trim()
    this.devices = new Table<Device>(join(cfg.dataDir, 'devices.json'), d =>
      !!d && typeof d.deviceId === 'string' && validHash.test(d.tokenHash) && Number.isInteger(d.pairedAt))
  }

  private pruneSessions() {
    const now = this.now()
    this.sessions = this.sessions.filter(session => now < session.expiresAt)
  }

  create() {
    const endpoints = this.endpoints()
    const ips = endpoints.filter(endpoint => endpoint.kind !== 'remote').map(endpoint => endpoint.address)
    const legacy = {
      v: 1, hostId: this.hostId, hostName: this.cfg.hostName,
      companionPort: this.cfg.port, apolloHttpPort: 47989, pairToken: token(), expiresAt: this.now() + 120_000,
    }
    const p2p = this.tlsInfo.tlsCertSha256 ? this.p2p?.() : undefined
    const qr = {
      ...legacy, ips: [...ips], endpoints: [...endpoints],
      ...(this.tlsInfo.tlsCertSha256 && { tlsCertSha256: this.tlsInfo.tlsCertSha256 }),
      ...(p2p && { p2p }),
    }
    if (!isQR(qr)) throw new Error('Invalid QR')
    const encoded = (value: object) => 'gc://pair?d=' + Buffer.from(JSON.stringify(value)).toString('base64url')
    let uri = encoded(qr)
    // The QR encoder supports 2953 bytes at level L. Keep the configured remote endpoint
    // and the preferred local addresses in the QR, with the full list available on claim.
    while (uri.length > 2953 && qr.ips.length) {
      const removed = qr.ips.pop()
      qr.endpoints = qr.endpoints.filter(endpoint => endpoint.address !== removed || endpoint.kind === 'remote')
      uri = encoded(qr)
    }
    // Eight long WSS paths can exceed a QR even with no LAN addresses. Keep a usable
    // rendezvous prefix here. An authorized claim still returns the entire configured pool.
    while (uri.length > 2953 && qr.p2p && qr.p2p.peers.length > 1) {
      qr.p2p = { ...qr.p2p, peers: qr.p2p.peers.slice(0, -1) }
      uri = encoded(qr)
    }
    if (uri.length > 2953 && qr.p2p) {
      delete qr.p2p
      uri = encoded(qr)
    }
    if (uri.length > 2953) throw new ApiError(400, 'pair_qr_too_large')
    this.pruneSessions()
    this.sessions.push({ hash: digest(qr.pairToken), expiresAt: qr.expiresAt, ips, endpoints })
    if (this.sessions.length > 5) this.sessions.shift()
    const lan = endpoints.filter(endpoint => endpoint.kind === 'lan').map(endpoint => endpoint.address)
    return { qr, uri, legacyUri: lan.length ? encoded({ ...legacy, ips: lan }) : null, ...this.tlsInfo }
  }

  claim({ pairToken, deviceId, deviceName, model }: Claim) {
    this.pruneSessions()
    const hash = digest(pairToken)
    const index = this.sessions.findIndex(session => session.hash === hash)
    const current = this.sessions[index]
    if (!current) throw new ApiError(401, 'invalid_pair_token')
    this.sessions.splice(index, 1)
    const deviceToken = token()
    const rows = this.devices.read().filter(d => d.deviceId !== deviceId)
    rows.push({ deviceId, deviceName, model, pairedAt: this.now(), tokenHash: digest(deviceToken) })
    this.devices.write(rows)
    const p2p = this.tlsInfo.tlsCertSha256 ? this.p2p?.() : undefined
    return {
      deviceToken,
      hostInfo: {
        hostId: this.hostId, hostName: this.cfg.hostName, ips: current.ips,
        endpoints: current.endpoints, companionPort: this.cfg.port, ...this.tlsInfo,
        ...(p2p && { p2p }),
      },
      apolloHost: { ips: current.ips, endpoints: current.endpoints, apolloHttpPort: 47989 },
    }
  }

  list() {
    return this.devices.read().map(({ deviceId, deviceName, model, pairedAt }) =>
      ({ deviceId, deviceName, model, pairedAt }))
  }

  invalidateSession() {
    this.sessions = []
  }

  revoke(id: string) {
    const rows = this.devices.read()
    const next = rows.filter(d => d.deviceId !== id)
    if (rows.length === next.length) throw new ApiError(404, 'unknown_device')
    this.devices.write(next)
  }

  authorized(header?: string) {
    const value = /^Bearer ([a-f0-9]{64})$/.exec(header ?? '')?.[1]
    if (!value) return false
    const hash = digest(value)
    return this.devices.read().some(d => d.tokenHash === hash)
  }
}
