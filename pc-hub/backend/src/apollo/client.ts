import { request } from 'node:https'
import { join } from 'node:path'
import { powershell } from '../core.js'

export interface ApolloClient {
  pin(pin: string, deviceName: string): Promise<boolean>
  verify?(credentials: { username: string; password: string }): Promise<boolean>
}
interface Result { status: boolean; cookie?: string; expired?: boolean }
type Post = (path: '/api/login' | '/api/pin', data: object, cookie?: string) => Promise<Result>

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
      try { resolve({ status: JSON.parse(raw).status === true }) }
      catch { resolve({ status: false }) }
    })
  })
  req.on('error', reject)
  req.end(body)
})

export function apolloClient(dir: string, post = postLocal, load = async () => {
  const raw = await powershell('windows-bridge.ps1', { GC_INPUT_FILE: join(dir, 'apollo.dpapi') }, ['credential'])
  return JSON.parse(raw) as { username: string; password: string }
}): ApolloClient {
  let session: string | undefined
  return {
    async verify(credentials) {
      session = undefined
      const login = await post('/api/login', credentials)
      if (!login.status || !login.cookie) return false
      session = login.cookie
      return true
    },
    async pin(pin, deviceName) {
      const payload = { pin, name: deviceName }
      if (session) {
        const result = await post('/api/pin', payload, session)
        if (!result.expired) return result.status
        session = undefined
      }
      const login = await post('/api/login', await load())
      if (!login.status || !login.cookie) return false
      session = login.cookie
      return (await post('/api/pin', payload, session)).status
    },
  }
}
