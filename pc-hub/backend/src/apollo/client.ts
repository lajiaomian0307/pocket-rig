import { request } from 'node:https'
import { join } from 'node:path'
import { powershell } from '../core.js'

export interface ApolloCredentials {
  username: string
  password: string
}

export interface ApolloClient {
  pin(pin: string, deviceName: string): Promise<boolean>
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
): Required<ApolloClient> {
  let session: string | undefined

  async function login(credentials?: ApolloCredentials): Promise<boolean> {
    session = undefined
    const res = await post('/api/login', credentials ?? await load())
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
