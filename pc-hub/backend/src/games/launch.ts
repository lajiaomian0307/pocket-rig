import { spawn } from 'node:child_process'
import { statSync } from 'node:fs'
import { basename } from 'node:path'
import type { GameEntry } from './index.js'
import { localPath } from './windows.js'
import { ApiError } from '../core.js'

export async function launchGame(game: GameEntry) {
  const exe = localPath(game.executable)
  const cwd = localPath(game.workingDir)
  if (!/\.exe$/i.test(exe) || /^(cmd|powershell|pwsh|mshta|wscript|cscript|rundll32)\.exe$/i.test(basename(exe))
    || /[\0\r\n]/.test(game.args) || !statSync(exe, { throwIfNoEntry: false })?.isFile()
    || !statSync(cwd, { throwIfNoEntry: false })?.isDirectory()) {
    throw new ApiError(400, 'invalid_game_target')
  }
  // WScript.Shell returns the raw Windows command line. Pass it directly to
  // CreateProcess without a command interpreter or a lossy split on spaces.
  const env = { ...process.env }
  delete env.ELECTRON_RUN_AS_NODE
  const child = spawn(exe, game.args ? [game.args] : [], {
    env,
    cwd, shell: false, detached: true, stdio: 'ignore',
    windowsVerbatimArguments: true, argv0: '"' + exe + '"',
  })
  await new Promise<void>((resolve, reject) => {
    child.once('error', () => reject(new ApiError(422, 'launch_failed')))
    child.once('spawn', () => { child.unref(); resolve() })
  })
}
