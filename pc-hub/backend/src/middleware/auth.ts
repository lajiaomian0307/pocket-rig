import type { FastifyInstance, FastifyReply } from 'fastify'
import type { TLSSocket } from 'node:tls'
import { ApiError } from '../core.js'
import type { Pairing } from '../pairing/index.js'

type Access = 'public' | 'local' | 'device' | 'shared'
declare module 'fastify' {
  interface FastifyContextConfig { access?: Access; pairClaim?: boolean }
}

const loopback = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1'])
const localHost = /^(?:localhost|127\.0\.0\.1|\[::1\]|\[::ffff:127\.0\.0\.1\])(?::\d+)?$/i

export class SlidingWindow {
  private readonly attempts = new Map<string, number[]>()

  constructor(private readonly now: () => number, private readonly capacity = 4096,
    private readonly limit = 20, private readonly windowMs = 60_000) {}

  retryAfter(ip: string) {
    const cutoff = this.now() - this.windowMs
    for (const [key, times] of this.attempts) {
      if (times.at(-1)! > cutoff) break
      this.attempts.delete(key)
    }
    const times = this.attempts.get(ip)
    while (times?.length && times[0]! <= cutoff) times.shift()
    if (times && times.length >= this.limit) return Math.ceil((times[0]! - cutoff) / 1000)
    if (!times && this.attempts.size >= this.capacity)
      return Math.ceil((this.attempts.values().next().value!.at(-1)! - cutoff) / 1000)
    return 0
  }

  record(ip: string) {
    const times = this.attempts.get(ip) ?? []
    times.push(this.now())
    this.attempts.delete(ip)
    this.attempts.set(ip, times)
  }
}

function enforceLimit(limiter: SlidingWindow, ip: string, reply: FastifyReply) {
  const delay = limiter.retryAfter(ip)
  if (delay) {
    reply.header('Retry-After', delay)
    throw new ApiError(429, 'too_many_requests')
  }
}

export function installAuth(app: FastifyInstance, pairing: Pairing, now = Date.now) {
  const claims = new SlidingWindow(now)
  const failures = new SlidingWindow(now)
  app.addHook('onRequest', async (req, reply) => {
    reply.header('Cache-Control', 'no-store')
    const access = req.routeOptions.config?.access
    if (!access) throw new ApiError(404, 'not_found')
    const remoteAddress = req.raw.socket.remoteAddress ?? ''
    const ip = remoteAddress.replace(/^::ffff:(?=\d+\.)/i, '')
    const forwarded = Object.keys(req.headers).some(name =>
      name === 'forwarded' || name === 'x-real-ip' || name.startsWith('x-forwarded-'))
    // EasyTier can forward HTTPS from loopback. Only the desktop HTTP listener grants local access.
    const local = !(req.raw.socket as TLSSocket).encrypted &&
      loopback.has(remoteAddress) && !forwarded && localHost.test(req.headers.host ?? '')
    // Prevent arbitrary browser origins and DNS rebinding from acting as the desktop UI.
    const origin = req.headers.origin
    if (origin && (!local || origin !== req.protocol + '://' + req.headers.host)) {
      throw new ApiError(403, 'origin_denied')
    }
    if (access === 'public') {
      if (!local && req.routeOptions.config.pairClaim) {
        enforceLimit(claims, ip, reply)
        claims.record(ip)
      }
      return
    }
    if (access !== 'device' && local) return
    if (access === 'local') throw new ApiError(403, 'local_only')
    if (!local) enforceLimit(failures, ip, reply)
    if (!pairing.authorized(req.headers.authorization)) {
      if (!local) failures.record(ip)
      throw new ApiError(401, 'unauthorized')
    }
  })
}
