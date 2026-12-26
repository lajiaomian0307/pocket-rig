import { randomBytes } from 'node:crypto'
import { closeSync, existsSync, openSync, readFileSync, readSync, statSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { ApiError, atomicWrite, powershell } from '../core.js'

export interface NonAsciiDeviceDiag {
  name: string
  sanitizedName: string
}

export interface SanitizeDevicesResult {
  changed: boolean
  backup: string | null
  migrated: Array<{ from: string; to: string }>
}

export interface VirtualDisplayLogHealth {
  virtualDisplayApiAvailable: boolean | null
  lastVirtualDisplayError: string | null
}

/**
 * Produces a SudoVDA EDID-safe ASCII device descriptor of length 1..13
 * matching `[A-Za-z0-9 -]`, collapsing whitespace/hyphens and falling back to `'GamePhone'`.
 */
export function sanitizeApolloDeviceName(raw: string): string {
  const cleaned = String(raw ?? '')
    .replace(/[\t\r\n]+/g, ' ')
    .replace(/[^A-Za-z0-9 -]/g, '')
    .replace(/-+/g, '-')
    .replace(/ +/g, ' ')
    .replace(/^[ -]+|[ -]+$/g, '')
    .slice(0, 13)
    .replace(/[ -]+$/g, '')
  return cleaned.length > 0 ? cleaned : 'GamePhone'
}

export const sanitizeApolloClientName = sanitizeApolloDeviceName

export function isCompliantApolloDeviceName(name: string): boolean {
  return typeof name === 'string' && name.length >= 1 && name.length <= 13 &&
    /^[A-Za-z0-9 -]{1,13}$/.test(name) && sanitizeApolloDeviceName(name) === name
}

interface NamedDeviceRecord {
  name?: unknown
  [key: string]: unknown
}

function extractNamedDevices(doc: unknown): NamedDeviceRecord[] {
  if (!doc || typeof doc !== 'object') return []
  const record = doc as { root?: { named_devices?: unknown }; named_devices?: unknown }
  const list = Array.isArray(record.root?.named_devices)
    ? record.root!.named_devices
    : Array.isArray(record.named_devices)
      ? record.named_devices
      : []
  return list.filter((item): item is NamedDeviceRecord =>
    Boolean(item) && typeof item === 'object' && !Array.isArray(item) && typeof (item as NamedDeviceRecord).name === 'string')
}

function deduplicateSanitizedName(base: string, used: Set<string>): string {
  if (!used.has(base)) {
    used.add(base)
    return base
  }
  for (let n = 2; n <= 99; n++) {
    const suffix = '-' + n
    const prefix = base.slice(0, Math.max(1, 13 - suffix.length)).replace(/[ -]+$/g, '') || 'Phone'
    const candidate = (prefix.slice(0, 13 - suffix.length) + suffix).slice(0, 13)
    if (!used.has(candidate)) {
      used.add(candidate)
      return candidate
    }
  }
  return base
}

function computeDevicePlan(devices: NamedDeviceRecord[]): Array<{ entry: NamedDeviceRecord; from: string; to: string }> {
  const used = new Set<string>()
  for (const entry of devices) {
    const name = entry.name as string
    if (isCompliantApolloDeviceName(name)) used.add(name)
  }
  const plan: Array<{ entry: NamedDeviceRecord; from: string; to: string }> = []
  for (const entry of devices) {
    const from = entry.name as string
    if (isCompliantApolloDeviceName(from)) continue
    const to = deduplicateSanitizedName(sanitizeApolloDeviceName(from), used)
    plan.push({ entry, from, to })
  }
  return plan
}

export function inspectApolloDevices(apolloConfigDir: string): NonAsciiDeviceDiag[] {
  const stateFile = join(apolloConfigDir, 'sunshine_state.json')
  if (!existsSync(stateFile)) return []
  try {
    const raw = readFileSync(stateFile, 'utf8').replace(/^\uFEFF/, '').trim()
    if (!raw) return []
    const doc = JSON.parse(raw) as unknown
    return computeDevicePlan(extractNamedDevices(doc)).map(({ from, to }) => ({ name: from, sanitizedName: to }))
  } catch {
    return []
  }
}

function timestampTag(): string {
  const d = new Date()
  const pad = (n: number, len = 2) => String(n).padStart(len, '0')
  return `${d.getFullYear()}${pad(d.getMonth() + 1)}${pad(d.getDate())}-${pad(d.getHours())}${pad(d.getMinutes())}${pad(d.getSeconds())}-${randomBytes(4).toString('hex')}`
}

export function sanitizeApolloStateDevices(apolloConfigDir: string): SanitizeDevicesResult {
  const stateFile = join(apolloConfigDir, 'sunshine_state.json')
  if (!existsSync(stateFile)) return { changed: false, backup: null, migrated: [] }
  const originalBytes = readFileSync(stateFile)
  const originalText = originalBytes.toString('utf8')
  const hasBom = originalText.startsWith('\uFEFF')
  const cleanText = hasBom ? originalText.slice(1) : originalText
  if (!cleanText.trim()) return { changed: false, backup: null, migrated: [] }

  let doc: unknown
  try {
    doc = JSON.parse(cleanText)
  } catch {
    throw new ApiError(409, 'invalid_apollo_state')
  }
  if (!doc || typeof doc !== 'object' || Array.isArray(doc)) {
    throw new ApiError(409, 'invalid_apollo_state')
  }

  const plan = computeDevicePlan(extractNamedDevices(doc))
  if (plan.length === 0) return { changed: false, backup: null, migrated: [] }

  const backupName = `sunshine_state.json.${timestampTag()}.bak`
  writeFileSync(join(apolloConfigDir, backupName), originalBytes)

  const migrated: Array<{ from: string; to: string }> = []
  for (const item of plan) {
    item.entry.name = item.to
    migrated.push({ from: item.from, to: item.to })
  }

  const nl = cleanText.includes('\r\n') ? '\r\n' : '\n'
  const formatted = JSON.stringify(doc, null, 4).replace(/\n/g, nl) + nl
  atomicWrite(stateFile, (hasBom ? '\uFEFF' : '') + formatted)
  return { changed: true, backup: backupName, migrated }
}

function readLogTail(logFile: string, maxBytes = 256 * 1024): string {
  const size = statSync(logFile).size
  if (size <= 0) return ''
  if (size <= maxBytes) return readFileSync(logFile, 'utf8')
  const offset = size - maxBytes
  const buf = Buffer.alloc(maxBytes)
  const fd = openSync(logFile, 'r')
  try {
    const bytesRead = readSync(fd, buf, 0, maxBytes, offset)
    return buf.subarray(0, bytesRead).toString('utf8')
  } finally {
    closeSync(fd)
  }
}

export function inspectVirtualDisplayLog(apolloConfigDir: string): VirtualDisplayLogHealth {
  const logFile = join(apolloConfigDir, 'sunshine.log')
  if (!existsSync(logFile)) {
    return { virtualDisplayApiAvailable: null, lastVirtualDisplayError: null }
  }
  try {
    const tail = readLogTail(logFile)
    if (!tail) return { virtualDisplayApiAvailable: null, lastVirtualDisplayError: null }
    const sessionIdx = tail.lastIndexOf('Display mode for client [')
    const scope = sessionIdx >= 0 ? tail.slice(sessionIdx) : tail

    let virtualDisplayApiAvailable: boolean | null = null
    const apiMatches = [...scope.matchAll(/Trying to apply display device settings\.\s*API is available:\s*(true|false)/gi)]
    if (apiMatches.length > 0) {
      virtualDisplayApiAvailable = apiMatches.at(-1)![1]!.toLowerCase() === 'true'
    }

    let lastVirtualDisplayError: string | null = null
    const creationMatches = [...scope.matchAll(/(?:Virtual Display creation failed[^\r\n]*|Failed to create virtual display[^\r\n]*)/gi)]
    if (creationMatches.length > 0) {
      lastVirtualDisplayError = creationMatches.at(-1)![0]!.trim().slice(0, 200)
    } else if (virtualDisplayApiAvailable === false) {
      lastVirtualDisplayError = 'Trying to apply display device settings. API is available: false'
    }

    return { virtualDisplayApiAvailable, lastVirtualDisplayError }
  } catch {
    return { virtualDisplayApiAvailable: null, lastVirtualDisplayError: null }
  }
}

let cachedElevation: Promise<boolean> | undefined

export function checkProcessElevated(): Promise<boolean> {
  if (process.platform !== 'win32') return Promise.resolve(false)
  if (!cachedElevation) {
    cachedElevation = powershell('windows-bridge.ps1', {}, ['is-elevated'])
      .then(out => out.trim() === 'True')
      .catch(() => false)
  }
  return cachedElevation
}
