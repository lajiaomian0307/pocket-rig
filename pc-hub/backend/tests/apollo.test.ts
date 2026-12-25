import { existsSync, readdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it, vi } from 'vitest'
import { apolloClient } from '../src/apollo/client.js'
import { syncApps } from '../src/apollo/apps.js'
import { Games } from '../src/games/index.js'
import { temp } from './fixture.js'

describe('Apollo sync ownership and backups', () => {
  it('preserves Desktop, unknown keys, foreign markers and backup bytes, skips no-op resync', async () => {
    const dir = temp()
    const original = { env: { DATA: 'a' }, version: 2, custom: [1,2], apps: [
      { name: 'Desktop', uuid: 'keep', 'prep-cmd': [{ do: 'abc' }] },
      { name: '手工游戏', gc_id: 'someone-else', custom: 1 },
    ] }
    const file = join(dir, 'apps.json')
    const bytes = '\uFEFF' + JSON.stringify(original)
    writeFileSync(file, bytes)
    const exe = join(temp(), '带 空格.exe')
    writeFileSync(exe, '')
    const g = await new Games(temp(), dir, async () => { throw Error() }).import(exe)
    g.args = '--play "D:\\游戏 1" --profile default'
    const result = syncApps(dir, [g])
    expect(result.changed).toBe(true)
    expect(readFileSync(join(dir, result.backup!), 'utf8')).toBe(bytes)
    const before = readFileSync(file, 'utf8')
    const doc = JSON.parse(before)
    expect(doc).toMatchObject({ ...original, apps: expect.any(Array) })
    expect(doc.apps.slice(0,2)).toEqual(original.apps)
    expect(doc.apps[2]).toMatchObject({
      gc_id: 'gameconnector:' + g.id, uuid: expect.any(String), cmd: '', 'working-dir': g.workingDir,
      'virtual-display': true, detached: ['"' + exe + '" ' + g.args],
    })
    expect(syncApps(dir, [g]).changed).toBe(false)
    expect(readdirSync(dir)).toHaveLength(2)
    expect(readFileSync(file, 'utf8')).toBe(before)
    syncApps(dir, [{ ...g, launchMode: 'cmd', useVirtualDisplay: false }])
    const updated = JSON.parse(readFileSync(file, 'utf8')).apps
    expect(updated[2]).toMatchObject({ uuid: doc.apps[2].uuid, cmd: doc.apps[2].detached[0],
      detached: [], 'virtual-display': false })
    syncApps(dir, [])
    expect(JSON.parse(readFileSync(file, 'utf8'))).toEqual(original)
    expect(readdirSync(dir).filter(f => f.endsWith('.bak'))).toHaveLength(3)
    expect(readdirSync(dir).filter(f => f.endsWith('.tmp'))).toEqual([])
  })

  it('fails closed when apps.json is malformed, preserving original bytes', () => {
    const dir = temp()
    const target = join(dir, 'apps.json')
    for (const value of ['{bad','null','{"apps":{}}','{"apps":[null]}']) {
      writeFileSync(target, value)
      expect(() => syncApps(dir, [])).toThrow('invalid_apollo_apps')
      expect(readFileSync(target, 'utf8')).toBe(value)
    }
    expect(() => syncApps(join(dir, 'missing'), [])).toThrow('apollo_not_configured')
    expect(existsSync(join(dir, 'missing'))).toBe(false)
    expect(readdirSync(dir)).toEqual(['apps.json'])
  })
})

it('logs in, relays Apollo payload with session cookie and never changes global TLS', async () => {
  const original = process.env.NODE_TLS_REJECT_UNAUTHORIZED
  const request = vi.fn().mockResolvedValueOnce({ status: true, cookie: 'auth=test' })
    .mockResolvedValue({ status: true })
  const credentials = { username: 'admin', password: 'test-only' }
  const client = apolloClient(temp(), request, async () => credentials)
  expect(await client.pin('0012','手机')).toBe(true)
  expect(await client.pin('0034','手机')).toBe(true)
  expect(request.mock.calls).toEqual([
    ['/api/login', credentials],
    ['/api/pin', { pin: '0012', name: '手机' }, 'auth=test'],
    ['/api/pin', { pin: '0034', name: '手机' }, 'auth=test'],
  ])
  expect(process.env.NODE_TLS_REJECT_UNAUTHORIZED).toBe(original)
})

it('renews an expired Apollo session once and never resends a rejected PIN', async () => {
  const post = vi.fn()
    .mockResolvedValueOnce({ status: true, cookie: 'auth=one' })
    .mockResolvedValueOnce({ status: true })
    .mockResolvedValueOnce({ status: false, expired: true })
    .mockResolvedValueOnce({ status: true, cookie: 'auth=two' })
    .mockResolvedValueOnce({ status: true })
    .mockResolvedValueOnce({ status: false })
  const client = apolloClient(temp(), post, async () => ({ username: 'test', password: 'test' }))
  expect(await client.pin('1234', 'phone')).toBe(true)
  expect(await client.pin('2345', 'phone')).toBe(true)
  expect(await client.pin('3456', 'phone')).toBe(false)
  expect(post).toHaveBeenCalledTimes(6)
  expect(post).toHaveBeenLastCalledWith('/api/pin', { pin: '3456', name: 'phone' }, 'auth=two')
})
