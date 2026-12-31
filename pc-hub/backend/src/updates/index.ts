import { createHash } from 'node:crypto'
import type { Stats } from 'node:fs'
import { open, readFile, realpath, stat as statPath, type FileHandle } from 'node:fs/promises'
import { basename, extname, isAbsolute, join, relative, sep } from 'node:path'
import { ajv, ApiError, atomicWrite, readJson, root } from '../core.js'
import { validHttpsFeed } from '../network/remote.js'

const maxApkSize = 300 * 1024 * 1024
const downloadPath = '/api/v1/app/update/apk'
export const DEFAULT_EXTERNAL_FEED_URL = 'https://github.com/lajiaomian0307/pocket-rig/releases/latest/download/manifest.json'
export const DESKTOP_VERSION = '20.9.0'
const releases = 'https://github.com/lajiaomian0307/pocket-rig/releases'
const latestReleaseApi = 'https://api.github.com/repos/lajiaomian0307/pocket-rig/releases/latest'

function stableVersion(tag: unknown) {
  return typeof tag === 'string' ? /^v?(0|[1-9]\d{0,8})\.(0|[1-9]\d{0,8})\.(0|[1-9]\d{0,8})$/.exec(tag) : null
}

export class DesktopUpdates {
  private cached?: { expires: number; result: Promise<{
    currentVersion: string; latestVersion: string | null; hasUpdate: boolean; releaseUrl: string
  }> }

  constructor(private readonly fetcher = fetch, private readonly now = Date.now) {}

  check() {
    if (!this.cached || this.now() >= this.cached.expires) {
      this.cached = { expires: this.now() + 600_000, result: this.fetchRelease() }
    }
    return this.cached.result
  }

  private async fetchRelease() {
    const signal = AbortSignal.timeout(4000)
    try {
      const response = await this.fetcher(latestReleaseApi, {
        signal, redirect: 'error', headers: { Accept: 'application/vnd.github+json' },
      })
      if (response.ok) {
        const data = await response.json() as { tag_name?: unknown } | null
        const version = stableVersion(data?.tag_name)
        if (version && !signal.aborted) {
          const latest = version.slice(1).map(Number)
          const current = DESKTOP_VERSION.split('.').map(Number)
          const difference = latest.map((part, i) => part - current[i]!).find(part => part !== 0)
          return { currentVersion: DESKTOP_VERSION, latestVersion: version.slice(1).join('.'),
            hasUpdate: (difference ?? 0) > 0, releaseUrl: releases + '/tag/' + version[0] }
        }
      }
    } catch { /* The settings page remains usable offline. */ }
    return { currentVersion: DESKTOP_VERSION, latestVersion: null, hasUpdate: false, releaseUrl: releases + '/latest' }
  }
}

type Source = 'hosted' | 'release' | 'debug'
interface Version {
  versionCode: number
  versionName: string
  minSupportedCode?: number
}
interface Hosted extends Version {
  apkFile: string
  releaseNotes?: string
  publishedAt?: string
}
interface UpdateConfig { releaseNotes: string; externalFeedUrl?: string; disableDefaultFeed?: boolean }
interface Candidate extends Version {
  dir: string
  apkFile: string
  source: Source
  releaseNotes?: string
  publishedAt?: string
}

const versionFields = {
  versionCode: { type: 'integer', minimum: 1, maximum: 2_100_000_000 },
  versionName: { type: 'string', minLength: 1, maxLength: 128 },
  minSupportedCode: { type: 'integer', minimum: 0, maximum: 2_100_000_000 },
}
const notes = { type: 'string', maxLength: 10_000 }
const isVersion = ajv.compile<Version>({
  type: 'object', required: ['versionCode', 'versionName'], properties: versionFields,
})
const isHosted = ajv.compile<Hosted>({
  type: 'object', required: ['versionCode', 'versionName', 'apkFile'],
  properties: {
    ...versionFields, apkFile: { type: 'string', minLength: 5, maxLength: 255 },
    releaseNotes: notes, publishedAt: { type: 'string', format: 'date-time' },
  },
})
const isConfig = ajv.compile<Pick<UpdateConfig, 'releaseNotes'> & Partial<UpdateConfig>>({
  type: 'object', additionalProperties: false, required: ['releaseNotes'],
  properties: { releaseNotes: notes, externalFeedUrl: { type: 'string', maxLength: 2048 }, disableDefaultFeed: { type: 'boolean' } },
})

function inside(parent: string, file: string) {
  const child = relative(parent, file)
  return !!child && child !== '..' && !child.startsWith('..' + sep) && !isAbsolute(child)
}

async function directoryWithin(parent: string, subdir: string) {
  const base = await realpath(parent)
  const dir = await realpath(join(base, subdir))
  if (!inside(base, dir) || relative(join(base, subdir), dir) !== '') throw new Error('Redirected update directory')
  return dir
}

async function readOptional(path: string, dir?: string) {
  try {
    const file = await realpath(path)
    if (dir && !inside(dir, file)) throw new Error('Redirected update metadata')
    return await readFile(file, 'utf8')
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === 'ENOENT') return undefined
    throw error
  }
}

const parseJson = (value: string): unknown => JSON.parse(value.replace(/^\uFEFF/, ''))

function fileKey(path: string, stat: Stats) {
  return JSON.stringify([path, stat.mtimeMs, stat.size, stat.ctimeMs, stat.ino])
}

async function hashFile(file: FileHandle, size: number) {
  const hash = createHash('sha256')
  const buffer = Buffer.alloc(256 * 1024)
  for (let position = 0; position < size;) {
    const { bytesRead } = await file.read(buffer, 0, Math.min(buffer.length, size - position), position)
    if (!bytesRead) throw new Error('APK changed during hashing')
    hash.update(buffer.subarray(0, bytesRead))
    position += bytesRead
  }
  return hash.digest('hex')
}

export class Updates {
  private readonly configFile: string
  private digest?: { key: string; sha256: Promise<string> }

  constructor(private readonly dataDir: string, private readonly remoteFeed: () => string,
    private readonly androidDir = join(root, 'android-client')) {
    this.configFile = join(dataDir, 'update-config.json')
  }

  private readConfig(): UpdateConfig | undefined {
    const saved = readJson(this.configFile)
    if (saved === undefined) return undefined
    return this.validateConfig(saved)
  }

  private validateConfig(value: unknown): UpdateConfig {
    if (!isConfig(value)) throw new ApiError(400, 'invalid_update_config')
    const externalFeedUrl = value.externalFeedUrl ?? ''
    if (!validHttpsFeed(externalFeedUrl)) throw new ApiError(400, 'invalid_update_feed_url')
    return { ...value }
  }

  save(value: unknown) {
    const config = this.validateConfig(value)
    atomicWrite(this.configFile, JSON.stringify(config, null, 2) + '\n')
    return this.manifest()
  }

  private async hosted(): Promise<Candidate | undefined> {
    let dir: string
    try { dir = await directoryWithin(this.dataDir, 'updates') }
    catch (error) {
      if ((error as NodeJS.ErrnoException).code === 'ENOENT') return undefined
      throw error
    }
    const manifest = await readOptional(join(dir, 'manifest.json'), dir)
    if (manifest === undefined) return undefined
    const value = parseJson(manifest)
    if (!isHosted(value) || (value.minSupportedCode ?? 0) > value.versionCode)
      throw new Error('Invalid hosted manifest')
    return { ...value, dir, source: 'hosted' }
  }

  private async built(variant: 'release' | 'debug'): Promise<Candidate | undefined> {
    const dir = await directoryWithin(this.androidDir, join('app/build/outputs/apk', variant))
    const apkFile = 'app-' + variant + '.apk'
    const metadata = await readOptional(join(dir, 'output-metadata.json'), dir)
    let version: unknown
    if (metadata !== undefined) {
      const value = parseJson(metadata) as { elements?: { outputFile?: string }[] } | null
      if (Array.isArray(value?.elements)) version = value.elements.find(row => row?.outputFile === apkFile)
    }
    if (!isVersion(version)) {
      const gradle = await readOptional(join(this.androidDir, 'app/build.gradle'))
      if (gradle === undefined) return undefined
      version = {
        versionCode: Number(/^\s*versionCode\s*(?:=\s*)?(\d+)\b/m.exec(gradle)?.[1]),
        versionName: /^\s*versionName\s*(?:=\s*)?["']([^"'\r\n]+)["']/m.exec(gradle)?.[1],
      }
    }
    if (!isVersion(version)) return undefined
    return { versionCode: version.versionCode, versionName: version.versionName, dir, apkFile, source: variant }
  }

  private async resolveApk(candidate: Candidate) {
    const { apkFile, dir } = candidate
    if (basename(apkFile) !== apkFile || /[:/\\\p{Cc}]/u.test(apkFile) || extname(apkFile).toLowerCase() !== '.apk')
      throw new Error('Invalid APK filename')
    const path = await realpath(join(dir, apkFile))
    if (!inside(dir, path) || extname(path).toLowerCase() !== '.apk') throw new Error('Redirected APK')
    const file = await open(path, 'r')
    try {
      const stat = await file.stat()
      if (!stat.isFile() || stat.size < 1 || stat.size > maxApkSize) throw new Error('Invalid APK size')
      const key = fileKey(path, stat)
      if (await realpath(path) !== path || fileKey(path, await statPath(path)) !== key) throw new Error('APK path changed')
      if (this.digest?.key !== key) {
        const sha256 = hashFile(file, stat.size).catch(error => {
          if (this.digest?.key === key) delete this.digest
          throw error
        })
        this.digest = { key, sha256 }
      }
      const sha256 = await this.digest.sha256
      if (fileKey(path, await file.stat()) !== key) throw new Error('APK changed')
      return {
        file, sha256, sizeBytes: stat.size, candidate,
        publishedAt: candidate.publishedAt ?? stat.mtime.toISOString(),
      }
    } catch (error) {
      await file.close()
      throw error
    }
  }

  private async findApk() {
    try {
      const explicit = await this.hosted()
      if (explicit) return await this.resolveApk(explicit)
    } catch { return undefined }
    for (const variant of ['release', 'debug'] as const) {
      try {
        const candidate = await this.built(variant)
        if (candidate) return await this.resolveApk(candidate)
      } catch { /* Skip missing or invalid build outputs. */ }
    }
    return undefined
  }

  async manifest() {
    const config = this.readConfig()
    const externalFeedUrl = config?.externalFeedUrl || (config?.disableDefaultFeed ? '' : this.remoteFeed() || DEFAULT_EXTERNAL_FEED_URL)
    const apk = await this.findApk()
    await apk?.file.close()
    return {
      available: !!apk, versionCode: apk?.candidate.versionCode ?? null, versionName: apk?.candidate.versionName ?? null,
      minSupportedCode: apk?.candidate.minSupportedCode ?? 0, sha256: apk?.sha256 ?? null,
      sizeBytes: apk?.sizeBytes ?? 0, releaseNotes: config?.releaseNotes ?? apk?.candidate.releaseNotes ?? '',
      downloadPath, externalFeedUrl, publishedAt: apk?.publishedAt ?? null, source: apk?.candidate.source ?? null,
    }
  }

  async download() {
    const apk = await this.findApk()
    if (!apk) throw new ApiError(404, 'apk_unavailable')
    try {
      return {
        stream: apk.file.createReadStream({ start: 0, end: apk.sizeBytes - 1 }),
        sha256: apk.sha256, sizeBytes: apk.sizeBytes,
      }
    } catch (error) {
      await apk.file.close()
      throw error
    }
  }
}
