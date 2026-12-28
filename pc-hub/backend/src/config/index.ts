import { existsSync } from 'node:fs'
import { hostname } from 'node:os'
import { join, resolve } from 'node:path'
import { root } from '../core.js'

export interface Config {
  host: string
  hostName: string
  port: number
  tlsPort: number
  dataDir: string
  apolloDir: string
  managedEngine: boolean
  mdns: boolean
}

export function config(env = process.env): Config {
  const base = env.ProgramFiles || 'C:\\Program Files'
  // Never treat a standalone Sunshine installation as an Apollo write target.
  const paths = [root, base, env['ProgramFiles(x86)'], env.LOCALAPPDATA]
    .filter((path): path is string => !!path)
    .map(path => join(path, 'Apollo/config'))
  paths.splice(1, 0, join(root, 'runtime/engine/config'))
  const auto = paths.find(p => existsSync(join(p, 'apps.json')) || existsSync(join(p, 'sunshine.conf')))
    ?? paths.find(p => existsSync(p) || existsSync(join(p, '../sunshine.exe')))
  const port = Number(env.GC_PORT ?? 19527)
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('Invalid GC_PORT')
  const tlsPort = Number(env.GC_TLS_PORT ?? (env.NODE_ENV === 'test' ? 0 : port + 1))
  if (!Number.isInteger(tlsPort) || tlsPort < 0 || tlsPort > 65535 || tlsPort === port)
    throw new Error('Invalid GC_TLS_PORT')
  const defaultApollo = join(base, 'Apollo/config')
  return {
    host: env.GC_HOST || '0.0.0.0',
    hostName: env.GC_HOST_NAME || hostname(),
    port,
    tlsPort,
    dataDir: resolve(env.GC_DATA_DIR || join(root, 'data/runtime')),
    apolloDir: resolve(env.GC_APOLLO_CONFIG_DIR || auto || defaultApollo),
    managedEngine: env.GC_MANAGED_ENGINE !== '0' && env.NODE_ENV !== 'test',
    mdns: env.GC_MDNS !== '0' && env.NODE_ENV !== 'test',
  }
}
