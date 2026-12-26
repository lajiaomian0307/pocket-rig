import { app, BrowserWindow, dialog, ipcMain, Menu, nativeImage, screen, shell, Tray, type IpcMainInvokeEvent } from 'electron'
import { fork, type ChildProcess } from 'node:child_process'
import { existsSync } from 'node:fs'
import { join } from 'node:path'
import { allowedExternal, allowedPage } from './policy'

const smoke = process.argv.includes('--gc-smoke')
const iconPath = join(__dirname, '../tray.png')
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
  const file = join(__dirname, '../../backend/dist/server.js')
  if (!existsSync(file) || !existsSync(join(__dirname, '../../frontend/dist/index.html'))) {
    throw Error('缺少构建产物，请先运行 npm run build。')
  }
  return new Promise<void>((resolve, reject) => {
    const child = fork(file, [], {
      execPath: process.execPath, windowsHide: true,
      env: { ...process.env, ELECTRON_RUN_AS_NODE: '1', GC_PORT: String(port), GC_HOST: host },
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
    title: 'Game Connector', backgroundColor: '#060d1a', icon, show: false, autoHideMenuBar: true,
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
  tray.setToolTip('Game Connector')
  tray.setContextMenu(Menu.buildFromTemplate([
    { label: '打开主界面', click: () => present() },
    { label: '扫码配对', click: () => present(true) },
    { type: 'separator' }, { label: '退出', click: () => app.quit() },
  ]))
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
