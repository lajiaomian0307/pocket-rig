import type { FastifyInstance } from 'fastify'
import { ApiError } from '../core.js'
import type { Pairing } from '../pairing/index.js'

type Access = 'public' | 'local' | 'device' | 'shared'
declare module 'fastify' {
  interface FastifyContextConfig { access?: Access }
}

const loopback = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1'])
const localHost = /^(?:localhost|127\.0\.0\.1|\[::1\]|\[::ffff:127\.0\.0\.1\])(?::\d+)?$/i

export function installAuth(app: FastifyInstance, pairing: Pairing) {
  app.addHook('onRequest', async (req, reply) => {
    reply.header('Cache-Control', 'no-store')
    const access = req.routeOptions.config?.access
    if (!access) throw new ApiError(404, 'not_found')
    const local = loopback.has(req.raw.socket.remoteAddress ?? '')
    // Prevent arbitrary browser origins and DNS rebinding from acting as the desktop UI.
    const origin = req.headers.origin
    if (origin && (!local || !localHost.test(req.headers.host ?? '') || origin !== 'http://' + req.headers.host)) {
      throw new ApiError(403, 'origin_denied')
    }
    if (access === 'public') return
    if (access !== 'device' && local && localHost.test(req.headers.host ?? '')) return
    if (access === 'local') throw new ApiError(403, 'local_only')
    if (!pairing.authorized(req.headers.authorization)) throw new ApiError(401, 'unauthorized')
  })
}
