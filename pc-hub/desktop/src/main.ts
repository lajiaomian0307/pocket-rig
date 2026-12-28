import { app, BrowserWindow, dialog, ipcMain, Menu, nativeImage, screen, shell, Tray, type IpcMainInvokeEvent } from 'electron'
import { fork, type ChildProcess } from 'node:child_process'
import { existsSync } from 'node:fs'
import { join } from 'node:path'
import { allowedExternal, allowedPage } from './policy'
import { smokeWave1 } from './smoke-wave1'

const smoke = process.argv.includes('--gc-smoke')
const assetsDir = app.isPackaged ? join(process.resourcesPath, 'app-assets') : undefined
const backendFile = assetsDir ? join(assetsDir, 'backend/dist/server.js') : join(__dirname, '../../backend/dist/server.js')
const uiDir = assetsDir ? join(assetsDir, 'frontend') : join(__dirname, '../../frontend/dist')
const iconPath = assetsDir ? join(assetsDir, 'tray.png') : join(__dirname, '../tray.png')
const port = Number(process.env.GC_PORT || 19527)
const host = process.env.GC_HOST || '0.0.0.0'
const loopback = host === '::1' || host === '::' ? '[::1]' : host === 'localhost' ? host : '127.0.0.1'
const origin = 'http://' + loopback + ':' + port
let main: BrowserWindow | undefined
let tray: Tray | undefined
let backend: ChildProcess | undefined
let quitting = false
let closed = false
let failed = false
if (smoke && process.env.GC_DATA_DIR) app.setPath('userData', join(process.env.GC_DATA_DIR, 'electron'))

function fail(message: string) {
  if (quitting) return
  failed = true
  if (smoke) console.error(message)
  else dialog.showErrorBox('Game Connector', message)
  app.quit()
}

function startBackend() {
  if (!['127.0.0.1', '0.0.0.0', '::', '::1', 'localhost'].includes(host)) {
    throw Error('桌面模式要求后端可通过回环访问，请检查 GC_HOST。')
  }
  if (!existsSync(backendFile) || !existsSync(join(uiDir, 'index.html'))) {
    throw Error('缺少构建产物，请先运行 npm run build。')
  }
  return new Promise<void>((resolve, reject) => {
    const child = fork(backendFile, [], {
      execPath: process.execPath, windowsHide: true,
      env: { ...process.env, ELECTRON_RUN_AS_NODE: '1', GC_PORT: String(port), GC_HOST: host,
        ...(assetsDir ? { GC_ROOT_DIR: assetsDir, GC_UI_DIR: uiDir,
          GC_DATA_DIR: process.env.GC_DATA_DIR || join(app.getPath('userData'), 'runtime') } : {}),
        ...(smoke && process.env.GC_DATA_DIR ? { LOCALAPPDATA: process.env.GC_DATA_DIR } : {}) },
      stdio: ['ignore', 'ignore', 'ignore', 'ipc'],
    })
    backend = child
    const timer = setTimeout(() => reject(Error('Companion 启动超时。')), 30000)
    let ready = false
    child.once('message', (message: { type: string; port: number }) => {
      if (message.type !== 'ready' || message.port !== port) return
      ready = true
      clearTimeout(timer)
      resolve()
    })
    child.once('error', () => { clearTimeout(timer); reject(Error('无法启动 Companion。')) })
    child.once('exit', () => {
      clearTimeout(timer)
      backend = undefined
      if (quitting) return
      if (ready) fail('Companion 意外退出。')
      else reject(Error('Companion 启动失败，请检查端口 ' + port + ' 和数据目录权限。'))
    })
  })
}

async function stopBackend() {
  const child = backend
  if (!child || child.exitCode !== null) return
  await new Promise<void>(resolve => {
    const timer = setTimeout(() => { failed = true; child.kill() }, 12000)
    child.once('exit', () => { clearTimeout(timer); resolve() })
    if (child.connected) child.send('shutdown', error => { if (error) child.kill() })
    else child.kill()
  })
}

function present(pair = false) {
  if (!main || main.isDestroyed() || quitting) return
  if (pair) void main.loadURL(origin + '/#pair')
  if (main.isMinimized()) main.restore()
  if (!smoke) { main.show(); main.focus() }
}

let trayBusy = false
async function runTrayAction(action: 'display/restore' | 'apollo/restart') {
  if (smoke || quitting || trayBusy || !backend?.connected) return
  trayBusy = true
  const restore = action === 'display/restore'
  try {
    const res = await fetch(origin + '/api/v1/' + action, {
      method: 'POST', redirect: 'error', signal: AbortSignal.timeout(30000),
    })
    if (!res.ok) throw Error('request failed')
    const status = await res.json() as { ok?: boolean; restarted?: boolean }
    if (!(restore ? status.ok : status.restarted)) throw Error('action failed')
    if (!quitting) tray?.displayBalloon({ title: 'Game Connector',
      content: restore ? '已恢复电脑单屏显示。' : '串流引擎已重启。' })
  } catch {
    if (!quitting) dialog.showErrorBox('Game Connector', restore
      ? '无法恢复电脑单屏显示。请确认显示器已连接，并检查管理员权限。'
      : '无法重启串流引擎。请在环境体检中检查引擎状态。')
  } finally { trayBusy = false }
}

function authorized(event: IpcMainInvokeEvent) {
  if (!main || event.sender !== main.webContents || event.senderFrame !== main.webContents.mainFrame ||
    !allowedPage(event.senderFrame.url, origin)) throw Error('Unauthorized renderer')
}

function installIPC() {
  ipcMain.handle('gc:pick', async (event, kind: unknown) => {
    authorized(event)
    if (kind !== 'file' && kind !== 'folder') throw Error('Unsupported selection')
    const result = await dialog.showOpenDialog(main!, kind === 'folder'
      ? { title: '选择游戏目录', properties: ['openDirectory'] }
      : { title: '选择游戏程序或快捷方式', properties: ['openFile'],
          filters: [{ name: '游戏程序或快捷方式', extensions: ['lnk','exe'] }] })
    return result.canceled ? null : result.filePaths[0] ?? null
  })
  ipcMain.handle('gc:external', async (event, url: unknown) => {
    authorized(event)
    if (!allowedExternal(url)) throw Error('Unsupported URL')
    await shell.openExternal(url)
  })
}

async function boot() {
  await startBackend()
  if (quitting) return
  const icon = nativeImage.createFromPath(iconPath)
  if (icon.isEmpty()) throw Error('托盘图标加载失败。')
  const work = screen.getPrimaryDisplay().workAreaSize
  main = new BrowserWindow({
    width: Math.min(1440, work.width), height: Math.min(930, work.height),
    minWidth: Math.min(840, work.width), minHeight: Math.min(580, work.height),
    title: 'PocketRig', backgroundColor: '#060d1a', icon, show: false, autoHideMenuBar: true,
    webPreferences: {
      preload: join(__dirname, 'preload.js'), contextIsolation: true, nodeIntegration: false,
      sandbox: true, webSecurity: true, webviewTag: false,
    },
  })
  main.removeMenu()
  const contents = main.webContents
  contents.setWindowOpenHandler(() => ({ action: 'deny' }))
  contents.session.setPermissionRequestHandler((_web, _permission, callback) => callback(false))
  contents.on('will-navigate', (event, url) => { if (!allowedPage(url, origin)) event.preventDefault() })
  contents.on('will-redirect', event => event.preventDefault())
  contents.on('render-process-gone', () => fail('桌面页面进程已退出。'))
  contents.on('preload-error', () => fail('桌面桥接加载失败。'))
  main.on('close', event => {
    if (!quitting) { event.preventDefault(); main?.hide() }
  })
  installIPC()
  tray = new Tray(icon.resize({ width: 32, height: 32 }))
  tray.setToolTip('PocketRig')
  const trayMenu = Menu.buildFromTemplate([
    { label: '打开主界面', click: () => present() },
    { label: '扫码配对', click: () => present(true) },
    { type: 'separator' },
    { label: '恢复电脑单屏显示', click: () => void runTrayAction('display/restore') },
    { label: '重启串流引擎', click: () => void runTrayAction('apollo/restart') },
    { type: 'separator' }, { label: '退出', click: () => app.quit() },
  ])
  tray.setContextMenu(trayMenu)
  tray.on('click', () => present())
  await main.loadURL(origin + '/')
  if (smoke) {
    const ready = await contents.executeJavaScript(`(async () => {
      const state = await fetch('/api/v1/health').then(r => r.json())
      return state.status === 'ok' && document.querySelector('h1')?.textContent === '游戏库'
        && typeof window.gameConnector?.pickGameSource === 'function'
        && typeof window.gameConnector?.openExternal === 'function'
        && typeof window.require === 'undefined' && typeof window.process === 'undefined'
    })()`)
    if (!ready || tray.isDestroyed()) throw Error('窗口或托盘初始化失败。')
    const labels = trayMenu.items.filter(item => item.type !== 'separator').map(item => item.label)
    if (labels.join('/') !== '打开主界面/扫码配对/恢复电脑单屏显示/重启串流引擎/退出') {
      throw Error('托盘快捷操作缺失。')
    }
    await contents.executeJavaScript('(' + smokeWave1.toString() + ')()')
    console.log('GC_SMOKE_WAVE1 telemetry restore library search discovery batch NVENC autostart tray')
    console.log('GC_SMOKE_V10_1 onboarding install bootstrap discovery QR desktop-update')
    main.close()
    if (main.isDestroyed() || main.isVisible()) throw Error('关闭至托盘失败。')
    await main.loadURL(origin + '/#pair')
    const pair = await contents.executeJavaScript(`new Promise(resolve => {
      let attempts = 60
      const poll = setInterval(() => {
        const img = document.querySelector('.qr img')
        if (img?.naturalWidth || !--attempts) { clearInterval(poll); resolve(Boolean(img?.naturalWidth)) }
      }, 100)
    })`)
    if (!pair) throw Error('扫码页面初始化失败。')
    console.log('GC_SMOKE_READY window tray preload sandbox health hidden pair backend=' + backend?.pid)
    app.quit()
  } else present()
}

if (!app.requestSingleInstanceLock()) app.quit()
else {
  app.on('second-instance', () => present())
  app.on('activate', () => present())
  app.on('before-quit', event => {
    if (closed) return
    event.preventDefault()
    if (quitting) return
    quitting = true
    tray?.destroy()
    void stopBackend().finally(() => {
      closed = true
      if (smoke) console.log('GC_SMOKE_STOPPED backend=' + !backend)
      app.exit(failed ? 1 : 0)
    })
  })
  void app.whenReady().then(boot).catch(err => fail(err instanceof Error ? err.message : '桌面应用启动失败。'))
}
