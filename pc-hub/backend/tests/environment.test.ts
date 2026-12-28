import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { expect, it, vi } from 'vitest'
import { config } from '../src/config/index.js'
import { ManagedEngineSupervisor } from '../src/apollo/supervisor.js'
import { ajv, root, schema } from '../src/core.js'
import { lanIPs, serviceInfo } from '../src/discovery/index.js'
import { Doctor } from '../src/doctor/index.js'
import { base, fixture, temp } from './fixture.js'

it('validates actual protocol JSON examples and rejects malformed tokens', () => {
  const markdown = readFileSync(join(root,'docs/PROTOCOL.md'),'utf8')
  const examples = [...markdown.matchAll(/\x60{3}json\s+([\s\S]*?)\x60{3}/g)].map(m => JSON.parse(m[1]!))
  expect(examples).toHaveLength(4)
  const qr = ajv.compile(schema('pair-qr'))
  expect(qr(examples[0])).toBe(false)
  expect(qr({ ...examples[0], pairToken: 'a'.repeat(64) })).toBe(true)
  expect(ajv.validate(schema('game-entry'), examples[1])).toBe(true)
  expect(ajv.validate(schema('controller-layout'), examples[2])).toBe(true)
  expect(ajv.validate(schema('doctor-report'), examples[3])).toBe(true)
})

it('filters virtual, APIPA, loopback, non-IPv4 and duplicate addresses and constructs DNS-SD TXT', () => {
  const entry = (address: string) => ({ address, family: 'IPv4', internal: false })
  expect(lanIPs({
    WLAN: [entry('192.168.1.3'),entry('192.168.1.3'),entry('169.254.1.2'),entry('198.18.0.1')],
    Ethernet: [entry('10.0.0.1'),entry('172.20.0.1'),entry('127.0.0.1'),entry('8.8.8.8')],
    'vEthernet (WSL)': [entry('172.20.0.77')], ChatGPTSplit: [entry('10.1.1.1')],
    'VirtualBox': [entry('192.168.56.1')], 'VMware': [entry('10.1.1.2')],
    Local: [{ ...entry('10.1.1.3'), internal: true }, { ...entry('::1'), family: 'IPv6' }],
  })).toEqual(['192.168.1.3','10.0.0.1','172.20.0.1'])
  const cfg = config({ GC_PORT: '19528', GC_HOST_NAME: 'Legion', GC_MDNS: '0', GC_DATA_DIR: temp() })
  expect(cfg.mdns).toBe(false)
  expect(serviceInfo(cfg, 'host', 2)).toMatchObject({ type: 'gameconnector', protocol: 'tcp', port: 19528,
    txt: { v: '1', hostId: 'host', name: 'Legion', pairedCount: '2', apolloPort: '47989' } })
  expect(() => config({ GC_PORT: '70000' })).toThrow('Invalid GC_PORT')
})

it('deduplicates doctor scans, uses only allowlisted repairs and scrubs script failures', async () => {
  const report = { checkedAt: 1, overall: 'ok', checks: [{ id: 'test', title: 'test', status: 'ok', summary: 'ok' }] }
  const run = vi.fn().mockResolvedValue(JSON.stringify(report))
  const doctor = new Doctor(config({ GC_APOLLO_CONFIG_DIR: temp() }), run)
  const { app } = fixture({ doctor })
  const reports = await Promise.all([app.inject(base + '/doctor'), app.inject(base + '/doctor')])
  expect(reports.map(r => r.json())).toEqual([report, report])
  expect(run).toHaveBeenCalledTimes(1)
  const fix = (action: string) => app.inject({ method: 'POST', url: base + '/doctor/fix/' + action })
  expect((await fix('install_apollo')).json().applied).toBe(false)
  expect((await fix('anything')).statusCode).toBe(404)
  expect(run).toHaveBeenCalledTimes(1)
  expect((await fix('pin_nvidia_apollo')).json().applied).toBe(true)
  expect(run.mock.calls[1]?.[2]).toEqual(['-ApplyConfig'])
  run.mockRejectedValueOnce(Error('secret'))
  expect((await fix('allow_firewall')).json()).toEqual({ error: 'firewall_requires_admin' })
  expect(run.mock.calls[2]?.[2]).toEqual(['-AllowFirewall','-Port','19527'])
  run.mockResolvedValueOnce('{"username":"admin","password":"secret"}')
  const res = await app.inject(base + '/doctor')
  expect(res.statusCode).toBe(503)
  expect(res.body).not.toContain('secret')
})

it('waits for engine startup before doctor scans and invalidates cached doctor reports after restart', async () => {
  let releaseStartup!: () => void
  const startupGate = new Promise<void>(resolve => { releaseStartup = resolve })
  let started = false
  const supervisor = new ManagedEngineSupervisor({
    managedEngine: false, binaryPath: () => 'mock-engine.exe', confPath: '',
    probe: async () => { await startupGate; started = true; return true },
    isServiceRunning: async () => false, externalRestart: async () => true, bootstrap: async () => {},
  })
  const run = vi.fn().mockImplementation(async () => JSON.stringify({
    checkedAt: Date.now(), overall: started ? 'ok' : 'warn',
    checks: [{ id: 'apollo_host', title: 'Apollo / Sunshine', status: started ? 'ok' : 'warn', summary: started ? 'ok' : 'waiting' }],
  }))
  const doctor = new Doctor(config({ GC_APOLLO_CONFIG_DIR: temp() }), run)
  const { app } = fixture({ doctor, supervisor })
  await app.listen({ host: '127.0.0.1', port: 0 })
  try {
    const addr = app.server.address()
    const port = typeof addr === 'object' && addr ? addr.port : 0
    const pendingDoctor = fetch(`http://127.0.0.1:${port}${base}/doctor`).then(r => r.json())
    await new Promise(resolve => setTimeout(resolve, 25))
    expect(run).not.toHaveBeenCalled()
    releaseStartup()
    const first = await pendingDoctor as { overall: string }
    expect(first.overall).toBe('ok')
    expect(run).toHaveBeenCalledTimes(1)
    const restarted = await app.inject({ method: 'POST', url: base + '/apollo/restart' })
    expect(restarted.json()).toEqual({ restarted: true })
    await app.inject(base + '/doctor')
    expect(run).toHaveBeenCalledTimes(2)
  } finally {
    await app.close()
  }
})
