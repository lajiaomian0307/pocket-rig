import { get } from 'node:http'
import { request } from 'node:https'
import { join } from 'node:path'
import sax from 'sax'
import { powershell } from '../core.js'

export interface ApolloCredentials {
  username: string
  password: string
}

export interface ApolloClient {
  pin(pin: string, deviceName: string): Promise<boolean>
  isStreamBusy?(): Promise<boolean | null>
  verify?(credentials?: ApolloCredentials): Promise<boolean>
  quit?(): Promise<boolean>
  restart?(): Promise<boolean>
  closeApp?(): Promise<boolean>
}

export interface ApolloResult {
  status: boolean
  cookie?: string
  expired?: boolean
}

export type ApolloPath = '/api/login' | '/api/pin' | '/api/restart' | '/api/quit' | '/api/apps/close'
export type Post = (path: ApolloPath, data: object, cookie?: string) => Promise<ApolloResult>
type GetClients = (cookie: string) => Promise<{ statusCode: number; body: string }>
export type Probe = () => Promise<boolean>
export type Sleep = (ms: number) => Promise<void>

const RESTART_POLL_INTERVAL_MS = 400
const RESTART_MAX_ATTEMPTS = 20 // 20 * 400ms = 8000ms max wait

export function isRestartDisconnect(err: unknown): boolean {
  if (!err || typeof err !== 'object') return false
  const code = (err as NodeJS.ErrnoException).code
  if (code && ['ECONNRESET', 'EPIPE', 'ECONNABORTED', 'UND_ERR_SOCKET'].includes(code)) return true
  const message = (err as Error).message ?? ''
  return /socket hang up|econnreset|premature close|socket closed|aborted/i.test(message)
}

const postLocal: Post = (path, data, cookie) => new Promise((resolve, reject) => {
  const body = JSON.stringify(data)
  const req = request({
    hostname: '127.0.0.1', port: 47990, method: 'POST', path,
    // Fixed loopback address, no redirects, no shared agent or process-wide TLS changes.
    agent: false, rejectUnauthorized: false, signal: AbortSignal.timeout(5000),
    headers: {
      'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body),
      ...(cookie ? { Cookie: cookie } : {}),
    },
  }, res => {
    res.on('error', reject)
    let raw = ''
    res.setEncoding('utf8')
    res.on('data', part => {
      raw += part
      if (raw.length > 65536) res.destroy(new Error('Oversized response'))
    })
    res.on('end', () => {
      if (res.statusCode !== 200) return resolve({
        status: false, expired: res.statusCode === 401 || res.statusCode === 403,
      })
      const auth = res.headers['set-cookie']?.find(c => c.startsWith('auth='))?.split(';')[0]
      if (path === '/api/login' && auth) return resolve({ status: true, cookie: auth })
      if (path === '/api/restart' || path === '/api/quit') return resolve({ status: true })
      try {
        const parsed = JSON.parse(raw) as { status?: unknown }
        resolve({ status: parsed.status === true || parsed.status === 'true' })
      } catch {
        resolve({ status: false })
      }
    })
  })
  req.on('error', reject)
  req.end(body)
})

const getClientsLocal: GetClients = cookie => new Promise((resolve, reject) => {
  const req = request({
    hostname: '127.0.0.1', port: 47990, method: 'GET', path: '/api/clients/list',
    agent: false, rejectUnauthorized: false, signal: AbortSignal.timeout(3000),
    headers: { Cookie: cookie },
  }, res => {
    res.on('error', reject)
    const chunks: Buffer[] = []
    let size = 0
    res.on('data', (chunk: Buffer) => {
      size += chunk.length
      if (size > 65536) return res.destroy(new Error('Oversized response'))
      chunks.push(chunk)
    })
    res.on('end', () => {
      try {
        const body = new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks))
        resolve({ statusCode: res.statusCode ?? 0, body })
      } catch (error) { reject(error) }
    })
  })
  req.on('error', reject)
  req.end()
})

export const probeLocal: Probe = () => new Promise(resolve => {
  const req = request({
    hostname: '127.0.0.1', port: 47990, method: 'GET', path: '/',
    agent: false, rejectUnauthorized: false, signal: AbortSignal.timeout(1000),
  }, res => {
    res.resume()
    const code = res.statusCode ?? 0
    resolve(code >= 200 && code < 500)
  })
  req.on('error', () => resolve(false))
  req.end()
})

function streamBusy(xml: string): boolean | null {
  // Do not recover truncated, duplicate or nested fields as an absent currentgame.
  const parser = sax.parser(true)
  const fields = new Map<string, string>()
  let depth = 0
  let roots = 0
  let key: string | undefined
  function invalid(): never { throw Error('Invalid Apollo serverinfo') }
  parser.onerror = parser.ondoctype = parser.onsgmldeclaration = invalid
  parser.onopentag = ({ name, attributes }) => {
    depth++
    if (depth === 1 && (++roots !== 1 || name !== 'root' ||
      (attributes.status_code !== undefined && attributes.status_code !== '200'))) invalid()
    if (key) invalid()
    if (name === 'state' || name === 'currentgame') {
      if (depth !== 2 || fields.has(name)) invalid()
      key = name
      fields.set(key, '')
    }
  }
  parser.ontext = parser.oncdata = text => {
    if (depth <= 1 && text.trim()) invalid()
    if (key) fields.set(key, fields.get(key)! + text)
  }
  parser.onclosetag = () => { key = undefined; depth-- }
  parser.write(xml).close()
  const state = fields.get('state')?.trim()
  const game = fields.get('currentgame')?.trim()
  if (state === 'SUNSHINE_SERVER_BUSY' || (game && /^\d+$/.test(game) && Number(game) > 0)) return true
  if (state === 'SUNSHINE_SERVER_FREE' && (game === '0' || game === undefined)) return false
  return null
}

export function probeStreamBusy(port = 47989): Promise<boolean | null> {
  return new Promise<boolean | null>(resolve => {
    const req = get({
      hostname: '127.0.0.1', port, path: '/serverinfo', agent: false, signal: AbortSignal.timeout(1200),
    }, res => {
      res.on('error', () => resolve(null))
      if (res.statusCode !== 200) {
        res.destroy()
        return resolve(null)
      }
      const chunks: Buffer[] = []
      let size = 0
      res.on('data', (chunk: Buffer) => {
        size += chunk.length
        if (size > 65536) {
          res.destroy()
          return resolve(null)
        }
        chunks.push(chunk)
      })
      res.on('end', () => {
        try { resolve(streamBusy(new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks)))) }
        catch { resolve(null) }
      })
    })
    req.on('error', () => resolve(null))
  }).catch(() => null)
}

const defaultSleep: Sleep = ms => new Promise(resolve => setTimeout(resolve, ms))

export function apolloClient(
  dir: string,
  post: Post = postLocal,
  load: () => Promise<ApolloCredentials> = async () => {
    const raw = await powershell('windows-bridge.ps1', { GC_INPUT_FILE: join(dir, 'apollo.dpapi') }, ['credential'])
    return JSON.parse(raw) as ApolloCredentials
  },
  probe: Probe = probeLocal,
  sleep: Sleep = defaultSleep,
  getClients: GetClients = getClientsLocal,
): Required<ApolloClient> {
  let session: string | undefined

  async function login(credentials?: ApolloCredentials): Promise<boolean> {
    session = undefined
    const auth = credentials ?? await load()
    if (typeof auth?.username !== 'string' || !auth.username || typeof auth.password !== 'string' || !auth.password)
      return false
    const res = await post('/api/login', auth)
    if (!res.status || !res.cookie) return false
    session = res.cookie
    return true
  }

  async function postAuthenticated(path: '/api/pin' | '/api/apps/close', payload: object): Promise<boolean> {
    if (session) {
      const result = await post(path, payload, session)
      if (!result.expired) return result.status
      session = undefined
    }
    if (!await login()) return false
    return (await post(path, payload, session)).status
  }

  async function getAuthenticatedClients() {
    for (let attempt = 0; attempt < 2; attempt++) {
      if (!session && !await login()) return null
      if (!session) return null
      const cookie = session
      const { statusCode, body } = await getClients(cookie)
      if (statusCode !== 401 && statusCode !== 403) return statusCode === 200 ? body : null
      if (session === cookie) session = undefined
    }
    return null
  }

  async function triggerRestartOnce(cookie: string): Promise<{ triggered: boolean; expired: boolean }> {
    try {
      const res = await post('/api/restart', {}, cookie)
      return { triggered: res.status, expired: Boolean(res.expired) }
    } catch (err) {
      if (isRestartDisconnect(err)) return { triggered: true, expired: false }
      throw err
    }
  }

  return {
    async isStreamBusy() {
      try {
        const body = await getAuthenticatedClients()
        if (!body) return null
        const data = JSON.parse(body) as { status?: unknown; named_certs?: unknown }
        if (!data || typeof data !== 'object' || (data.status !== true && data.status !== 'true') ||
          !Array.isArray(data.named_certs)) return null
        if (data.named_certs.some(client => client?.connected === true)) return true
        if (data.named_certs.some(client => !client || typeof client !== 'object' || Array.isArray(client))) return null
        // Apollo 0.4.6 can report FREE to anonymous callers during an authenticated stream.
        return await probeStreamBusy() === true
      } catch { return null }
    },
    async verify(credentials) {
      return login(credentials)
    },
    async pin(pin, deviceName) {
      return postAuthenticated('/api/pin', { pin, name: deviceName })
    },
    async closeApp() {
      return postAuthenticated('/api/apps/close', {})
    },
    async quit() {
      try {
        if (!session && !await login()) return false
        try {
          return (await post('/api/quit', {}, session)).status
        } catch (error) {
          if (isRestartDisconnect(error)) return true
          throw error
        }
      } finally { session = undefined }
    },
    async restart() {
      let triggered = false
      if (session) {
        const first = await triggerRestartOnce(session)
        if (!first.expired) {
          triggered = first.triggered
        } else {
          session = undefined
        }
      }
      if (!session && !triggered) {
        if (!await login()) return false
        const second = await triggerRestartOnce(session!)
        triggered = second.triggered
      }
      // Restart invalidates previous web manager session cookies.
      session = undefined
      if (!triggered) return false
      for (let attempt = 0; attempt < RESTART_MAX_ATTEMPTS; attempt++) {
        await sleep(RESTART_POLL_INTERVAL_MS)
        if (await probe().catch(() => false)) return true
      }
      return false
    },
  }
}
