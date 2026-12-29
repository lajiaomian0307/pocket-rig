import { execFile } from 'node:child_process'
import { existsSync } from 'node:fs'
import { cpus, freemem, totalmem } from 'node:os'
import { join } from 'node:path'
import type { EncodingProfile } from '../apollo/encoding.js'
import type { DisplayTopology } from '../display/topology.js'
import type { GameEntry } from '../games/index.js'
import type { P2pLinkQuality } from '../network/p2p.js'

interface Gpu {
  name: string
  utilPercent: number
  tempC: number
  vramUsedMb: number
  vramTotalMb: number
}

type DisplaySummary = Pick<DisplayTopology, 'topology' | 'virtualDisplayWidth' | 'virtualDisplayHeight' | 'virtualDisplayHz'>

interface HostTelemetry {
  p2pLink: P2pLinkQuality | null
  gpu: Gpu | null
  cpuLoadPercent: number | null
  memory: { usedMb: number; totalMb: number }
  display: DisplaySummary
  encodingProfile: EncodingProfile | null
  activeGame: Pick<GameEntry, 'id' | 'name'> | null
}

export function parseGpu(csv: string): Gpu | null {
  for (const line of csv.trim().split(/\r?\n/)) {
    const match = /^(.+),\s*(\d+(?:\.\d+)?),\s*(\d+(?:\.\d+)?),\s*(\d+(?:\.\d+)?),\s*(\d+(?:\.\d+)?)\s*$/.exec(line)
    if (!match) continue
    const raw = match.slice(2).map(Number) as [number, number, number, number]
    const [rawUtil, rawTemp, rawUsed, rawTotal] = raw
    const name = match[1]!.trim()
    if (!name || !raw.every(Number.isFinite) || rawUtil > 100 || rawTemp > 150 || rawUsed > rawTotal || rawTotal <= 0)
      continue
    const [utilPercent, tempC, vramUsedMb, vramTotalMb] = raw.map(Math.round) as [number, number, number, number]
    if ([utilPercent, tempC, vramUsedMb, vramTotalMb].every(Number.isSafeInteger) && vramUsedMb <= vramTotalMb && vramTotalMb > 0)
      return { name, utilPercent, tempC, vramUsedMb, vramTotalMb }
  }
  return null
}

const gpuTimeoutMs = 1500
const gpuBinary = process.platform === 'win32' ? [
  join(process.env.SystemRoot ?? 'C:\\Windows', 'System32/nvidia-smi.exe'),
  join(process.env.ProgramFiles ?? 'C:\\Program Files', 'NVIDIA Corporation/NVSMI/nvidia-smi.exe'),
].find(existsSync) : 'nvidia-smi'

function queryGpu(signal: AbortSignal): Promise<string> {
  if (!gpuBinary) return Promise.resolve('')
  return new Promise((resolve, reject) => {
    execFile(gpuBinary, [
      '--query-gpu=name,utilization.gpu,temperature.gpu,memory.used,memory.total', '--format=csv,noheader,nounits',
    ], { windowsHide: true, timeout: gpuTimeoutMs, maxBuffer: 64 * 1024, signal },
    (error, output) => error ? reject(error) : resolve(output))
  })
}

function cpuTimes() {
  return cpus().reduce((acc, { times }) => ({
    idle: acc.idle + times.idle, total: acc.total + times.idle + times.user + times.sys + times.nice + times.irq,
  }), { idle: 0, total: 0 })
}

export class Telemetry {
  private sample = cpuTimes()
  private cached?: { value: HostTelemetry; expires: number }
  private pending?: Promise<HostTelemetry>
  private revision = 0

  constructor(private readonly deps: {
    display: () => Promise<DisplaySummary>
    profile: () => EncodingProfile | null
    activeGame: () => Pick<GameEntry, 'id' | 'name'> | null
    p2pLink?: () => Promise<P2pLinkQuality | null>
    now?: () => number
    gpu?: typeof queryGpu
  }) {}

  invalidate() {
    this.revision++
    delete this.cached
  }

  private async collect(): Promise<HostTelemetry> {
    const cpu = cpuTimes()
    const totalDelta = cpu.total - this.sample.total
    const idleDelta = cpu.idle - this.sample.idle
    this.sample = cpu
    const cpuLoadPercent = totalDelta > 0 && idleDelta >= 0 && idleDelta <= totalDelta
      ? Math.round(100 * (1 - idleDelta / totalDelta)) : null
    const total = totalmem()
    const mb = (bytes: number) => Math.round(bytes / 1048576)
    const memory = { usedMb: mb(Math.max(0, total - freemem())), totalMb: mb(total) }
    const signal = AbortSignal.timeout(gpuTimeoutMs)
    const gpuProbe = new Promise<Gpu | null>(resolve => {
      signal.addEventListener('abort', () => resolve(null), { once: true })
      Promise.resolve().then(() => (this.deps.gpu ?? queryGpu)(signal))
        .then(csv => resolve(parseGpu(csv)), () => resolve(null))
    })
    const linkProbe = new Promise<P2pLinkQuality | null>(resolve => {
      signal.addEventListener('abort', () => resolve(null), { once: true })
      Promise.resolve().then(() => this.deps.p2pLink?.() ?? null).then(resolve, () => resolve(null))
    })
    const [gpu, p2pLink, display] = await Promise.all([
      gpuProbe, linkProbe, this.deps.display().catch((): DisplaySummary => ({ topology: 'unknown' })),
    ])
    const { topology, virtualDisplayWidth, virtualDisplayHeight, virtualDisplayHz } = display
    return { gpu, p2pLink, cpuLoadPercent, memory, display: {
      topology,
      ...(virtualDisplayWidth ? { virtualDisplayWidth } : {}),
      ...(virtualDisplayHeight ? { virtualDisplayHeight } : {}),
      ...(virtualDisplayHz ? { virtualDisplayHz } : {}),
    },
      encodingProfile: this.deps.profile(), activeGame: this.deps.activeGame() }
  }

  read(): Promise<HostTelemetry> {
    const now = this.deps.now ?? Date.now
    if (this.cached && now() < this.cached.expires) return Promise.resolve(this.cached.value)
    const revision = this.revision
    return this.pending ??= this.collect().then(value => {
      if (this.revision === revision) this.cached = { value, expires: now() + 2000 }
      return value
    }).finally(() => { delete this.pending })
  }
}
