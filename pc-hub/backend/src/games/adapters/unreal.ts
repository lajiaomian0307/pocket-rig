import { createHash, randomUUID } from 'node:crypto'
import { existsSync, linkSync, lstatSync, readFileSync, realpathSync, unlinkSync } from 'node:fs'
import { basename, isAbsolute, join, resolve } from 'node:path'
import { ApiError, atomicWrite } from '../../core.js'
import type { GameEntry } from '../index.js'
import type { GameConfigAdapter, StreamRenderTarget } from './index.js'

const adapterId = 'unreal-ini'
const filename = 'GameUserSettings.ini'
const digest = (bytes: Buffer) => createHash('sha256').update(bytes).digest('hex')
function backupPath(dir: string, id: string) {
  if (!/^[\w-]{1,100}$/.test(id)) throw new ApiError(400, 'invalid_game_id')
  return join(dir, id + '.json')
}

function safeTarget(path: string) {
  if (!isAbsolute(path) || /^[\\/]{2}/.test(path) || /(^|[\\/])\.\.([\\/]|$)/.test(path) ||
      /[:\0\r\n]/.test(path.replace(/^[a-z]:/i, '')) || basename(path) !== filename) return false
  try {
    const info = lstatSync(path)
    return info.isFile() && info.nlink === 1 && info.size <= 4_194_304 &&
      realpathSync.native(path).toLowerCase() === resolve(path).toLowerCase()
  } catch { return false }
}

function readBackup(path: string, gameId: string) {
  const saved = JSON.parse(readFileSync(path, 'utf8'))
  if (saved.gameId !== gameId || saved.adapterId !== adapterId || typeof saved.targetPath !== 'string' ||
      typeof saved.originalBase64 !== 'string') throw Error('Invalid Unreal backup')
  const original = Buffer.from(saved.originalBase64, 'base64')
  if (digest(original) !== saved.originalSha256) throw Error('Invalid Unreal backup hash')
  return { original, targetPath: saved.targetPath }
}

function patchIni(source: string, { width, height, fps }: StreamRenderTarget) {
  if (![width, height, fps].every(Number.isInteger) || width % 2 || height % 2 ||
      width < 640 || width > 3840 || height < 360 || height > 2160 || fps < 30 || fps > 240)
    throw new ApiError(400, 'invalid_render_target')
  const values = {
    ResolutionSizeX: String(width), ResolutionSizeY: String(height),
    LastUserConfirmedResolutionSizeX: String(width), LastUserConfirmedResolutionSizeY: String(height),
    FullscreenMode: '1', FrameRateLimit: fps + '.000000',
  }
  const lines = source.split(/(?<=\n)/)
  const section = /^\s*\[\/Script\/[\w]+\.[\w]*GameUserSettings\s*\][ \t]*(?:[;#].*)?\s*$/i
  const matches = lines.flatMap((line, i) => section.test(line) ? [i] : [])
  if (matches.length !== 1) throw Error('Ambiguous Unreal settings section')
  const start = matches[0]!
  let end = start + 1
  for (; end < lines.length && !/^\s*\[/.test(lines[end]!); end++) {
    const line = lines[end]!
    lines[end] = line.replace(/^([ \t]*)(\w+)([ \t]*=[ \t]*)([^;#\r\n]*?)([ \t]*(?:[;#][^\r\n]*)?\r?\n?)$/,
      (match, indent: string, key: string, equals: string, _value, suffix: string) => {
        const name = Object.keys(values).find(k => k.toLowerCase() === key.toLowerCase()) as keyof typeof values | undefined
        return name ? indent + key + equals + values[name] + suffix : match
      })
  }
  const edited = lines.slice(start + 1, end).join('')
  const nl = source.includes('\r\n') ? '\r\n' : '\n'
  const missing = Object.entries(values).filter(([key]) => !new RegExp('^[ \\t]*' + key + '[ \\t]*=', 'im').test(edited))
  if (missing.length) lines.splice(end, 0, (lines[end - 1]!.endsWith('\n') ? '' : nl) +
    missing.map(([key, value]) => key + '=' + value + nl).join(''))
  return lines.join('')
}

function patchBytes(original: Buffer, target: StreamRenderTarget) {
  const utf16 = original[0] === 0xff && original[1] === 0xfe || original[0] === 0xfe && original[1] === 0xff
  const bigEndian = utf16 && original[0] === 0xfe
  const offset = utf16 ? 2 : original.subarray(0, 3).equals(Buffer.from([0xef, 0xbb, 0xbf])) ? 3 : 0
  const bytes = Buffer.from(original.subarray(offset))
  if (bigEndian) bytes.swap16()
  const encoding = utf16 ? 'utf16le' : 'utf8'
  const text = bytes.toString(encoding)
  if (!Buffer.from(text, encoding).equals(bytes) || text.includes('\0')) throw Error('Unsupported Unreal INI encoding')
  const output = Buffer.from(patchIni(text, target), encoding)
  return Buffer.concat([original.subarray(0, offset), bigEndian ? output.swap16() : output])
}

export class UnrealIniAdapter implements GameConfigAdapter {
  readonly id = adapterId
  readonly displayName = 'Unreal Engine'
  constructor(private readonly localAppData = process.env.LOCALAPPDATA) {}

  detect(game: GameEntry) {
    if (!isAbsolute(game.workingDir) || /(^|[\\/])\.\.([\\/]|$)/.test(game.workingDir) ||
        !isAbsolute(game.executable)) return null
    const names = [game.name, basename(game.workingDir),
      basename(game.executable).replace(/(?:-Win(?:32|64)-Shipping)?\.exe$/i, '')]
    const roots = [game.workingDir]
    const project = /^(.*)[\\/]Binaries[\\/]Win(?:32|64)$/i.exec(game.workingDir)?.[1]
    if (project) { roots.push(project); names.push(basename(project)) }
    if (this.localAppData && isAbsolute(this.localAppData)) {
      for (const name of names) {
        for (const candidate of [name, name.replace(/\s+/g, '')]) {
          if (candidate && candidate !== '.' && candidate !== '..' &&
              !/[/\\:\0\r\n]/.test(candidate)) roots.push(join(this.localAppData, candidate))
        }
      }
    }
    const matches = new Map<string, string>()
    for (const root of roots) {
      for (const platform of ['WindowsNoEditor', 'Windows']) {
        const target = join(root, 'Saved', 'Config', platform, filename)
        if (safeTarget(target)) matches.set(target.toLowerCase(), target)
      }
    }
    return matches.size === 1 ? { targetPath: matches.values().next().value! } : null
  }

  async apply(game: GameEntry, target: StreamRenderTarget, dir: string) {
    const found = this.detect(game)
    if (!found) return { applied: false, reason: 'unsupported' }
    const { targetPath } = found
    const path = backupPath(dir, game.id)
    const saved = existsSync(path) ? readBackup(path, game.id) : null
    if (saved && saved.targetPath !== targetPath) throw Error('Unreal backup mismatch')
    const original = saved?.original ?? readFileSync(targetPath)
    const patched = patchBytes(original, target)
    if (!saved) {
      const tmp = path + '.' + randomUUID()
      atomicWrite(tmp, JSON.stringify({
        gameId: game.id, adapterId, targetPath, originalBase64: original.toString('base64'),
        originalSha256: digest(original), createdAt: Date.now(),
      }))
      try { linkSync(tmp, path) } finally { unlinkSync(tmp) }
    }
    atomicWrite(targetPath, patched)
    return { applied: true, adapterId, appliedSettings: {
      outputRes: target.width + 'x' + target.height, fps: target.fps, borderlessFullscreen: true,
    } }
  }

  async restore(gameId: string, dir: string) {
    const path = backupPath(dir, gameId)
    const { targetPath, original } = readBackup(path, gameId)
    if (!safeTarget(targetPath)) throw Error('Unsafe Unreal backup target')
    atomicWrite(targetPath, original)
    if (digest(readFileSync(targetPath)) !== digest(original)) throw Error('Unreal restore failed')
    unlinkSync(path)
    return { restored: true }
  }
}
