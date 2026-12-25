import { readdirSync, statSync } from 'node:fs'
import { basename, dirname, extname, join, resolve } from 'node:path'
import { ApiError, powershell } from '../core.js'

export interface Shortcut {
  TargetPath: string
  Arguments: string
  WorkingDirectory: string
  IconLocation: string
}

export function localPath(value: string) {
  if (!/^[a-z]:[\\/]/i.test(value) || /[\0\r\n"]/.test(value)) throw new ApiError(400, 'invalid_local_path')
  return resolve(value)
}

export async function readShortcut(path: string): Promise<Shortcut> {
  return JSON.parse(await powershell('windows-bridge.ps1', { GC_INPUT_FILE: path }, ['shortcut']))
}

export async function extractIcon(path: string) {
  const data = await powershell('windows-bridge.ps1', { GC_INPUT_FILE: path }, ['icon'])
  const png = Buffer.from(data, 'base64')
  if (png.readUInt32BE(0) !== 0x89504e47) throw new Error('Invalid icon')
  return png
}

export function selectSource(input: string) {
  const path = localPath(input)
  const info = statSync(path, { throwIfNoEntry: false })
  if (!info) throw new ApiError(404, 'missing_source')
  if (info.isFile() && /\.(lnk|exe)$/i.test(path)) return path
  if (!info.isDirectory()) throw new ApiError(400, 'unsupported_source')
  const name = basename(path).toLowerCase()
  const score = (file: string) => (/\.lnk$/i.test(file) ? 0 : 2)
    + (basename(file, extname(file)).toLowerCase() === name ? 0 : 1)
  const candidates = readdirSync(path, { withFileTypes: true })
    .filter(entry => entry.isFile() && /\.(lnk|exe)$/i.test(entry.name))
    .map(entry => entry.name)
    .sort((a, b) => score(a) - score(b) || a.localeCompare(b))
  if (!candidates[0]) throw new ApiError(404, 'no_launch_target')
  return join(path, candidates[0])
}

export async function parseSource(path: string, read = readShortcut) {
  const shortcut = /\.lnk$/i.test(path) ? await read(path) : undefined
  const executable = localPath(shortcut?.TargetPath ?? path)
  if (!/\.exe$/i.test(executable)) throw new ApiError(400, 'unsupported_target')
  return {
    name: basename(path, extname(path)),
    sourcePath: path,
    sourceType: shortcut ? 'lnk' as const : 'exe' as const,
    executable,
    args: shortcut?.Arguments ?? '',
    workingDir: localPath(shortcut?.WorkingDirectory || dirname(executable)),
    iconLocation: shortcut?.IconLocation?.replace(/,\s*-?\d+$/, '').replace(/^"|"$/g, ''),
  }
}
