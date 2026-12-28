import type { FastifyInstance } from 'fastify'
import { existsSync, readdirSync, readFileSync } from 'node:fs'
import { extname, join } from 'node:path'
import { ApiError, root } from './core.js'

const mime: Record<string, string> = {
  '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml',
  '.png': 'image/png', '.webp': 'image/webp', '.woff2': 'font/woff2', '.ico': 'image/x-icon',
}

// Vite's single-page build has a fixed asset inventory. Never turn a URL into a disk path.
export function installUI(app: FastifyInstance, directory = process.env.GC_UI_DIR || join(root, 'pc-hub/frontend/dist')) {
  const index = join(directory, 'index.html')
  if (!existsSync(index)) return
  const files = new Map<string, string>()
  function collect(parent: string, prefix: string) {
    for (const item of readdirSync(parent, { withFileTypes: true })) {
      if (item.name.startsWith('.') || item.isSymbolicLink()) continue
      const disk = join(parent, item.name)
      const url = prefix + item.name
      if (item.isDirectory()) collect(disk, url + '/')
      else if (item.isFile() && Object.hasOwn(mime, extname(item.name))) files.set(url, disk)
    }
  }
  collect(directory, '/')
  app.get('/*', { config: { access: 'local' } }, async (req, reply) => {
    const url = req.url.split('?')[0]!
    if (/^\/api(?:\/|$)/i.test(url) || /%|\\|\.\./.test(url)) throw new ApiError(404, 'not_found')
    const file = files.get(url)
    if (!file && url !== '/index.html' && (extname(url) || url.startsWith('/assets/'))) {
      throw new ApiError(404, 'not_found')
    }
    reply.header('Content-Security-Policy', "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'; object-src 'none'; base-uri 'none'; form-action 'none'")
    reply.header('X-Content-Type-Options', 'nosniff')
    reply.header('Referrer-Policy', 'no-referrer')
    return reply.type(file ? mime[extname(file)]! : 'text/html; charset=utf-8').send(readFileSync(file ?? index))
  })
}
