import { execFile } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { existsSync, mkdirSync, readFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import type { ApolloClient } from './client.js'
import { ApiError, powershell, root } from '../core.js'

export interface ApolloStatusInfo {
  runtimeMode: import('./supervisor.js').RuntimeMode
  enginePid: number | null
  credentialsConfigured: boolean
  configDir: string
  managedReady: boolean
  hasExistingState: boolean
  binaryPath: string | null
  elevated: boolean
  virtualDisplayApiAvailable: boolean | null
  lastVirtualDisplayError: string | null
  nonAsciiDevices: Array<import('./isolation.js').NonAsciiDeviceDiag>
}

export type BootstrapResult =
  | { mode: 'managed'; ready: boolean; initialized: boolean; reason?: 'apollo_unreachable' }
  | { mode: 'external_auth_needed'; ready: false; reason: 'existing_credentials_need_bind' }

export interface BootstrapExecOptions {
  binaryPath: string
  configDir: string
  credentialFile: string
  username: string
  password: string
}

export type BootstrapExec = (options: BootstrapExecOptions) => Promise<void>

export function defaultApolloRoots(env = process.env): string[] {
  const base = env.ProgramFiles || 'C:\\Program Files'
  const roots = [root, base, env['ProgramFiles(x86)'], env.LOCALAPPDATA]
    .filter((item): item is string => Boolean(item))
    .map(item => resolve(item, 'Apollo'))
  roots.splice(1, 0, join(root, 'runtime/engine'))
  return roots
}

export function findApolloBinary(apolloConfigDir: string, roots: string[] = defaultApolloRoots()): string | null {
  const candidates = [
    join(dirname(apolloConfigDir), 'sunshine.exe'),
    join(apolloConfigDir, 'sunshine.exe'),
    ...roots.map(dir => join(dir, 'sunshine.exe')),
  ]
  for (const file of new Set(candidates.map(p => resolve(p)))) {
    if (existsSync(file)) return file
  }
  return null
}

export function hasExistingApolloState(apolloConfigDir: string): boolean {
  const stateFile = join(apolloConfigDir, 'sunshine_state.json')
  if (!existsSync(stateFile)) return false
  try {
    const raw = readFileSync(stateFile, 'utf8').replace(/^\uFEFF/, '').trim()
    if (!raw) return false
    const doc = JSON.parse(raw) as { username?: unknown; root?: { username?: unknown } } | null
    if (!doc || typeof doc !== 'object') return true
    const topUser = typeof doc.username === 'string' && doc.username.trim().length > 0
    const rootUser = typeof doc.root?.username === 'string' && doc.root.username.trim().length > 0
    return topUser || rootUser
  } catch {
    // Fail closed if an existing state file cannot be parsed so user data is never overwritten.
    return true
  }
}

function runSunshineCreds(binaryPath: string, username: string, password: string, confPath: string): Promise<void> {
  const env = { ...process.env }
  delete env.ELECTRON_RUN_AS_NODE
  return new Promise((resolvePromise, reject) => {
    execFile(
      binaryPath,
      ['--creds', username, password, confPath],
      { cwd: dirname(binaryPath), env, windowsHide: true, timeout: 15_000 },
      error => (error ? reject(new Error('Apollo credential initialization failed')) : resolvePromise()),
    )
  })
}

export const defaultBootstrapExec: BootstrapExec = async ({
  binaryPath, configDir, credentialFile, username, password,
}) => {
  mkdirSync(configDir, { recursive: true })
  mkdirSync(dirname(credentialFile), { recursive: true })
  const confPath = join(configDir, 'sunshine.conf')
  await runSunshineCreds(binaryPath, username, password, confPath)
  await powershell(
    'windows-bridge.ps1',
    { GC_INPUT_FILE: credentialFile },
    ['save-credential'],
    JSON.stringify({ username, password }),
  )
  // Best-effort NVIDIA NVENC + HEVC Main10 recommendation if an NVIDIA discrete GPU is present.
  await powershell('windows-bridge.ps1', { GC_APOLLO_CONFIG_DIR: configDir }, ['apply-nvenc']).catch(() => undefined)
}

export async function bootstrapCore(options: {
  apollo: ApolloClient
  apolloDir: string
  credentialFile: string
  apolloRoots?: string[] | undefined
  exec?: BootstrapExec | undefined
}): Promise<{ result: BootstrapResult; verified?: boolean }> {
  const { apollo, apolloDir, credentialFile, apolloRoots, exec = defaultBootstrapExec } = options

  // Scenario A: DPAPI credentials already exist — verify and never overwrite existing configuration.
  if (existsSync(credentialFile)) {
    try {
      if (await apollo.verify?.()) {
        return { result: { mode: 'managed', ready: true, initialized: false }, verified: true }
      }
      return {
        result: { mode: 'external_auth_needed', ready: false, reason: 'existing_credentials_need_bind' },
        verified: false,
      }
    } catch {
      return { result: { mode: 'managed', ready: false, initialized: false, reason: 'apollo_unreachable' } }
    }
  }

  // Scenario C: Apollo state already contains a manually configured account, not yet bound in DPAPI.
  if (hasExistingApolloState(apolloDir)) {
    return {
      result: { mode: 'external_auth_needed', ready: false, reason: 'existing_credentials_need_bind' },
      verified: false,
    }
  }

  // Scenario B: Brand-new / uninitialized Apollo state — generate strong internal credentials silently.
  const binaryPath = findApolloBinary(apolloDir, apolloRoots)
  if (!binaryPath) throw new ApiError(409, 'apollo_not_installed')

  const username = 'gc_core_' + randomBytes(4).toString('hex')
  const password = randomBytes(32).toString('base64url')
  try {
    await exec({ binaryPath, configDir: apolloDir, credentialFile, username, password })
  } catch {
    throw new ApiError(500, 'bootstrap_failed')
  }
  return { result: { mode: 'managed', ready: true, initialized: true }, verified: true }
}
