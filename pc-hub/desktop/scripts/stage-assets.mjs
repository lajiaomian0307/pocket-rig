import { execFileSync } from 'node:child_process'
import { copyFileSync, cpSync, existsSync, lstatSync, mkdirSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { basename, join, relative, resolve } from 'node:path'

const desktop = resolve(import.meta.dirname, '..')
const hub = resolve(desktop, '..')
const repo = resolve(hub, '..')
const stage = join(desktop, 'stage')
const assets = join(stage, 'app-assets')
const install = join(stage, 'install')
const runtimeScripts = [
  'windows-bridge.ps1', 'windows-common.ps1', 'windows-display.cs',
  'doctor-windows.ps1', 'setup-apollo.ps1', 'setup-autostart.ps1',
  'relaunch-elevated.ps1', 'create-desktop-shortcut.ps1', 'init-pc-environment.ps1',
]

const excluded = /^(?:\.|@game-connector$|longshot|(?:__)?tests?(?:__)?$|fixtures$|benchmarks?$|sunshine_state\.json$)|\.(?:test|spec)\.[^.]+$|\.(?:dpapi|bak|log|apk|exe|pem|key|pfx|p12|crt|jks|keystore)$|(?:credentials|token).*\.json$/i

function copy(source, target) {
  mkdirSync(resolve(target, '..'), { recursive: true })
  cpSync(source, target, {
    recursive: true,
    filter: path => !excluded.test(basename(path)) && !lstatSync(path).isSymbolicLink() &&
      !/^(data|apollo)$/i.test(basename(path)),
  })
}

if (process.platform !== 'win32' || process.arch !== 'x64') {
  throw new Error('Run dist:win with x64 Node.js on Windows.')
}
if (existsSync(stage) && lstatSync(stage).isSymbolicLink()) {
  throw new Error('The staging directory must not be a symbolic link.')
}
rmSync(stage, { recursive: true, force: true })

try {
  // Install from the workspace lock into disposable storage, selecting only the backend.
  for (const file of ['package.json', 'package-lock.json', 'backend/package.json',
    'frontend/package.json', 'desktop/package.json']) {
    copy(join(hub, file), join(install, file))
  }
  execFileSync(process.execPath, [process.env.npm_execpath, 'ci', '--workspace=backend',
    '--include-workspace-root=false', '--omit=dev', '--ignore-scripts', '--no-audit', '--no-fund'],
  { cwd: install, stdio: 'inherit' })

  const backend = join(assets, 'backend')
  // TypeScript leaves obsolete files in dist after a source file is removed.
  // Select only the JavaScript emitted for current runtime sources.
  const source = join(hub, 'backend/src')
  for (const file of readdirSync(source, { recursive: true, withFileTypes: true })) {
    if (!file.isFile() || !file.name.endsWith('.ts') || file.name.endsWith('.d.ts')) continue
    const emitted = join(relative(source, file.parentPath), file.name.replace(/\.ts$/, '.js'))
    copy(join(hub, 'backend/dist', emitted), join(backend, 'dist', emitted))
  }
  const { name, version, type, dependencies } = JSON.parse(readFileSync(join(hub, 'backend/package.json'), 'utf8'))
  writeFileSync(join(backend, 'package.json'), JSON.stringify({ name, version, private: true, type, dependencies }, null, 2) + '\n')
  copy(join(install, 'node_modules'), join(backend, 'node_modules'))
  const nested = join(install, 'backend/node_modules')
  if (existsSync(nested)) copy(nested, join(backend, 'node_modules'))

  copy(join(hub, 'frontend/dist'), join(assets, 'frontend'))
  for (const file of readdirSync(join(repo, 'shared/schemas'))) {
    if (file.endsWith('.schema.json')) copy(join(repo, 'shared/schemas', file), join(assets, 'shared/schemas', file))
  }
  for (const file of runtimeScripts) copy(join(repo, 'scripts', file), join(assets, 'scripts', file))
  const vendor = join(hub, 'vendor/easytier')
  if (existsSync(join(vendor, 'easytier-core.exe'))) {
    const target = join(assets, 'vendor/easytier')
    mkdirSync(target, { recursive: true })
    for (const file of ['easytier-core.exe', 'easytier-cli.exe', 'Packet.dll']) {
      const path = join(vendor, file)
      if (!lstatSync(path).isFile()) throw Error('Invalid EasyTier binary: ' + file)
      copyFileSync(path, join(target, file))
    }
  }
  copy(join(desktop, 'tray.png'), join(assets, 'tray.png'))
} finally {
  rmSync(install, { recursive: true, force: true })
}
