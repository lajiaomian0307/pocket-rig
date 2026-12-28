const { execFileSync, spawn } = require('node:child_process')
const { mkdtempSync, rmSync } = require('node:fs')
const { tmpdir } = require('node:os')
const { dirname, join, resolve } = require('node:path')
const { once } = require('node:events')
const assert = require('node:assert/strict')
const net = require('node:net')
const packagedExe = process.argv[2] && resolve(process.argv[2])

async function smoke() {
  if (packagedExe) {
    const bridge = join(dirname(packagedExe), 'resources', 'app-assets', 'scripts', 'windows-bridge.ps1')
    const powershell = join(process.env.SystemRoot || 'C:\\Windows', 'System32/WindowsPowerShell/v1.0/powershell.exe')
    const result = execFileSync(powershell, [
      '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', bridge, 'is-elevated',
    ], { encoding: 'utf8', windowsHide: true, timeout: 15000 }).trim()
    assert.match(result, /^(True|False)$/)
    console.log('PASS: packaged Windows bridge ran the is-elevated probe')
  }
  const socket = net.createServer()
  socket.listen(0, '127.0.0.1')
  await once(socket, 'listening')
  const port = socket.address().port
  socket.close()
  await once(socket, 'close')
  const dir = mkdtempSync(join(tmpdir(), 'gc-electron-'))
  const env = { ...process.env, GC_DATA_DIR: dir, GC_HOST: '127.0.0.1', GC_MDNS: '0', GC_MANAGED_ENGINE: '0',
    GC_APOLLO_CONFIG_DIR: join(dir, 'apollo'), GC_PORT: String(port) }
  delete env.ELECTRON_RUN_AS_NODE
  const child = spawn(packagedExe || require('electron'), packagedExe ? ['--gc-smoke'] : ['.', '--gc-smoke'], {
    cwd: packagedExe ? dirname(packagedExe) : join(__dirname, '..'),
    env, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'],
  })
  let log = ''
  for (const pipe of [child.stdout, child.stderr]) {
    pipe.on('data', chunk => { log += chunk; process.stdout.write(chunk) })
  }
  const timeout = setTimeout(() => child.kill(), 55000)
  try {
    const [code, signal] = await once(child, 'close')
    assert.equal(code, 0, log || 'Electron exited before reporting readiness (signal: ' + signal + ')')
    assert.match(log, /GC_SMOKE_READY window tray preload sandbox health hidden pair backend=\d+/)
    assert.match(log, /GC_SMOKE_WAVE1 telemetry restore library search discovery batch NVENC autostart tray/)
    assert.match(log, /GC_SMOKE_STOPPED backend=true/)
    const pid = Number(log.match(/backend=(\d+)/)[1])
    assert.throws(() => process.kill(pid, 0), { code: 'ESRCH' })
    await assert.rejects(fetch('http://127.0.0.1:' + port + '/api/v1/health'))
    console.log('PASS: exited Electron PID ' + child.pid + ', backend PID ' + pid + ', released port ' + port)
  } finally {
    clearTimeout(timeout)
    rmSync(dir, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 })
  }
}
smoke().catch(error => { console.error(error); process.exitCode = 1 })
