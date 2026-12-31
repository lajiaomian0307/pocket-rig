import { useEffect, useState, type FormEvent } from 'react'
import { ClipboardCheck, ExternalLink, KeyRound, Monitor, RefreshCw, ShieldCheck, Sparkles } from 'lucide-react'
import { api, timeText, type ApolloNetworkMode, type BootstrapResponse, type DesktopUpdate, type EncodingProfile, type Page, type ShortcutResponse } from './api'
import { Heading, Modal } from './ui'

const switchCommand = String.raw`powershell.exe -NoProfile -ExecutionPolicy Bypass -File "E:\GAME CONNECTOR\scripts\switch-to-single-app.ps1"`
const elevateCommand = String.raw`powershell.exe -NoProfile -ExecutionPolicy Bypass -File "E:\GAME CONNECTOR\scripts\relaunch-elevated.ps1"`
const release = 'https://github.com/ClassicOldSong/Apollo/releases/latest'
const repairs: Record<string, { title: string; info: string; flag: string }> = {
  install_apollo: { title: '安装 Apollo', info: '从 Apollo 官方发布页下载安装包，安装时勾选 SudoVDA。安装完成后回到此处点击「一键自动初始化串流引擎」即可零网页托管。', flag: '-DownloadInstaller -LaunchInstaller' },
  allow_firewall: { title: '放行防火墙', info: '需要管理员权限。仅为专用网络、本地子网放行 Apollo、管理端口 47990、Companion 和 mDNS。请确认网络可信。', flag: '-AllowFirewall' },
  pin_nvidia_apollo: { title: '配置 NVENC', info: '将备份 sunshine.conf，设置 RTX 3060 Laptop、NVENC、HEVC Main10 与动态虚拟屏参数。应用后可点击右侧「重载引擎」立即生效。', flag: '-ApplyConfig' },
  sanitize_apollo_devices: { title: '修复虚拟屏 ASCII 设备名', info: '自动备份 sunshine_state.json，并将含中文或超过 13 字符的配对设备名规范化为纯 ASCII（100% 保留原 uuid 与配对证书，手机无需重新扫码）。', flag: '' },
}
const labels = { ok: '正常', warn: '提醒', error: '异常' }
const encodingChoices: ReadonlyArray<[EncodingProfile, string]> = [
  ['ultra_low_latency', '极速竞技'], ['balanced_2k144', '均衡 2K144'], ['cinema_hq', '超清画质'],
  ['wan_stable', '跨网稳连（防突发高容错）'],
]
const autostartCommand = 'powershell.exe -NoProfile -ExecutionPolicy Bypass -File ".\\scripts\\setup-autostart.ps1"'

async function copyCommand(command: string) {
  try { await navigator.clipboard.writeText(command) }
  catch {
    const input = document.createElement('textarea')
    input.value = command
    document.body.append(input)
    input.select()
    try { if (!document.execCommand('copy')) throw Error('请手动复制上方命令') }
    finally { input.remove() }
  }
}

export function Diagnostics({ hub, reload, scan, scanning, run, busy, openOnboarding }: Page) {
  const [action, show] = useState('')
  const [result, setResult] = useState('')
  const [advancedOpen, setAdvancedOpen] = useState(false)
  const [encoding, setEncoding] = useState<EncodingProfile | null>()
  const [encodingUnavailable, setEncodingUnavailable] = useState(false)
  const [network, setNetwork] = useState<ApolloNetworkMode | null>()
  const [autostart, setAutostart] = useState<boolean | null>()
  const repair = repairs[action]
  const runtime = hub.apollo?.runtimeMode
  const managed = Boolean(hub.apollo?.credentialsConfigured)

  function bind(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    const form = e.currentTarget
    const data = new FormData(form)
    form.reset()
    setResult('')
    void run(async () => {
      const res = await api<{ verified: boolean; reason?: string }>('/apollo/credentials', 'POST',
        { username: data.get('username'), password: data.get('password') })
      setResult(res.verified ? '凭据已加密保存，串流引擎托管连接验证成功。' : res.reason === 'apollo_unreachable'
        ? '凭据已保存。串流引擎暂时不可达，启动服务后将自动接管。' : '凭据已保存，但登录验证未通过，请重新核对账号和密码。')
      if (res.verified) setAdvancedOpen(false)
      await reload()
    })
  }

  function bootstrap() {
    setResult('')
    void run(async () => {
      const res = await api<BootstrapResponse>('/core/bootstrap', 'POST')
      if (res.mode === 'external_auth_needed') {
        setAdvancedOpen(true)
        setResult('检测到本机引擎已设过管理员账号，为保护现有配置未自动覆盖。请在下方输入一次原账号密码完成托管绑定。')
        await reload()
        return
      }
      await reload()
      await scan()
      if (res.ready) {
        return res.initialized
          ? '已完成串流引擎初始化。'
          : '串流引擎已连通，凭据验证成功。'
      }
      setResult('托管凭据已就绪，但本地 Apollo 服务暂未响应，请确认服务正在运行。')
    })
  }

  const [displayMode, setDisplayMode] = useState<{ mode: string; watchdogActive?: boolean; autoReclaimedAt?: number }>()
  useEffect(() => {
    if (busy) return
    let active = true
    api<typeof displayMode>('/apollo/display-mode')
      .then(res => { if (active) setDisplayMode(res) })
      .catch(() => { if (active) setResult('无法读取显示配置') })
    return () => { active = false }
  }, [hub, busy])
  useEffect(() => {
    let active = true
    api<{ profile: EncodingProfile | null }>('/apollo/encoding-profile')
      .then(res => { if (active) setEncoding(res.profile) })
      .catch(() => { if (active) setEncodingUnavailable(true) })
    api<ApolloNetworkMode>('/apollo/network-mode')
      .then(res => { if (active) setNetwork(res) })
      .catch(() => { if (active) setNetwork(null) })
    api<{ installed: boolean }>('/desktop/autostart')
      .then(res => { if (active) setAutostart(res.installed) })
      .catch(() => { if (active) setAutostart(null) })
    return () => { active = false }
  }, [])

  function reloadEngine() {
    setResult('')
    void run(async () => {
      const res = await api<{ restarted: boolean }>('/apollo/restart', 'POST')
      await reload()
      if (res.restarted) await scan()
      return res.restarted
        ? '串流引擎已完成热重载，最新配置立即生效。'
        : '未能确认引擎就绪，请重新体检并检查配置。'
    })
  }

  return <>
    <Heading title="环境体检" count={hub.doctor ? timeText(hub.doctor.checkedAt) : ''}>
      {openOnboarding && <button onClick={openOnboarding}><Sparkles/>打开快速上手向导</button>}
      <button className="primary" disabled={scanning || busy} onClick={() => run(async () => { await scan(); await reload(); return '体检完成。' })}>
        <RefreshCw className={scanning ? 'animate-spin' : ''}/>{scanning ? '体检中' : '重新体检'}</button>
    </Heading>
    <div className="doctor-columns">
      <section className="panel checks">
        <h2><ClipboardCheck/>本机检查 {hub.doctor && <span className={'badge ' + hub.doctor.overall}>{labels[hub.doctor.overall]}</span>}</h2>
        {!hub.doctor && <p className="mt-4">{scanning ? '正在读取设备和防火墙规则，首次体检可能需要几十秒。' : '暂时无法读取体检结果。'}</p>}
        {hub.doctor?.checks.map(item => <div className="check" key={item.id}>
          <details>
            <summary>
              <span className="check-title"><i className={'dot ' + item.status}/>
                <strong>{item.title}</strong><span className={'badge ' + item.status}>{labels[item.status]}</span>
              </span>
              <span className="check-summary" title={item.summary}>{item.summary}</span>
            </summary>
          </details>
          {item.fixActionId && repairs[item.fixActionId] &&
            <button className="compact" onClick={() => show(item.fixActionId!)}>{repairs[item.fixActionId]!.title}</button>}
        </div>)}
      </section>
      <section className="panel bind">
        <div className="setting-row">
          <h2><ShieldCheck/>内置串流引擎状态</h2>
          {managed && runtime !== 'stopped' &&
            <button className="compact" disabled={busy} onClick={reloadEngine}><RefreshCw/>重载引擎</button>}
          {runtime === 'stopped' && <button className="primary" disabled={busy} onClick={reloadEngine}>启动内置串流引擎</button>}
        </div>
        {runtime === 'managed_child' && <span className="badge ok"><i className="dot"/>单一体托管运行中 · 同开同关</span>}
        {runtime === 'external_service' && <div className="panel">
          <h3>当前由旧版独立 Apollo 系统服务提供串流</h3>
          <p>切换为纯单一体模式会中断串流。请在空闲时用管理员 PowerShell 运行以下命令，再退出并重新打开 Game Connector。</p>
          <code style={{ overflowWrap: 'anywhere' }}>{switchCommand}</code>
          <button disabled={busy} onClick={() => run(async () => {
            try {
              await navigator.clipboard.writeText(switchCommand)
            } catch {
              const input = document.createElement('textarea')
              input.value = switchCommand
              document.body.append(input)
              input.select()
              try {
                if (!document.execCommand('copy')) throw Error('请手动复制上方命令')
              } finally { input.remove() }
            }
            return '切换命令已复制'
          })}>复制切换命令</button>
        </div>}
        {runtime !== 'external_service' && (hub.apollo?.elevated === false || hub.apollo?.virtualDisplayApiAvailable === false || Boolean(hub.apollo?.lastVirtualDisplayError)) && <div className="panel">
          <h3><span className="badge warn">提醒</span> SudoVDA 独立虚拟屏隔离需管理员权限</h3>
          {hub.apollo?.elevated === false && <p>当前以普通权限运行，Windows 11 会限制显示拓扑切换 API（<code>API is available: false</code>），导致虚拟屏退回克隆物理主屏。以管理员身份运行即可彻底解锁独立虚拟屏隔离。</p>}
          {hub.apollo?.lastVirtualDisplayError && <p>最近引擎虚拟屏日志告警：<code>{hub.apollo.lastVirtualDisplayError}</code></p>}
          <code style={{ overflowWrap: 'anywhere' }}>{elevateCommand}</code>
          <button disabled={busy} onClick={() => run(async () => {
            try {
              await navigator.clipboard.writeText(elevateCommand)
            } catch {
              const input = document.createElement('textarea')
              input.value = elevateCommand
              document.body.append(input)
              input.select()
              try {
                if (!document.execCommand('copy')) throw Error('请手动复制上方命令')
              } finally { input.remove() }
            }
            return '管理员提权重启命令已复制，在 PowerShell 中粘贴运行即可一键提权重启。'
          })}>复制一键提权重启命令</button>
        </div>}
        {(hub.apollo?.nonAsciiDevices?.length ?? 0) > 0 && <div className="panel">
          <h3><span className="badge warn">需修复</span> 检测到非 ASCII 配对设备名</h3>
          <p>SudoVDA 虚拟显示器 EDID 仅支持 ≤13 字节纯 ASCII 名称。当前配对记录（{hub.apollo!.nonAsciiDevices!.map(d => `${d.name} → ${d.sanitizedName}`).join('，')}）会导致虚拟屏创建超时。点击下方按钮自动备份并无损修复（保留原证书，手机免重配）。</p>
          <button className="primary" disabled={busy} onClick={() => run(async () => {
            const res = await api<{ changed: boolean; reloaded: boolean; migrated: Array<{ from: string; to: string }> }>('/apollo/sanitize-devices', 'POST')
            await reload()
            await scan()
            return res.changed
              ? `已无损修复 ${res.migrated.length} 台设备名为纯 ASCII` + (res.reloaded ? ' 并自动重载引擎。' : '。')
              : '所有配对设备名均已符合 ASCII 规范。'
          })}>一键修复配对设备名（保留证书）</button>
        </div>}
        <fieldset className="display-mode encoding-options" disabled={busy || encoding === undefined}>
          <legend>NVENC 低延迟编码预设</legend>
          <div className="encoding-choices">
            {encodingChoices.map(([profile, label]) => <label key={profile}>
              <input type="radio" name="encoding-profile" value={profile} checked={encoding === profile}
                onChange={() => void run(async () => {
                  const response = await api<{ profile: EncodingProfile; changed: boolean; reloaded: boolean }>(
                    '/apollo/encoding-profile', 'POST', { profile })
                  setEncoding(response.profile)
                  return response.reloaded ? '编码预设已保存并热重载。' :
                    response.changed ? '编码预设已保存，请重载引擎使配置生效。' : '编码预设已是当前配置。'
                })}/>{label}
            </label>)}
          </div>
          <small>{encodingUnavailable ? '无法读取编码配置。' : encoding === undefined ? '正在读取编码配置。' :
            encoding === null ? '当前使用自定义配置。选择预设会尝试热重载引擎。' : '切换预设会尝试热重载引擎，请在串流空闲时操作。'}</small>
        </fieldset>
        <fieldset className="display-mode" disabled={busy || !network}>
          <legend>Apollo 跨网网络能力</legend>
          {([['ipv6Enabled', 'IPv6 原生双栈'], ['upnpEnabled', 'UPnP 自动端口映射']] as const).map(([key, label]) =>
            <label key={key} className="remote-enable">{label}
              <input type="checkbox" role="switch" name={key} checked={network?.[key] ?? false}
                onChange={event => {
                  const enabled = event.target.checked
                  void run(async () => {
                    const response = await api<ApolloNetworkMode & { changed: boolean; reloaded: boolean }>(
                      '/apollo/network-mode', 'POST', { [key]: enabled })
                    setNetwork(response)
                    return response.reloaded ? 'Apollo 网络设置已保存并热重载。' :
                      response.changed ? '网络设置已保存，请重载引擎使配置生效。' : '网络设置未变更。'
                  })
                }}/>
            </label>)}
          <small>{network === null ? '无法读取 Apollo 网络设置。' : !network ? '正在读取网络设置。' :
            '切换时会尝试重载引擎，请在串流空闲时操作。UPnP 会请求路由器开放串流端口，请仅在可信网络中启用。'}</small>
        </fieldset>
        <fieldset className="display-mode" disabled={busy}>
          <legend>电脑屏幕与虚拟屏隔离模式</legend>
          {([
            ['virtual_only', '独享虚拟屏 · 串流时自动熄灭电脑屏'],
            ['keep_physical', '双屏独立扩展 · 电脑照常用，手机独享独立虚拟屏（推荐）'],
          ] as const).map(([mode, label]) => <label key={mode}>
            <input type="radio" name="display-mode" value={mode} checked={displayMode?.mode === mode}
              onChange={() => {
                void run(async () => {
                  const res = await api<{ changed: boolean; reloaded: boolean }>('/apollo/display-mode', 'POST', { mode })
                  setDisplayMode(previous => ({ ...previous, mode }))
                  return res.reloaded ? '显示隔离模式已生效' : res.changed ? '已保存，请重载引擎生效' : '显示隔离模式未变更'
                })
              }}/>
            {label}
          </label>)}
          <small>切换时将尝试热重载引擎，请在串流空闲时操作。</small>
          {displayMode?.watchdogActive && <small>已开启虚拟屏自动回收。手机断线后会预留 15 秒重连时间。
            {displayMode.autoReclaimedAt !== undefined && '上次自动回收于 ' + timeText(displayMode.autoReclaimedAt)}
          </small>}
        </fieldset>
        {managed ? <>
          <span className="badge ok"><ShieldCheck/>已保存串流凭据（DPAPI 加密）</span>
          <p>手机扫码后自动完成底层证书配对；导入或编辑游戏同步时自动热重载引擎，全程无需打开 47990 网页。</p>
        </> : <>
          <span className="badge warn"><KeyRound/>{hub.apollo?.hasExistingState ? '检测到外部引擎凭据待绑定' : '尚未初始化托管'}</span>
          <p>自动生成高强度内部托管凭据（Windows DPAPI 当前用户加密保存）并应用独显硬编配置，无需访问 47990 网页。</p>
          <div className="bind-actions">
            <button disabled={busy} className="primary" onClick={bootstrap}><Sparkles/>一键自动初始化串流引擎</button>
          </div>
        </>}
        {result && <p role="status">{result}</p>}
        <details className="advanced-creds" open={advancedOpen || (!managed && Boolean(hub.apollo?.hasExistingState))}
          onToggle={e => setAdvancedOpen((e.currentTarget as HTMLDetailsElement).open)}>
          <summary>高级：修改外部引擎凭据</summary>
          <form onSubmit={bind} autoComplete="off">
            <label>管理员账号<input autoComplete="off" name="username" required maxLength={256}/></label>
            <label>密码<input autoComplete="new-password" type="password" name="password" required maxLength={4096}/></label>
            <button disabled={busy} className={managed ? '' : 'primary'}>保存并验证</button>
          </form>
        </details>
        <details className="autostart-card">
          <summary>免 UAC 开机自启 <span className={'badge ' + (autostart ? 'ok' : '')}>
            {autostart === undefined ? '查询中' : autostart === null ? '状态不可用' : autostart ? '已注册' : '未注册'}</span></summary>
          <p>在项目目录打开管理员 PowerShell，运行安装命令。此后登录 Windows 时，Game Connector 会以管理员权限启动。</p>
          <code>{autostartCommand} -Install</code>
          <div className="flex flex-wrap gap-2">
            {([['-Install', '复制安装命令'], ['-Status', '复制查询命令'], ['-Uninstall', '复制卸载命令']] as const)
              .map(([flag, label]) => <button key={flag} disabled={busy} onClick={() => run(async () => {
                await copyCommand(autostartCommand + ' ' + flag)
                return '已复制自启配置命令。'
              })}>{label}</button>)}
          </div>
        </details>
      </section>
    </div>
    {repair && <Modal title={repair.title} close={() => show('')}>
      <p>{repair.info}</p>
      {repair.flag && <>
        <p>也可在项目根目录的 PowerShell 中执行</p>
        <code>.\scripts\setup-apollo.ps1 {repair.flag}{action === 'allow_firewall' && ' -Port ' + hub.local?.port}</code>
      </>}
      {action === 'install_apollo' ? <>
        <a className="button primary" href={release} target="_blank" rel="noopener noreferrer"
          onClick={e => { if (window.gameConnector) { e.preventDefault(); void run(() => window.gameConnector!.openExternal(release)) } }}>
          <ExternalLink/>打开官方发布页</a>
      </> : action === 'sanitize_apollo_devices' ? <button className="primary" disabled={busy} onClick={() => run(async () => {
        await api('/apollo/sanitize-devices', 'POST')
        show(''); await reload(); await scan(); return '已无损修复配对设备名并刷新体检。'
      })}>确认修复</button> : <button className="primary" disabled={busy} onClick={() => run(async () => {
        await api('/doctor/fix/' + action, 'POST')
        show(''); await scan(); return '设置已应用，已重新体检。'
      })}>确认执行</button>}
    </Modal>}
  </>
}

export function About({ hub, run, busy }: Page) {
  const [update, setUpdate] = useState<DesktopUpdate>()
  const local = hub.local
  const rows = [
    ['本机名称', hub.health?.hostName],
    ['局域网 IPv4', local?.ips.join('、') || '未发现可用网卡'],
    ['Companion 监听地址', local && local.host + ':' + local.port],
    ['局域网调试', local && (['localhost','127.0.0.1','::1'].includes(local.host) ? '仅本机回环' : '已监听局域网接口 · 手机需扫码授权')],
    ['mDNS 发现', local && (local.mdns && local.ips.length && !['localhost','127.0.0.1','::1'].includes(local.host) ? '已启用 · _gameconnector._tcp.local.' : '未广播')],
    ['数据目录', local?.dataDir],
    ['Apollo 配置目录', hub.apollo?.configDir],
    ['串流引擎托管', hub.apollo?.credentialsConfigured ? '凭据已保存（DPAPI 加密）' : '未初始化'],
  ]
  return <>
    <Heading title="设置与关于">
      <button className="primary" disabled={busy} onClick={() => run(async () => {
        const res = await api<ShortcutResponse>('/desktop/shortcut', 'POST')
        return '已在桌面生成快捷方式：' + res.shortcutPath
      })}><Monitor/>生成桌面快捷方式</button>
    </Heading>
    <section className="panel about">
      <div className="setting-row">
        <div>
          <h2>PocketRig <span className="badge">v{hub.health?.version}</span></h2>
          <p>PC Hub 一体化管理串流引擎、游戏库、手机扫码配对和虚拟手柄布局，桌面快捷方式支持无终端黑框直启。</p>
        </div>
        <div className="toolbar">
          <button disabled={busy} onClick={() => void run(async () => {
            setUpdate(await api<DesktopUpdate>('/desktop/update-check'))
          })}><RefreshCw/>检查桌面端更新</button>
          {update && <a className="button" href={update.releaseUrl} target="_blank" rel="noopener noreferrer" onClick={event => {
            if (window.gameConnector) {
              event.preventDefault()
              void run(() => window.gameConnector!.openExternal(update.releaseUrl))
            }
          }}><ExternalLink/>打开 GitHub 发布页</a>}
        </div>
      </div>
      {update && <p role="status">{update.latestVersion === null ? '暂时无法读取最新版本。' : update.hasUpdate ?
        `发现桌面端新版本 v${update.latestVersion}（当前 v${update.currentVersion}）。` : '当前桌面端已是最新版本。'}</p>}
    </section>
    <section className="panel about">
      <h2><Monitor/>本机信息</h2>
      <dl>{rows.map(([name,value]) => <div key={name}><dt>{name}</dt><dd>{value ?? '读取中'}</dd></div>)}</dl>
      <p>在「手机配对」中查看局域网、VPN 和 HTTPS 远程地址。</p>
    </section>
  </>
}
