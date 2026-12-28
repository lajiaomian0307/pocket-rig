import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import Fastify from 'fastify'
import { afterEach, expect, it, vi } from 'vitest'

const directories: string[] = []
function temp() {
  const directory = mkdtempSync(join(tmpdir(), 'gc-packaged-paths-'))
  directories.push(directory)
  return directory
}

afterEach(() => {
  vi.unstubAllEnvs()
  vi.resetModules()
  for (const directory of directories.splice(0)) rmSync(directory, { recursive: true, force: true })
})

it('resolves scripts and schemas from GC_ROOT_DIR and defaults to the source root', async () => {
  vi.stubEnv('GC_ROOT_DIR', '')
  const source = await import('../src/core.js')
  expect(source.root).toBe(resolve(import.meta.dirname, '../../..'))

  const directory = temp()
  const schemas = join(directory, 'shared/schemas')
  mkdirSync(schemas, { recursive: true })
  writeFileSync(join(schemas, 'fixture.schema.json'), '{"type":"boolean"}')
  vi.stubEnv('GC_ROOT_DIR', directory)
  vi.resetModules()
  const packaged = await import('../src/core.js')
  expect(packaged.root).toBe(directory)
  expect(packaged.scripts).toBe(join(directory, 'scripts'))
  expect(packaged.schema('fixture')).toEqual({ type: 'boolean' })
})

it('serves the GC_UI_DIR build and honors an explicit UI directory', async () => {
  const packaged = temp()
  const explicit = temp()
  writeFileSync(join(packaged, 'index.html'), '<title>PocketRig</title>')
  writeFileSync(join(explicit, 'index.html'), '<title>Fixture</title>')
  writeFileSync(join(packaged, 'bundle.js'), 'console.log("PocketRig")')
  vi.stubEnv('GC_UI_DIR', packaged)
  const { installUI } = await import('../src/ui.js')
  const app = Fastify()
  const override = Fastify()
  try {
    installUI(app)
    installUI(override, explicit)
    expect((await app.inject('/')).body).toBe('<title>PocketRig</title>')
    expect((await app.inject('/bundle.js')).body).toBe('console.log("PocketRig")')
    expect((await override.inject('/')).body).toBe('<title>Fixture</title>')
  } finally {
    await Promise.all([app.close(), override.close()])
  }
})
