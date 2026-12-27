import { copyFileSync } from 'node:fs'
import { execFileSync } from 'node:child_process'
import { existsSync, readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import { ajv, powershell, schema } from '../src/core.js'
import { Games } from '../src/games/index.js'
import { parseSource, readShortcut, selectSource } from '../src/games/windows.js'
import { base, fixture, pair, remoteAddress, temp } from './fixture.js'

describe('Windows import', () => {
  it.runIf(process.platform === 'win32')('reads isolated shortcut, caches PNG and serves it to the paired device', async () => {
    const path = temp()
    const shortcut = join(path, 'Longshot.lnk')
    const target = join(path, 'LongshotLauncher.exe')
    copyFileSync(join(process.env.SystemRoot!, 'System32', 'notepad.exe'), target)
    execFileSync('powershell.exe', ['-NoProfile', '-Command',
      '$l=(New-Object -ComObject WScript.Shell).CreateShortcut($env:GC_LINK); $l.TargetPath=$env:GC_TARGET; $l.WorkingDirectory=$env:GC_DIR; $l.Arguments="--play isolated"; $l.Save()'],
    { windowsHide: true, env: { ...process.env, GC_LINK: shortcut, GC_TARGET: target, GC_DIR: path } })
    const { app, cfg } = fixture()
    const before = readFileSync(shortcut)
    expect(selectSource(path)).toBe(shortcut)
    const link = await readShortcut(shortcut)
    expect(link.TargetPath).toBe(join(path, 'LongshotLauncher.exe'))
    expect(link.WorkingDirectory).toBe(path)
    expect(link.Arguments).toBe('--play isolated')
    const scan = JSON.parse(await powershell('windows-bridge.ps1', {}, ['scan-shortcuts'], JSON.stringify([shortcut])))
    expect(scan).toEqual([{ path: shortcut, executable: target, workingDir: path }])
    const start = await app.inject({ method: 'POST', url: base + '/games/import', payload: { path } })
    expect(start.statusCode).toBe(200)
    const game = start.json()
    expect(ajv.validate(schema('game-entry'), game)).toBe(true)
    expect(game).toMatchObject({ sourcePath: shortcut, sourceType: 'lnk', args: link.Arguments,
      executable: link.TargetPath, workingDir: path, defaultLayoutId: 'preset_longshot_default' })
    const cached = readFileSync(join(cfg.dataDir, 'icons', game.id + '.png'))
    expect(cached.subarray(0, 8).toString('hex')).toBe('89504e470d0a1a0a')
    const games = (await app.inject(base + '/games')).json()
    const headers = await pair(app)
    const response = await app.inject({ url: games[0].iconUrl, remoteAddress, headers })
    expect(response.headers['content-type']).toContain('image/png')
    expect(response.rawPayload).toEqual(cached)
    expect((await app.inject(base + '/layouts/' + game.id)).json().layoutId).toBe('preset_longshot_default')
    const duplicate = await app.inject({ method: 'POST', url: base + '/games/import', payload: { path: shortcut } })
    expect(duplicate.json().id).toBe(game.id)
    expect(new Games(cfg.dataDir, cfg.apolloDir).list()).toEqual([game])
    expect(readFileSync(shortcut)).toEqual(before)
  })

  it('retains quoted arguments, Unicode and explicit working directory', async () => {
    const dir = temp()
    const target = join(dir, '汉字 & test.exe')
    const args = '--play "D:\\游戏 空格\\data" --profile "中文" --launcher-home "."'
    const file = join(dir, '中文 & 启动.lnk')
    const got = await parseSource(file, async () => ({
      TargetPath: target, Arguments: args, WorkingDirectory: dir, IconLocation: '"' + target + '",0',
    }))
    expect(got).toEqual({ name: '中文 & 启动', sourcePath: file, sourceType: 'lnk',
      executable: target, args, workingDir: dir, iconLocation: target })
  })

  it('prioritizes matching .lnk, handles missing icons and rejects untrusted paths', async () => {
    const dir = temp()
    const exe = join(dir, 'launcher.exe')
    writeFileSync(exe, 'dummy')
    expect(selectSource(dir)).toBe(exe)
    const file = join(dir, '中文.lnk')
    writeFileSync(file, 'dummy')
    expect(selectSource(dir)).toBe(file)
    expect(() => selectSource('\\\\remote\\app.exe')).toThrow('invalid_local_path')
    const library = new Games(temp(), temp(), async () => { throw Error('no icon') })
    const game = await library.import(exe)
    expect(game.iconPath).toBeNull()
    expect(game.args).toBe('')
    expect(game.workingDir).toBe(dir)
    expect(() => library.getIcon(game.id)).toThrow('icon_unavailable')
  })

  it('persists edits, syncs and removes only the managed app on request', async () => {
    const { app, cfg } = fixture()
    const file = join(temp(), 'A B.exe')
    writeFileSync(file, '')
    const imported = await app.inject({ method: 'POST', url: base + '/games/import', payload: { path: file } })
    const game = imported.json()
    const url = base + '/games/' + game.id
    expect((await app.inject({ method: 'PATCH', url, payload: { executable: 'other.exe' } })).statusCode).toBe(400)
    const patch = { name: '新名', args: '--profile "a b"', useVirtualDisplay: false }
    const edited = await app.inject({ method: 'PATCH', url, payload: patch })
    expect(edited.json()).toMatchObject({ ...patch, apolloAppName: patch.name })
    expect((await app.inject({ method: 'POST', url: base + '/games/sync-apollo' })).json().managed).toBe(1)
    const apps = () => JSON.parse(readFileSync(join(cfg.apolloDir, 'apps.json'), 'utf8')).apps
    expect(apps()[0].detached).toEqual(['"' + file + '" ' + patch.args])
    expect((await app.inject({ method: 'DELETE', url: url + '?syncApollo=true' })).statusCode).toBe(204)
    expect(apps()).toEqual([])
    expect((await app.inject(base + '/games')).json()).toEqual([])
    expect(existsSync(file)).toBe(true)
  })
})
