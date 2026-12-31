import { spawn, type ChildProcess, type SpawnOptions } from 'node:child_process'
import { dirname } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import { probeLocal, type Probe, type Sleep } from './client.js'

export type RuntimeMode = 'managed_child' | 'external_service' | 'stopped' | 'not_installed'

interface Options {
  managedEngine: boolean
  binaryPath: () => string | null
  confPath: string
  bootstrap: () => Promise<void>
  isServiceRunning: Probe
  externalRestart: () => Promise<boolean>
  gracefulQuit?: () => Promise<boolean>
  spawn?: (file: string, args: string[], options: SpawnOptions) => ChildProcess
  probe?: Probe
  sleep?: Sleep
}

export class ManagedEngineSupervisor {
  private child: ChildProcess | undefined
  private terminating: ChildProcess | undefined
  private mode: RuntimeMode = 'stopped'
  private generation = 0
  private closing = false
  private retries: number[] = []
  private queue = Promise.resolve()
  private readonly probe: Probe
  private readonly sleep: Sleep

  constructor(private readonly options: Options) {
    this.probe = options.probe ?? probeLocal
    this.sleep = options.sleep ?? (ms => delay(ms, undefined, { ref: false }))
  }

  get runtimeMode(): RuntimeMode {
    return this.mode === 'stopped' && !this.options.binaryPath() ? 'not_installed' : this.mode
  }

  get enginePid() {
    return this.mode === 'managed_child' ? this.child?.pid ?? null : null
  }

  private serial<T>(action: () => Promise<T>) {
    const result = this.queue.then(action)
    this.queue = result.then(() => {}, () => {})
    return result
  }

  start() {
    if (this.closing) return Promise.resolve(false)
    const token = this.generation
    return this.serial(() => this.launch(token))
  }

  reload() {
    // Apply configuration only to an active engine, without bootstrapping a stopped one.
    return this.restart(true)
  }

  restart(runningOnly = false) {
    const running = () => this.mode === 'managed_child' || this.mode === 'external_service'
    if (this.closing || runningOnly && !running()) return Promise.resolve(false)
    const token = ++this.generation
    this.retries = []
    return this.serial(async () => {
      if (token !== this.generation || runningOnly && !running()) return false
      if (!this.options.managedEngine || this.mode === 'external_service') {
        return this.options.externalRestart()
      }
      await this.terminate()
      return this.launch(token, !runningOnly)
    })
  }

  close() {
    this.closing = true
    return this.stop()
  }

  stop() {
    ++this.generation
    return this.serial(() => this.terminate())
  }

  private async launch(token: number, bootstrap = true): Promise<boolean> {
    const opts = this.options
    const binary = opts.binaryPath()
    if (!binary || token !== this.generation) return false
    if (this.child) return this.mode === 'managed_child'
    if (await this.probe() || await opts.isServiceRunning()) {
      this.mode = 'external_service'
      return true
    }
    this.mode = 'stopped'
    if (!opts.managedEngine || token !== this.generation) return false
    if (bootstrap) await opts.bootstrap()
    // Credential initialization can take seconds. A service may have started meanwhile.
    if (token !== this.generation) return false
    if (await this.probe()) {
      this.mode = 'external_service'
      return true
    }
    if (token !== this.generation) return false
    const env: NodeJS.ProcessEnv = { ...process.env, SUNSHINE_TRAY: '0' }
    delete env.ELECTRON_RUN_AS_NODE
    const child = (opts.spawn ?? spawn)(binary, [opts.confPath], {
      cwd: dirname(binary), windowsHide: true, stdio: 'ignore', env,
    })
    this.child = child
    const lost = () => {
      if (this.child !== child) return
      this.child = undefined
      this.mode = 'stopped'
      if (this.terminating !== child) this.recover(token, bootstrap)
    }
    child.once('exit', lost)
    child.on('error', () => { if (!child.pid) lost() })
    const deadline = Date.now() + 10_000
    const timeout = new Promise<false>(resolve => {
      setTimeout(() => resolve(false), 10_000).unref()
    })
    for (let i = 0; i < 34 && Date.now() < deadline; i++) {
      if (this.child !== child || token !== this.generation) return false
      if (await Promise.race([this.probe().catch(() => false), timeout])) {
        if (this.child !== child || token !== this.generation) return false
        this.mode = 'managed_child'
        return true
      }
      await this.sleep(Math.min(300, Math.max(0, deadline - Date.now())))
    }
    if (this.child === child && token === this.generation) {
      await this.terminate()
      this.recover(token, bootstrap)
    }
    return false
  }

  private recover(token: number, bootstrap: boolean) {
    if (token !== this.generation) return
    const now = Date.now()
    this.retries = this.retries.filter(t => now - t < 60_000)
    const wait = [1000, 3000, 5000][this.retries.length]
    if (!wait) return
    this.retries.push(now)
    void this.sleep(wait).then(() => {
      if (token === this.generation) return this.serial(() => this.launch(token, bootstrap))
      return false
    }).catch(() => this.recover(token, bootstrap))
  }

  private async terminate() {
    const child = this.child
    if (!child) return
    const wasManaged = this.mode === 'managed_child'
    this.mode = 'stopped'
    // Signal only the retained process handle. A loopback listener can change owners.
    let isExited = typeof child.exitCode === 'number' || Boolean(child.signalCode)
    const exited = isExited
      ? Promise.resolve(true)
      : new Promise<boolean>(resolve => child.once('exit', () => { isExited = true; resolve(true) }))
    this.terminating = child
    try {
      if (wasManaged && this.options.gracefulQuit && !isExited) {
        const budget = this.sleep(2500).then(() => false)
        const quitAccepted = await Promise.race([
          this.options.gracefulQuit().catch(() => false),
          exited,
          budget,
        ])
        if (quitAccepted && !isExited) {
          await Promise.race([exited, budget])
        }
      }
      if (!isExited) {
        child.kill()
        if (!await Promise.race([exited, this.sleep(3000)])) {
          child.kill('SIGKILL')
          if (!await Promise.race([exited, this.sleep(1000)])) throw Error('Engine did not exit')
        }
      }
    } finally {
      this.terminating = undefined
    }
  }
}
