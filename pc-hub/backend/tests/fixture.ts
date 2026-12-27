import { mkdtempSync, rmSync } from 'node:fs'
import { join } from 'node:path'
import { tmpdir } from 'node:os'
import { afterEach } from 'vitest'
import { buildApp } from '../src/app.js'
import { config } from '../src/config/index.js'

const cleanup: Array<() => void | Promise<void>> = []
afterEach(async () => {
  while (cleanup.length) await cleanup.pop()!()
})

export function temp() {
  const dir = mkdtempSync(join(tmpdir(), 'GC 中文 测试-'))
  cleanup.push(() => rmSync(dir, { recursive: true, force: true }))
  return dir
}

export function fixture(overrides: Parameters<typeof buildApp>[0] = {}) {
  const cfg = { ...config({ NODE_ENV: 'test' }), mdns: false, dataDir: temp(), apolloDir: temp() }
  const app = buildApp({
    displayRunner: async () => '{"topology":"unknown"}',
    cfg, ips: () => ['192.168.2.9'], apolloRoots: [], isElevated: () => false,
    doctor: { report: async () => ({ checkedAt: 0, overall: 'ok', checks: [] }), fix: async action => ({ action, applied: false }) },
    ...overrides,
  })
  cleanup.push(() => app.close())
  return { app, cfg }
}

export const base = '/api/v1'
export const remoteAddress = '192.168.2.8'
export const device = { deviceId: 'realme8', deviceName: '真我 GT8 Pro', model: 'GT8 Pro' }
export type App = ReturnType<typeof buildApp>
export async function session(app: App) {
  const result = await app.inject({ method: 'POST', url: base + '/pair/session' })
  if (result.statusCode !== 200) throw Error(result.body)
  return result.json()
}
export async function pair(app: App) {
  const { qr } = await session(app)
  const result = await app.inject({ method: 'POST', url: base + '/pair/claim', remoteAddress,
    payload: { pairToken: qr.pairToken, ...device } })
  if (result.statusCode !== 200) throw Error(result.body)
  return { authorization: 'Bearer ' + result.json().deviceToken }
}
