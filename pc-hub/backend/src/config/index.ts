import { existsSync } from 'node:fs'
import { hostname } from 'node:os'
import { join, resolve } from 'node:path'
import { root } from '../core.js'

export interface Config {
  host: string
  hostName: string
  port: number
  dataDir: string
  apolloDir: string
  mdns: boolean
}

export function config(env = process.env): Config {
  const base = env.ProgramFiles || 'C:\\Program Files'
  // Never treat a standalone Sunshine installation as an Apollo write target.
  const paths = [base, env['ProgramFiles(x86)'], env.LOCALAPPDATA, root]
    .filter((path): path is string => !!path)
    .map(path => join(path, 'Apollo/config'))
  const auto = paths.find(p => existsSync(join(p, 'apps.json')) || existsSync(join(p, 'sunshine.conf')))
    ?? paths.find(p => existsSync(p))
  const port = Number(env.GC_PORT ?? 19527)
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('Invalid GC_PORT')
  return {
    host: env.GC_HOST || '0.0.0.0',
    hostName: env.GC_HOST_NAME || hostname(),
    port,
    dataDir: resolve(env.GC_DATA_DIR || join(root, 'data/runtime')),
    apolloDir: resolve(env.GC_APOLLO_CONFIG_DIR || auto || paths[0]!),
    mdns: env.GC_MDNS !== '0' && env.NODE_ENV !== 'test',
  }
}
