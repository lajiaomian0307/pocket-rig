import { execFile } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { existsSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { Ajv } from 'ajv'
import formats from 'ajv-formats'

export const root = resolve(process.env.GC_ROOT_DIR || join(import.meta.dirname, '../../..'))
export const scripts = join(root, 'scripts')
export const ajv = new Ajv({ strict: true, strictRequired: false })
formats.default(ajv)

const contracts = new Map<string, Record<string, unknown>>()
export function schema(name: string): Record<string, unknown> {
  if (!contracts.has(name)) {
    contracts.set(name, JSON.parse(readFileSync(join(root, 'shared/schemas', name + '.schema.json'), 'utf8')))
  }
  return contracts.get(name)!
}

export class ApiError extends Error {
  constructor(readonly statusCode: number, code: string) { super(code) }
}

export function readJson(file: string): unknown {
  try { return JSON.parse(readFileSync(file, 'utf8').replace(/^\uFEFF/, '')) }
  catch (error) {
    if ((error as NodeJS.ErrnoException).code === 'ENOENT') return undefined
    throw error
  }
}

export function atomicWrite(path: string, content: string | Buffer) {
  mkdirSync(dirname(path), { recursive: true })
  const tmp = path + '.' + randomUUID() + '.tmp'
  try {
    writeFileSync(tmp, content, { flag: 'wx', mode: 0o600, flush: true })
    renameSync(tmp, path)
  } finally {
    rmSync(tmp, { force: true })
  }
}

// Keep local table updates synchronous and small: no interleaving between check and rename.
export class Table<T> {
  constructor(private readonly file: string, private readonly validate: (row: T) => boolean) {}
  read(): T[] {
    if (!existsSync(this.file)) return []
    const rows: unknown = JSON.parse(readFileSync(this.file, 'utf8'))
    if (!Array.isArray(rows) || !rows.every(this.validate)) throw new Error('Invalid table')
    return rows
  }
  write(rows: T[]) {
    if (!rows.every(this.validate)) throw new ApiError(400, 'invalid_record')
    atomicWrite(this.file, JSON.stringify(rows, null, 2) + '\n')
  }
}

// Pass external strings as environment data, never concatenate them into PowerShell source.
export async function powershell(file: string, env: NodeJS.ProcessEnv = {}, args: string[] = [],
  stdin?: string, signal?: AbortSignal, timeout = 90_000): Promise<string> {
  const exe = join(process.env.SystemRoot ?? 'C:\\Windows', 'System32/WindowsPowerShell/v1.0/powershell.exe')
  return new Promise((resolve, reject) => {
    const child = execFile(exe,
      ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', join(scripts, file), ...args],
      { env: { ...process.env, ...env }, windowsHide: true, timeout,
        maxBuffer: 4 * 1024 * 1024, ...(signal ? { signal } : {}) },
      (error, stdout) => error ? reject(new Error('PowerShell operation failed')) : resolve(stdout.trim()))
    child.stdin?.on('error', () => reject(new Error('PowerShell input failed')))
    child.stdin?.end(stdin)
  })
}
