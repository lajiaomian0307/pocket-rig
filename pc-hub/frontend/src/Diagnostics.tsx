import { useState, type FormEvent } from 'react'
import { ExternalLink, KeyRound, RefreshCw, ShieldCheck } from 'lucide-react'
import { api, timeText, type Page } from './api'
import { Heading, Modal } from './ui'

const release = 'https://github.com/ClassicOldSong/Apollo/releases/latest'
const repairs: Record<string, { title: string; info: string; flag: string }> = {
  install_apollo: { title: '安装 Apollo', info: '从 Apollo 官方发布页下载安装包，安装时勾选 SudoVDA。完成后在本机管理页初始化账号，再回来绑定。', flag: '-DownloadInstaller -LaunchInstaller' },
  allow_firewall: { title: '放行防火墙', info: '需要管理员权限。仅为专用网络、本地子网放行 Apollo、管理端口 47990、Companion 和 mDNS。请确认网络可信。', flag: '-AllowFirewall' },
  pin_nvidia_apollo: { title: '配置 NVENC', info: '将备份 sunshine.conf，设置 RTX 3060 Laptop、NVENC、HEVC 与虚拟屏参数。请在空闲时重启 Apollo。', flag: '-ApplyConfig' },
}
const labels = { ok: '正常', warn: '提醒', error: '异常' }

export function Diagnostics({ hub, reload, scan, scanning, run, busy }: Page) {
  const [action, show] = useState('')
  const [result, setResult] = useState('')
  const repair = repairs[action]
  function bind(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    const form = e.currentTarget
    const data = new FormData(form)
    form.reset()
    setResult('')
    void run(async () => {
      const res = await api<{ verified: boolean; reason?: string }>('/apollo/credentials', 'POST',
        { username: data.get('username'), password: data.get('password') })
      setResult(res.verified ? '凭据已保存，登录验证成功。' : res.reason === 'apollo_unreachable'
        ? '凭据已保存。Apollo 暂时不可达，未完成登录验证。' : '凭据已保存，但登录失败，请重新核对账号和密码。')
      await reload()
    })
  }
  return <>
    <Heading title="环境体检" count={hub.doctor ? timeText(hub.doctor.checkedAt) : ''}>
      <button disabled={scanning || busy} onClick={() => run(async () => { await scan(); await reload(); return '体检完成。' })}>
        <RefreshCw className={scanning ? 'animate-spin' : ''}/>{scanning ? '体检中' : '重新体检'}</button>
    </Heading>
    <div className="doctor-columns">
      <section className="panel checks">
        <h2>本机检查 {hub.doctor && <span className={'badge ' + hub.doctor.overall}>{labels[hub.doctor.overall]}</span>}</h2>
        {!hub.doctor && <p className="mt-4">{scanning ? '正在读取设备和防火墙规则，首次体检可能需要几十秒。' : '暂时无法读取体检结果。'}</p>}
        {hub.doctor?.checks.map(item => <div className="check" key={item.id}>
          <div className="flex items-center gap-3 flex-wrap"><h3 className="flex-1">{item.title}</h3>
            <span className={'badge ' + item.status}>{labels[item.status]}</span></div>
          <p>{item.summary}</p>
          {item.fixActionId && repairs[item.fixActionId] &&
            <button className="compact" onClick={() => show(item.fixActionId!)}>{repairs[item.fixActionId]!.title}</button>}
        </div>)}
      </section>
      <section className="panel bind">
        <h2><KeyRound/>绑定 Apollo 管理员</h2>
        <p>仅用于本机代理手机配对 PIN。账号与密码由当前 Windows 用户的 DPAPI 加密保存。</p>
        <span className={'badge ' + (hub.apollo?.credentialsConfigured ? 'ok' : 'warn')}>
          <ShieldCheck/>{hub.apollo?.credentialsConfigured ? '已保存凭据' : '尚未绑定'}</span>
        <form onSubmit={bind} autoComplete="off">
          <label>管理员账号<input autoComplete="off" name="username" required maxLength={256}/></label>
          <label>密码<input autoComplete="new-password" type="password" name="password" required maxLength={4096}/></label>
          <button disabled={busy} className="primary">保存并验证</button>
        </form>
        {result && <p role="status">{result}</p>}
      </section>
    </div>
    {repair && <Modal title={repair.title} close={() => show('')}>
      <p>{repair.info}</p>
      <p>也可在项目根目录的 PowerShell 中执行</p>
      <code>.\scripts\setup-apollo.ps1 {repair.flag}{action === 'allow_firewall' && ' -Port ' + hub.local?.port}</code>
      {action === 'install_apollo' ? <>
        <p>本机管理页　https://127.0.0.1:47990</p>
        <a className="button primary" href={release} target="_blank" rel="noopener noreferrer"
          onClick={e => { if (window.gameConnector) { e.preventDefault(); void run(() => window.gameConnector!.openExternal(release)) } }}>
          <ExternalLink/>打开官方发布页</a>
      </> : <button className="primary" disabled={busy} onClick={() => run(async () => {
        await api('/doctor/fix/' + action, 'POST')
        show(''); await scan(); return '设置已应用，已重新体检。'
      })}>确认执行</button>}
    </Modal>}
  </>
}

export function About({ hub }: Page) {
  const local = hub.local
  const rows = [
    ['本机名称', hub.health?.hostName],
    ['局域网 IPv4', local?.ips.join('、') || '未发现可用网卡'],
    ['Companion 监听地址', local && local.host + ':' + local.port],
    ['局域网调试', local && (['localhost','127.0.0.1','::1'].includes(local.host) ? '仅本机回环' : '已监听局域网接口 · 手机需扫码授权')],
    ['mDNS 发现', local && (local.mdns && local.ips.length && !['localhost','127.0.0.1','::1'].includes(local.host) ? '已启用 · _gameconnector._tcp.local.' : '未广播')],
    ['数据目录', local?.dataDir],
    ['Apollo 配置目录', hub.apollo?.configDir],
    ['Apollo 凭据', hub.apollo?.credentialsConfigured ? '已加密保存' : '未绑定'],
  ]
  return <>
    <Heading title="设置与关于"/>
    <section className="panel about">
      <h2>Game Connector <span className="badge">v{hub.health?.version}</span></h2>
      <p>PC Hub 管理游戏、手机配对和手柄布局。音视频流与实时手柄输入通过 Apollo 传输。</p>
      <dl>{rows.map(([name,value]) => <div key={name}><dt>{name}</dt><dd>{value ?? '读取中'}</dd></div>)}</dl>
      <p>仅在可信专用网络启用局域网访问。Companion 控制面使用 HTTP，请勿向公网转发。</p>
    </section>
  </>
}
