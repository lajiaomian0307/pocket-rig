import { useState, useEffect, useCallback, useRef } from 'react'
import { createRoot } from 'react-dom/client'
import { createPortal } from 'react-dom'
import { Gamepad2, Monitor, Activity, Settings, Smartphone, Gamepad, X, LoaderCircle } from 'lucide-react'
import { api, type Hub, type Page, type Device, type Doctor, type Health, type HostTelemetry } from './api'
import { TelemetryStrip } from './ui'
import { Library } from './Library'
import { Pair } from './Pair'
import { Diagnostics, About } from './Diagnostics'
import { Layouts } from './Layouts'
import { Onboarding } from './Onboarding'
import './styles.css'

const tabs = [
  { id: 'games', label: '游戏库', icon: Gamepad2, view: Library },
  { id: 'pair', label: '手机配对', icon: Smartphone, view: Pair },
  { id: 'doctor', label: '环境体检', icon: Activity, view: Diagnostics },
  { id: 'layouts', label: '手柄方案', icon: Gamepad, view: Layouts },
  { id: 'settings', label: '设置与关于', icon: Settings, view: About },
]
function App() {
  const [route, change] = useState(location.hash.slice(1))
  const [hub, setHub] = useState<Hub>({ games: [], devices: [], layouts: [], presets: [] })
  const [busy, setBusy] = useState(false)
  const [scanning, setScanning] = useState(true)
  const [online, setOnline] = useState<boolean>()
  const [message, notify] = useState('')
  const [failure, setFailure] = useState(false)
  const [telemetry, setTelemetry] = useState<HostTelemetry>()
  const [onboarding, setOnboarding] = useState<boolean>()
  const [scanRequested, requestScan] = useState(false)
  const lock = useRef(false)
  const revision = useRef(0)
  const autoRescanned = useRef(false)
  const tab = tabs.find(t => t.id === route) ?? tabs[0]!
  useEffect(() => {
    if (onboarding !== undefined || !hub.apollo) return
    let dismissed = false
    try { dismissed = localStorage.getItem('pocketrig-onboarding-dismissed') === '1' } catch { /* optional storage */ }
    setOnboarding(!dismissed && (!hub.apollo.binaryPath || !hub.apollo.managedReady))
  }, [hub.apollo, onboarding])
  const dismissOnboarding = () => {
    setOnboarding(false)
    try { localStorage.setItem('pocketrig-onboarding-dismissed', '1') } catch { /* optional storage */ }
  }
  const reload = useCallback(async () => {
    const request = ++revision.current
    const [health, local, apollo, devices, games, layouts, presets] = await Promise.all([
      api<Health>('/health'), api<Hub['local']>('/local/status'), api<Hub['apollo']>('/apollo/status'),
      api<Device[]>('/devices'), api<Hub['games']>('/games'), api<Hub['layouts']>('/layouts'),
      api<Hub['presets']>('/presets/devices'),
    ])
    if (request !== revision.current) return
    setHub(h => ({ ...h, health, local, apollo, devices, games, layouts, presets }))
    setOnline(true)
  }, [])
  const scan = useCallback(async (refresh = true) => {
    setScanning(true)
    try {
      const doctor = await (refresh ? api<Doctor>('/doctor/refresh', 'POST') : api<Doctor>('/doctor'))
      setHub(h => ({ ...h, doctor }))
    } finally { setScanning(false) }
  }, [])
  const report = useCallback((err: unknown) => {
    setFailure(true)
    notify(err instanceof Error ? err.message : '操作失败，请重试。')
  }, [])
  const run: Page['run'] = async action => {
    if (lock.current) return
    lock.current = true
    setBusy(true)
    notify('')
    try {
      const result = await action()
      if (result) { setFailure(false); notify(result) }
    } catch (err) { report(err) }
    finally { lock.current = false; setBusy(false) }
  }
  useEffect(() => {
    void scan(false).catch(report)
    const onRoute = () => {
      change(location.hash.slice(1))
      notify('')
      document.querySelector('main')?.scrollTo(0, 0)
      void reload().catch(e => { setOnline(false); report(e) })
    }
    onRoute()
    window.addEventListener('hashchange', onRoute)
    return () => window.removeEventListener('hashchange', onRoute)
  }, [reload, scan, report])
  useEffect(() => {
    let active = true
    let pending = false
    const timer = setInterval(async () => {
      if (pending) return
      const request = revision.current
      pending = true
      try {
        if (!online) { await reload(); return }
        const [devices, apollo] = await Promise.all([api<Device[]>('/devices'), api<Hub['apollo']>('/apollo/status')])
        if (active && request === revision.current) setHub(h => ({ ...h, devices, apollo }))
      } catch { if (active) setOnline(false) }
      finally { pending = false }
    }, route === 'pair' ? 1800 : 10000)
    return () => { active = false; clearInterval(timer) }
  }, [online, route, reload])
  useEffect(() => {
    if (!message) return
    const timer = setTimeout(() => notify(''), failure ? 9000 : 4500)
    return () => clearTimeout(timer)
  }, [message, failure])
  useEffect(() => {
    let active = true
    let timer: ReturnType<typeof setTimeout> | undefined
    async function poll() {
      try {
        const state = await api<HostTelemetry>('/host/telemetry')
        if (active) setTelemetry(state)
      } catch { if (active) setTelemetry(undefined) }
      finally { if (active) timer = setTimeout(poll, 2200) }
    }
    void poll()
    return () => { active = false; clearTimeout(timer) }
  }, [])

  const gpu = hub.doctor?.checks.find(c => c.id === 'gpu_nvenc')
  const mode = hub.apollo?.runtimeMode
  const ready = mode === 'managed_child' || mode === 'external_service'
  const apolloCheck = hub.doctor?.checks.find(c => c.id === 'apollo_host')
  useEffect(() => {
    if (!ready) { autoRescanned.current = false; return }
    if (!scanning && apolloCheck && apolloCheck.status !== 'ok' && !autoRescanned.current) {
      autoRescanned.current = true
      void scan(true).catch(() => {})
    }
  }, [ready, scanning, apolloCheck, scan])
  const alert = <div className={'notice ' + (failure ? 'error' : 'ok')} role="status">{message}
    <button className="icon" aria-label="关闭消息" onClick={() => notify('')}><X/></button></div>
  const dialog = document.getElementById('dialog-message')
  const page = { hub, run, reload, scan, busy, scanning, openOnboarding: () => setOnboarding(true) }
  return <div className="shell">
    <aside>
      <div className="brand"><img alt="" src="/gamepad.svg"/>PocketRig<small>PC HUB</small></div>
      <nav aria-label="主导航">{tabs.map(({ id, label, icon: Icon }) => <a key={id} href={'#' + id}
        aria-current={id === tab.id ? 'page' : undefined}><Icon/><span>{label}</span></a>)}</nav>
      <footer><i className={'dot ' + (online ? 'ok' : 'warn')}/>{online ? '服务在线' : online === false ? '连接中断' : '连接中'}
        <span className="muted">{hub.health && 'v' + hub.health.version}</span></footer>
    </aside>
    <div className="workspace">
      <header>
        <div className="signals">
          <strong title={hub.health?.hostName}><Monitor/><span>{hub.health?.hostName ?? 'PC Hub'}</span></strong>
          <a href="#doctor"><i className={'dot ' + (ready ? 'ok' : 'warn')}/>{ready ? '串流引擎就绪' :
            mode === 'not_installed' ? '串流引擎未安装' : mode === 'stopped' ? '串流引擎已停止' : '串流引擎检测中'}</a>
          <a href="#pair"><Smartphone/>已配对 {hub.devices.length} 台</a>
        </div>
        <TelemetryStrip telemetry={telemetry} detectedGpu={gpu?.summary.match(/RTX\s+\d{4}/)?.[0]}
          busy={busy} restore={() => void run(async () => {
            await api('/display/restore', 'POST')
            setTelemetry(previous => previous && { ...previous, display: { topology: 'single_physical' } })
            return '已恢复电脑单屏显示。'
          })}/>
      </header>
      <main><div className="content">
        {onboarding && hub.apollo && <Onboarding apollo={hub.apollo} busy={busy} run={run} reload={reload}
          dismiss={dismissOnboarding} scanGames={() => { requestScan(true); location.hash = 'games' }}/>}
        {tab.id === 'games' ? <Library {...page} scanRequested={scanRequested} onScanHandled={() => requestScan(false)}/>
          : <tab.view {...page}/>}
      </div></main>
    </div>
    {busy && <div className="working" aria-label="处理中"><LoaderCircle className="animate-spin"/></div>}
    {message && (dialog ? createPortal(alert, dialog) : alert)}
  </div>
}

createRoot(document.getElementById('root')!).render(<App/>)
