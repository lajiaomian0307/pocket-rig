import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { setTimeout as delay } from 'node:timers/promises'
import { mkdtempSync, rmSync } from 'node:fs'
import { join } from 'node:path'
import { tmpdir } from 'node:os'
import assert from 'node:assert/strict'
import { ajv, schema } from '../dist/core.js'

const port = Number(process.env.GC_PORT || '19527')
const dir = mkdtempSync(join(tmpdir(), 'gc-smoke-'))
const server = spawn(process.execPath, [join(import.meta.dirname, '../dist/server.js')], {
  windowsHide: true, stdio: ['ignore', 'pipe', 'inherit'],
  env: { ...process.env, GC_HOST: '127.0.0.1', GC_PORT: String(port), GC_MDNS: '0', GC_MANAGED_ENGINE: '0',
    GC_DATA_DIR: dir, GC_APOLLO_CONFIG_DIR: join(dir, 'apollo') },
})
const exit = once(server, 'exit')
async function call(method, path, body, expected = 200) {
  const res = await fetch('http://127.0.0.1:' + port + '/api/v1/' + path, {
    method, ...(body ? { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) } : {}),
    signal: AbortSignal.timeout(95000),
  })
  console.log(method, path, res.status)
  assert.equal(res.status, expected)
  return res.json()
}

try {
  const [chunk] = await Promise.race([once(server.stdout, 'data'), exit.then(() => { throw Error('Startup failed') })])
  console.log(chunk.toString().trim(), 'PID', server.pid)
  const health = await call('GET', 'health')
  assert.equal(health.status, 'ok')
  const { qr, uri } = await call('POST', 'pair/session')
  assert(ajv.validate(schema('pair-qr'), qr))
  assert.equal(qr.hostId, health.hostId)
  assert.equal(uri, 'gc://pair?d=' + Buffer.from(JSON.stringify(qr)).toString('base64url'))
  const presets = await call('GET', 'presets/devices')
  assert.deepEqual(presets.map(p => p.fps), [144, 120, 60])
  const game = await call('POST', 'games/import', { path: 'D:\\Games\\Longshot' })
  assert(ajv.validate(schema('game-entry'), game))
  assert.match(game.args, /^--play .+ --profile .+ --launcher-home .+$/)
  console.log(game.sourcePath, game.workingDir, game.args)
  const path = 'layouts/' + game.id
  const layout = await call('GET', path)
  assert.equal(layout.layoutId, 'preset_longshot_default')
  const edited = await call('PUT', path, { ...layout, name: '往返测试' })
  assert.deepEqual(await call('GET', path), edited)
  await call('PUT', path, layout, 409)
  const report = await call('GET', 'doctor')
  assert(ajv.validate(schema('doctor-report'), report))
  console.log(report.overall, report.checks.map(c => c.id + '=' + c.status).join(', '))
  console.log('Waiting for real 120s expiry')
  await delay(Math.max(0, qr.expiresAt - Date.now() + 100))
  await call('POST', 'pair/claim', { pairToken: qr.pairToken, deviceId: 'smoke', deviceName: 'test', model: 'GT8 Pro' }, 401)
  console.log('Expiry verified after', Date.now() - qr.expiresAt + 120000, 'ms')
} finally {
  if (server.exitCode === null) server.kill()
  await exit
  rmSync(dir, { recursive: true, force: true })
  console.log('Test process stopped and isolated data removed')
}
