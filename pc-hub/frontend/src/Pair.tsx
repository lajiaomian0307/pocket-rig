import { useState, useEffect, useRef } from 'react'
import { RefreshCw, Smartphone, Unlink2, Check, QrCode, Copy, Network, Download, ZoomIn, RadioTower, Gauge, Timer } from 'lucide-react'
import {
  api, secondsLeft, timeText, type Device, type Endpoint, type Page, type P2pStatus, type RemoteConfig, type RemoteStatus,
  type P2pRelayState, type RelayProbe, type RelayProbeResult, type Session, type UpdateConfig, type UpdateManifest,
} from './api'
import { Heading, Modal } from './ui'

const endpointLabels = { lan: '局域网', vpn: 'VPN / 组网', remote: '远程', ipv6: '原生 IPv6' }
const apkSources = { hosted: '手动托管', release: 'Release 构建', debug: 'Debug 构建' }
const qrPixelsPerModule = 8

const p2pErrors: Record<string, string> = {
  p2p_tls_unavailable: '请启用可用于穿透的 Companion HTTPS 端口。',
  p2p_target_unavailable: '无法在本机地址上确认 Companion HTTPS 服务。',
  p2p_start_failed: '内置 P2P 核心启动失败。',
  p2p_core_exited: '内置 P2P 核心已退出。',
  p2p_config_unavailable: '无法读取内置 P2P 设置。',
}

type P2pChange = Partial<Pick<P2pStatus, 'enabled' | 'relayPeers' | 'kcpProxy' | 'derpMapUrl'>>
interface P2pSettingsProps {
  status?: P2pStatus; busy: boolean; unavailable?: boolean
  save: (change: P2pChange) => void; rotate: () => void
}

function RelayHelper({ networkName }: { networkName: string }) {
  const [message, setMessage] = useState('')
  if (!/^pr-[a-f0-9]{16,32}$/.test(networkName)) return null
  // Relay a foreign network by name. The server never joins the paired room.
  const args = ' --no-tun --network-name relay-' + networkName +
    ' --listeners udp://0.0.0.0:11010 tcp://0.0.0.0:11010 --relay-network-whitelist ' + networkName +
    ' --enable-relay-foreign-network-kcp --rpc-portal 127.0.0.1:0'
  const commands = [
    ['Docker', 'docker run -d --name pocketrig-relay --restart unless-stopped -p 11010:11010/udp -p 11010:11010/tcp easytier/easytier:latest' + args],
    ['Linux 单文件', './easytier-core' + args],
  ] as const
  return <details className="relay-helper">
    <summary>1 分钟自建国内低延迟专属中继</summary>
    <p>在国内云服务器放行 TCP 和 UDP 11010，任选一条命令。单文件方式需先解压 Linux 版 EasyTier。</p>
    {commands.map(([label, command]) => <div key={label}>
      <div className="setting-row">
        <strong>{label}</strong>
        <button type="button" className="compact" aria-label={'复制 ' + label + ' 命令'} onClick={async () => {
          try { await navigator.clipboard.writeText(command); setMessage(label + ' 命令已复制。') }
          catch { setMessage('请手动选中并复制命令。') }
        }}><Copy/>复制命令</button>
      </div>
      <code>{command}</code>
    </div>)}
    {message && <small role="status">{message}</small>}
    <p>将 udp://服务器公网地址:11010 和 tcp://服务器公网地址:11010 分行填入节点池，保存后生效。重置房间密钥后请更新中继命令。</p>
  </details>
}

export function RelayChip({ row }: { row: P2pRelayState | RelayProbeResult }) {
  const up = 'reachable' in row ? row.reachable : row.connected
  const state = 'reachable' in row ? (up ? '可达' : '未响应') : (up ? '已连' : '未连')
  return <li title={row.url}>
    <i className={'dot' + (up ? ' ok' : '')}/><b>{row.protocol.toUpperCase()}</b>
    <span>{row.url.slice(row.protocol.length + 3)}</span>
    <small className={up ? 'ok' : ''}>
      {state}{up && row.latencyMs !== null && ' · ' + row.latencyMs + ' ms'}
      {'reachable' in row && row.proxied && <span className="block warn">（经代理，延迟仅供参考）</span>}
    </small>
  </li>
}

function RelayEditor({ status, busy, save, rotate }: P2pSettingsProps & { status: P2pStatus }) {
  const [draft, setDraft] = useState(status.relayPeers.join('\n'))
  const [probing, setProbing] = useState(false)
  const [probe, setProbe] = useState<RelayProbe>()
  const [error, setError] = useState('')
  const peers = draft.split(/\r?\n/).map(peer => peer.trim()).filter(Boolean)
  const disabled = busy || probing
  async function sortRelays() {
    setProbing(true)
    setError('')
    try {
      const result = await api.probeP2pRelays(peers)
      setProbe(result)
      setDraft(result.recommendedPeers.join('\n'))
    } catch (err) {
      setProbe(undefined)
      setError(err instanceof Error ? err.message : '测速失败，请稍后重试。')
    } finally { setProbing(false) }
  }
  function edit(value: string) {
    setDraft(value)
    setError('')
    setProbe(undefined)
  }
  return <form className="relay-editor" onSubmit={event => {
    event.preventDefault()
    if (!disabled) {
      setProbe(undefined)
      const fields = new FormData(event.currentTarget)
      save({ relayPeers: peers, kcpProxy: fields.has('kcpProxy'), derpMapUrl: String(fields.get('derpMapUrl') ?? '') })
    }
  }}>
    <ul className="relay-chips" aria-label={probe ? '测速结果' : '当前中继状态'}>
      {(probe?.results ?? status.relays).map(row => <RelayChip key={row.url} row={row}/>)}
    </ul>
    <label>中继节点（每行一个，最多 8 个节点）
      <textarea name="relayPeers" value={draft} onChange={e => edit(e.target.value)} readOnly={disabled}
        placeholder="wss://your-domain.com:443/easytier" rows={Math.min(8, Math.max(4, peers.length))}
        maxLength={8 * 394} required spellCheck={false}/>
      <small>受限网络可用 WSS 443 穿墙，例如 wss://your-domain.com:443/easytier。UDP 测速使用同端口 TCP 估算。</small>
      {(peers.length > 4 || peers.some(peer => /^wss?:\/\/[^/]+\//.test(peer))) &&
        <small className="warn">Android v20.5.1 仅支持最多 4 个无路径节点。</small>}
    </label>
    <label className="remote-enable">TCP 弱网 KCP 加速
      <input type="checkbox" role="switch" name="kcpProxy" defaultChecked={status.kcpProxy !== false} disabled={disabled}/>
    </label>
    <label>DERP Map (HTTPS)
      <input name="derpMapUrl" type="url" defaultValue={status.derpMapUrl ?? ''} disabled={disabled}
        maxLength={2048} spellCheck={false} autoComplete="off" placeholder="https://example.com/derp-map.json"/>
      <small>可选。仅使用可信的 HTTPS 地址，不能包含账号或密码。留空可关闭。</small>
    </label>
    {probe && <div className="setting-row" role="status">
      <small>优先推荐可直连的中继节点，同类节点按延迟排序。保存后生效。</small>
      <button type="button" className="compact" disabled={disabled}
        onClick={() => edit(status.relayPeers.join('\n'))}>恢复已保存顺序</button>
    </div>}
    {error && <p role="alert" className="warn">{error}</p>}
    <div className="flex flex-wrap gap-2">
      <button type="button" disabled={disabled || !peers.length} onClick={sortRelays}>
        <Gauge/>{probing ? '正在测速…' : '测速排序节点'}
      </button>
      <button className="primary" disabled={disabled || !peers.length}>保存并刷新二维码</button>
      <button type="button" className="danger" disabled={disabled} onClick={rotate}>重置 P2P 房间密钥</button>
    </div>
  </form>
}

export function P2pSettings({ status, busy, unavailable, save, rotate }: P2pSettingsProps) {
  const ready = status?.running && status.relayConnected
  const link = status?.p2pLink
  const badge = !status ? (unavailable ? '状态暂不可用' : '正在读取状态…') :
    !status.enabled ? '已关闭' : !status.binaryAvailable ? '未安装内置内核' :
      ready ? '5G 穿透就绪' : status.error ? '连接异常' : '正在连接信令节点'
  return <section className="panel p2p-settings">
    <div className="setting-row">
      <h2><RadioTower/>内置 5G 穿透 (免配置 P2P)</h2>
      <span className={'badge' + (ready ? ' ok' : status?.enabled || unavailable ? ' warn' : '')}><i className="dot"/>{badge}</span>
    </div>
    {status && <>
      <div className="setting-row">
        <strong className="relay-summary">已连 {status.connectedRelayCount}/{status.totalRelayCount} 中继节点 · {status.ipv6Available ? 'IPv6 就绪' : '仅 IPv4'}</strong>
        {link && <span className={'badge' + (link.mode === 'direct' ? ' ok' : '')}>
          <i className="dot"/>
          {link.mode === 'direct' ? (link.ipv6 ? 'IPv6 直连' : 'P2P 直连') : link.mode === 'relay' ? '中继转发' : '链路未知'}
          {link.latencyMs !== null && ' · ' + link.latencyMs + ' ms'}
        </span>}
      </div>
      <div className="setting-row">
        <p>NAT 类型 · {status.natType ?? '未知'}　在线对等数 · {status.peerCount}</p>
        <label className="remote-enable">启用内置 5G 穿透
          <input type="checkbox" role="switch" disabled={busy} checked={status.enabled}
            onChange={e => save({ enabled: e.target.checked })}/>
        </label>
      </div>
      {status.error && <p className="warn">{p2pErrors[status.error] ?? '内置 P2P 状态暂不可用。'}</p>}
      {status.proxyTunDetected && <p className="warn">
        检测到 TUN 代理{status.proxyTunAdapter && '（' + status.proxyTunAdapter + '）'}。远程游戏卡顿时，请在代理软件中将 easytier-core.exe 设为直连，或关闭 TUN 模式。
      </p>}
      {status.enabled && status.running && !status.relayConnected &&
        <p className="warn">当前信令中继未连通，5G 内置穿透暂不可用（局域网 / Tailscale 仍可直接扫码）。如需 5G 穿透，请在下方「高级」填入在线的 EasyTier 中继节点。</p>}
      <details className="remote-checklist">
        <summary>高级：中继节点池与密钥</summary>
        <RelayEditor key={JSON.stringify([status.relayPeers, status.kcpProxy, status.derpMapUrl])}
          status={status} busy={busy} save={save} rotate={rotate}/>
        <RelayHelper key={status.networkName} networkName={status.networkName}/>
      </details>
    </>}
  </section>
}

export function RemoteSettings({ status, busy, save }: {
  status: RemoteStatus; busy: boolean; save: (config: RemoteConfig) => void
}) {
  const { config, endpoints, requiredPorts, tlsPort, tlsCertSha256 } = status
  return <>
    {endpoints.length ? <ul className="endpoint-list">
      {endpoints.map(endpoint => <li key={JSON.stringify(endpoint)}>
        <span className="endpoint-kind">{endpointLabels[endpoint.kind]}</span>
        <span><strong>{endpoint.address}</strong>
          <small>{endpoint.scheme.toUpperCase()} · Companion {endpoint.companionPort} · Apollo {endpoint.apolloPort}</small>
        </span>
      </li>)}
    </ul> : <p>未发现可用地址。连接局域网或启动 Tailscale、ZeroTier 等组网工具后刷新二维码。</p>}
    <div className="setting-row">
      <h3>原生公网 IPv6 直连地址</h3>
      <span className={'badge' + (status.apolloIpv6Enabled ? ' ok' : '')}>
        Apollo IPv6 双栈{status.apolloIpv6Enabled ? '已启用' : '未启用'}
      </span>
    </div>
    {status.ipv6Addresses?.length ? <ul className="endpoint-list">
      {status.ipv6Addresses.map(address => <li key={address}>
        <strong>{address}</strong>
        <small>{status.ipv6Endpoints?.some(endpoint => endpoint.address === address)
          ? '已发布 · HTTPS ' + tlsPort : '未发布'}</small>
      </li>)}
    </ul> : <small>当前未检测到原生公网 IPv6 地址。</small>}
    {!status.apolloIpv6Enabled && <small>请前往「环境体检」启用 Apollo IPv6 原生双栈。</small>}
    <label className="remote-enable">在已配对同步中发布本机公网 IPv6 直连
      <input name="ipv6DirectEnabled" type="checkbox" role="switch" checked={config.ipv6DirectEnabled !== false}
        disabled={busy} onChange={event => save({ ...config, ipv6DirectEnabled: event.target.checked })}/>
    </label>
    {config.remoteHost && config.remoteScheme === 'http' && <p className="warn">原有远程 HTTP 地址已暂停发布。确认 HTTPS 端口后保存。</p>}
    <details>
      <summary>手动配置公网地址与 DDNS</summary>
      <form onSubmit={e => {
        e.preventDefault()
        const fields = new FormData(e.currentTarget)
        save({
          ...config,
          enabled: fields.has('enabled'), remoteHost: String(fields.get('remoteHost')),
          remoteCompanionPort: Number(fields.get('remoteCompanionPort')),
          remoteApolloPort: Number(fields.get('remoteApolloPort')),
          remoteScheme: 'https',
        })
      }}>
        <label className="remote-enable">在二维码中提供远程地址<input name="enabled" type="checkbox" role="switch" defaultChecked={config.enabled}/></label>
        <label>公网 IPv4 / DDNS / Tailscale DNS
          <input name="remoteHost" autoComplete="off" maxLength={253} defaultValue={config.remoteHost}/>
        </label>
        <div className="remote-ports">
          <label>Companion 外部端口<input name="remoteCompanionPort" type="number" required min={1} max={65535} defaultValue={config.remoteCompanionPort}/></label>
          <label>Apollo 外部端口<input name="remoteApolloPort" type="number" required min={1} max={65535} defaultValue={config.remoteApolloPort}/></label>
        </div>
        <p>优先使用 Tailscale 或 ZeroTier。公网连接请将 Companion 的外部端口映射到本机 HTTPS 端口{tlsPort ? ` ${tlsPort}` : '（当前未启用）'}，并使用支持证书固定的手机端扫码。</p>
        {tlsCertSha256 && <p>本机 TLS 证书 SHA-256 <code title={tlsCertSha256}>{tlsCertSha256.slice(0, 16)}…</code></p>}
        <div><button className="primary" disabled={busy}>保存并更新二维码</button></div>
      </form>
    </details>
    <details className="remote-checklist">
      <summary>端口检查清单</summary>
      <ul>{requiredPorts.map(rule => <li key={rule.purpose + rule.protocol}>
        {rule.purpose === 'companion' ? 'Companion' : 'Apollo'} · {rule.protocol} {rule.ports.join('、')}
      </li>)}</ul>
      <p>检查 Windows 入站规则，以及所用路由器或 HTTPS 代理的端口映射。Apollo 管理端口 47990 保留在可信网络。</p>
    </details>
  </>
}

export function UpdateSettings({ manifest, busy, refresh, save }: {
  manifest: UpdateManifest; busy: boolean; refresh: () => void; save: (config: UpdateConfig) => void
}) {
  return <>
    <div className="setting-row">
      <h2><Download/>手机端在线升级 (OTA)</h2>
      <button className="compact" type="button" disabled={busy} onClick={refresh}><RefreshCw/>刷新安装包信息</button>
    </div>
    {manifest.available ? <dl className="update-metadata">
      <div><dt>版本</dt><dd>{manifest.versionName}（{manifest.versionCode}）{manifest.source && ' · ' + apkSources[manifest.source]}</dd></div>
      <div><dt>大小</dt><dd>{(manifest.sizeBytes / 1048576).toLocaleString('zh-CN', { maximumFractionDigits: 2 })} MiB</dd></div>
      <div><dt>SHA-256</dt><dd><code title={manifest.sha256 ?? ''}>{manifest.sha256?.slice(0, 12)}…</code></dd></div>
    </dl> : <p>未发现可用 APK。放入本机更新目录或完成 Android 构建后，刷新安装包信息。</p>}
    <details>
      <summary>编辑更新说明与更新源</summary>
      <form onSubmit={e => {
        e.preventDefault()
        const fields = new FormData(e.currentTarget)
        const externalFeedUrl = String(fields.get('externalFeedUrl')).trim()
        save({ releaseNotes: String(fields.get('releaseNotes')), externalFeedUrl, disableDefaultFeed: !externalFeedUrl })
      }}>
        <label>更新说明<textarea name="releaseNotes" rows={4} maxLength={10000} defaultValue={manifest.releaseNotes}/></label>
        <label>云端 HTTPS 更新源（清空并保存可关闭）
          <input name="externalFeedUrl" type="url" maxLength={2048} defaultValue={manifest.externalFeedUrl}/>
        </label>
        <div><button className="primary" disabled={busy}>保存更新设置</button></div>
      </form>
    </details>
  </>
}

export function PairQr({ image, legacy, remaining, busy, refresh }: {
  image: string; legacy: boolean; remaining: number; busy: boolean; refresh: () => void
}) {
  const [zoomed, setZoomed] = useState(false)
  const [modules, setModules] = useState(0)
  const alt = legacy ? '旧版局域网配对二维码' : '本机一次性配对二维码'
  if (!remaining) return <div className="qr">
    <button disabled={busy} onClick={refresh}><RefreshCw/>二维码已过期，点击刷新</button>
  </div>
  // Keep every module the same number of screen pixels, including on scaled Windows displays.
  // If even two pixels per module won't fit, use all available space.
  const step = modules && modules / window.devicePixelRatio
  const qrImage = <img alt={alt} src={image} onLoad={e => setModules(e.currentTarget.naturalWidth / qrPixelsPerModule)}
    style={step ? { width: `min(100%, max(${2 * step}px, round(down, 100%, ${step}px)))` } : undefined}/>
  return <>
    <div className="qr">{qrImage}</div>
    <div className="flex flex-wrap items-center justify-center gap-3">
      <span className="countdown"><Timer/>剩余 <b>{remaining}</b> 秒</span>
      <button className="compact" aria-haspopup="dialog" onClick={() => setZoomed(true)}><ZoomIn/>放大二维码</button>
    </div>
    {zoomed && <Modal title="放大二维码" close={() => setZoomed(false)}>
      <div className="qr qr-zoom">{qrImage}</div>
    </Modal>}
  </>
}

export function Pair({ hub, reload, busy, run }: Page) {
  const [current, setCurrent] = useState<{
    modern: { image: string; uri: string }; legacy?: { image: string; uri: string }
    end: number; hasEndpoints: boolean; room?: string
  }>()
  const [legacyMode, setLegacyMode] = useState(false)
  const [tick, setTick] = useState(Date.now)
  const [generation, refresh] = useState(0)
  const [copied, setCopied] = useState(false)
  const [remove, setRemove] = useState<Device>()
  const [error, setError] = useState(false)
  const [remote, setRemote] = useState<RemoteStatus>()
  const [p2p, setP2p] = useState<P2pStatus>()
  const [p2pError, setP2pError] = useState(false)
  const [rotateP2p, setRotateP2p] = useState(false)
  const publishedRoom = useRef<string | undefined>(undefined)
  const sessionRequests = useRef(Promise.resolve())
  const [manifest, setManifest] = useState<UpdateManifest>()
  const [remoteError, setRemoteError] = useState(false)
  const [updateError, setUpdateError] = useState(false)
  useEffect(() => {
    let active = true
    void api<RemoteStatus>('/network/remote')
      .then(value => { if (active) setRemote(value) }).catch(() => { if (active) setRemoteError(true) })
    void api<UpdateManifest>('/app/update/manifest')
      .then(value => { if (active) setManifest(value) }).catch(() => { if (active) setUpdateError(true) })
    return () => { active = false }
  }, [])
  useEffect(() => {
    if (busy) return
    let active = true
    let timer: ReturnType<typeof setTimeout>
    const poll = async () => {
      try {
        const status = await api<P2pStatus>('/network/p2p')
        if (!active) return
        setP2p(status)
        setP2pError(false)
      } catch { if (active) setP2pError(true) }
      if (active) timer = setTimeout(poll, 3000)
    }
    void poll()
    return () => { active = false; clearTimeout(timer) }
  }, [busy])
  useEffect(() => {
    // The first poll and QR can arrive in either order. Retry at most once per room
    // change because the backend may omit P2P to fit the QR payload limit.
    if (!current || !p2p || busy) return
    const room = p2p.running ? p2p.networkName : undefined
    if (publishedRoom.current === room) return
    publishedRoom.current = room
    if (current.room !== room) refresh(n => n + 1)
  }, [current, p2p, busy])
  function mutateP2p(change?: P2pChange) {
    void run(async () => {
      const status = change ? await api<P2pStatus>('/network/p2p', 'PUT', change) :
        await api<P2pStatus>('/network/p2p/rotate', 'POST')
      publishedRoom.current = status.running ? status.networkName : undefined
      setP2p(status)
      setP2pError(false)
      setRotateP2p(false)
      setLegacyMode(false)
      refresh(n => n + 1)
      return change ? '内置 P2P 设置已保存，正在刷新二维码。' : 'P2P 房间密钥已重置，正在刷新二维码。'
    })
  }
  useEffect(() => {
    let active = true
    setCurrent(undefined); setError(false); setCopied(false)
    const request = sessionRequests.current.then(() => active ? api<Session>('/pair/session', 'POST') : undefined)
    sessionRequests.current = request.then(() => undefined, () => undefined)
    void Promise.all([request, import('qrcode')]).then(async ([data, { default: QRCode }]) => {
      if (!active || !data) return
      const { qr, uri, legacyUri } = data
      const toImage = async (link: string) => ({
        image: await QRCode.toDataURL(link, { scale: qrPixelsPerModule, margin: 4, errorCorrectionLevel: 'L' }), uri: link,
      })
      const [modern, legacy] = await Promise.all([toImage(uri), legacyUri ? toImage(legacyUri) : undefined])
      if (active) {
        setTick(Date.now())
        setCurrent({ modern, ...(legacy && { legacy }), end: qr.expiresAt, room: qr.p2p?.networkName,
          hasEndpoints: !!(qr.p2p || qr.endpoints?.length || qr.ips.length) })
      }
    }).catch(() => { if (active) setError(true) })
    const timer = setInterval(() => setTick(Date.now()), 300)
    return () => { active = false; clearInterval(timer) }
  }, [generation])
  const remaining = current ? secondsLeft(current.end, tick) : 0
  const paired = current && hub.devices.some(d => d.pairedAt >= current.end - 120000)
  const showingLegacy = !!(legacyMode && current?.legacy)
  const code = showingLegacy ? current?.legacy : current?.modern
  const refreshQr = () => {
    refresh(n => n + 1)
    void run(async () => {
      setRemote(await api<RemoteStatus>('/network/remote'))
      setRemoteError(false)
    })
  }
  const copyUri = async () => {
    if (!code) return
    try { await navigator.clipboard.writeText(code.uri); setCopied(true); setTimeout(() => setCopied(false), 2000) } catch { /* clipboard optional */ }
  }
  return <>
    <Heading title="手机配对"/>
    <div className="pair-columns">
      <div className="stack">
        <section className="panel pair">
          <h2><QrCode/>扫码连接本机</h2>
          <p>通过局域网、内置 P2P、VPN 或已配置的远程地址扫码绑定。</p>
          {code && !paired ? <PairQr image={code.image} legacy={showingLegacy} remaining={remaining} busy={busy} refresh={refreshQr}/> :
            <div className="qr">{paired ? <span className="ok"><Check/> 配对成功</span> : error ? '生成失败' : '正在生成…'}</div>}
          {current && !current.hasEndpoints && <p className="warn">未检测到可用地址，联网后请刷新。</p>}
          <div className="qr-actions">
            <button disabled={busy || (!current && !error)} onClick={refreshQr}><RefreshCw/>刷新二维码</button>
            {current?.legacy && !paired && !!remaining && <button onClick={() => {
              setLegacyMode(!showingLegacy)
              setCopied(false)
            }}>{showingLegacy ? '切换跨网配对码' : '使用旧版局域网码'}</button>}
            {current && !paired && !!remaining && <button onClick={() => void copyUri()}><Copy/>{copied ? '已复制链接' : '复制配对链接'}</button>}
          </div>
        </section>
        <section className="panel devices">
          <h2>已配对设备 · {hub.devices.length}</h2>
          {!hub.devices.length && <p className="mt-3">暂无已配对设备</p>}
          {hub.devices.map(d => <div key={d.deviceId} className="setting-row">
            <Smartphone/><div className="flex-1"><h3>{d.deviceName}</h3><p>{d.model} · {timeText(d.pairedAt)}</p></div>
            <button className="danger" onClick={() => setRemove(d)}><Unlink2/>吊销权限</button></div>)}
        </section>
      </div>
      <div className="stack">
        <P2pSettings status={p2p} busy={busy} unavailable={p2pError} save={mutateP2p} rotate={() => setRotateP2p(true)}/>
        <section className="panel pair-settings">
          <h2><Network/>跨网与远程连接</h2>
          {remote ? <RemoteSettings status={remote} busy={busy} save={config => void run(async () => {
            setRemote(await api<RemoteStatus>('/network/remote', 'PUT', config))
            if (config.ipv6DirectEnabled !== remote.config.ipv6DirectEnabled) return 'IPv6 直连发布设置已保存，已配对设备下次同步时生效。'
            setLegacyMode(false)
            refresh(n => n + 1)
            return '远程连接设置已保存，正在更新二维码。'
          })}/> : <p>{remoteError ? '无法读取跨网设置。' : '正在读取网络地址…'}</p>}
        </section>
        <section className="panel pair-settings">
          {manifest ? <UpdateSettings manifest={manifest} busy={busy} refresh={() => void run(async () => {
            setManifest(await api<UpdateManifest>('/app/update/manifest'))
            return '安装包信息已刷新。'
          })} save={config => void run(async () => {
            setManifest(await api<UpdateManifest>('/app/update/config', 'PUT', config))
            return '更新设置已保存。'
          })}/> : <><h2><Download/>手机端在线升级 (OTA)</h2><p>{updateError ? '无法读取安装包信息。' : '正在读取安装包信息…'}</p></>}
        </section>
        <section className="panel presets">
          <h2><Gauge/>真我 GT8 Pro 专属推荐档位</h2>
          <div className="preset-list">
            {hub.presets.map(p => <div key={p.id} className={'preset ' + (p.recommended ? 'preferred' : '')}>
              <h3>{p.name}{p.recommended && <span className="badge ok">推荐</span>}</h3>
              <strong>{p.width}×{p.height} <span>@ {p.fps}Hz</span></strong>
              <small>{p.codec} {p.bitDepth}-bit {p.hdr && 'HDR'} · {p.bitrateMbps} Mbps</small>
            </div>)}
          </div>
        </section>
      </div>
    </div>
    {rotateP2p && <Modal title="重置 P2P 房间密钥" close={() => setRotateP2p(false)}>
      <p>当前 P2P 连接将断开。手机可通过局域网重新获取连接信息，或扫描新的二维码。</p>
      <button className="danger" disabled={busy} onClick={() => mutateP2p()}>确认重置</button>
    </Modal>}
    {remove && <Modal title="吊销设备权限" close={() => setRemove(undefined)}>
      <p>「{remove.deviceName}」将立即失去 Companion 访问权限，重新扫码后才能连接。</p>
      <button disabled={busy} className="danger" onClick={() => run(async () => {
        await api('/devices/' + encodeURIComponent(remove.deviceId), 'DELETE')
        setRemove(undefined); refresh(n => n + 1); await reload(); return '已吊销设备权限。'
      })}>确认吊销</button>
    </Modal>}
  </>
}
