import { expect, it, vi } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { About, Diagnostics } from '../src/Diagnostics'
import { ControllerPreview } from '../src/Layouts'
import { Library } from '../src/Library'
import { Pair, PairQr, P2pSettings, RelayChip, RemoteSettings, UpdateSettings } from '../src/Pair'
import { Onboarding } from '../src/Onboarding'
import { TelemetryStrip } from '../src/ui'
import { api, hasLongshot, longshot, secondsLeft, syncApolloMessage, templateKey, type Game, type HostTelemetry,
  type Hub, type Layout, type Page, type P2pStatus } from '../src/api'

it('shows built-in P2P, remote access, OTA and the existing pairing controls', () => {
  const props: Page = { hub: { games: [], layouts: [], devices: [], presets: [] }, reload: async () => {},
    run: async () => {}, scan: async () => {}, busy: false, scanning: false }
  const markup = renderToStaticMarkup(<Pair {...props}/>)
  expect(markup).toContain('内置 5G 穿透 (免配置 P2P)')
  for (const label of ['跨网与远程连接', '手机端在线升级 (OTA)', '刷新二维码', '已配对设备'])
    expect(markup).toContain(label)
})

const status: P2pStatus = {
  enabled: true, running: true, binaryAvailable: true, relayConnected: true,
  natType: 'FullCone', peerCount: 2, networkName: 'pr-' + 'a'.repeat(24),
  relayPeers: ['udp://161.33.207.13:51010', 'wss://relay.example:443/et'], hostIp: '10.126.127.1', error: null,
  connectedRelayCount: 1, totalRelayCount: 2, ipv6Available: true,
  relays: [
    { url: 'udp://161.33.207.13:51010', protocol: 'udp', connected: true, latencyMs: 118.2 },
    { url: 'wss://relay.example:443/et', protocol: 'wss', connected: false, latencyMs: null },
  ],
  p2pLink: { mode: 'direct', latencyMs: 38.9, lossPct: 0, tunnelProto: 'udp', ipv6: false },
}

it('renders P2P readiness, NAT, peers and the local management controls', () => {
  const props = { status, busy: false, save: () => {}, rotate: () => {} }
  const markup = renderToStaticMarkup(<P2pSettings {...props}/>)
  for (const label of ['5G 穿透就绪', 'FullCone', '在线对等数 · 2', 'role="switch"',
    '高级：中继节点池与密钥', ...status.relayPeers, '保存并刷新二维码', '重置 P2P 房间密钥',
    '已连 1/2 中继节点 · IPv6 就绪', 'P2P 直连 · 38.9 ms', '已连 · 118.2 ms', 'WSS', '未连',
    '最多 8 个节点', 'wss://your-domain.com:443/easytier', '测速排序节点']) {
    expect(markup).toContain(label)
  }
  for (const [change, label] of [
    [{ relayConnected: false }, '正在连接信令节点'],
    [{ running: false, relayConnected: false, binaryAvailable: false }, '未安装内置内核'],
    [{ running: false, relayConnected: false, enabled: false }, '已关闭'],
  ] as const) expect(renderToStaticMarkup(<P2pSettings {...props} status={{ ...status, ...change }}/>)).toContain(label)
})

it('renders KCP and optional HTTPS DERP settings with copyable relay commands using only the room name', () => {
  const secret = 'b'.repeat(64)
  const fixture = { ...status, networkSecret: secret }
  const render = (change: Partial<P2pStatus>) => renderToStaticMarkup(
    <P2pSettings status={{ ...fixture, ...change }} busy={false} save={() => {}} rotate={() => {}}/>)
  const html = render({})
  expect(html).toContain('TCP 弱网 KCP 加速')
  expect(html).toMatch(/<input[^>]*name="kcpProxy"[^>]*checked=""/)
  expect(html).toContain('DERP Map (HTTPS)')
  expect(html).toContain('name="derpMapUrl"')
  const custom = render({ kcpProxy: false, derpMapUrl: 'https://relay.net/map' })
  expect(custom).not.toMatch(/<input[^>]*name="kcpProxy"[^>]*checked=""/)
  expect(custom).toContain('value="https://relay.net/map"')
  for (const label of ['1 分钟自建国内低延迟专属中继', 'docker run', 'easytier/easytier:', './easytier-core',
    '复制 Docker 命令', '复制 Linux 单文件 命令']) expect(html).toContain(label)
  expect(html.split('--relay-network-whitelist ' + status.networkName)).toHaveLength(3)
  expect(html).not.toContain(secret)
  expect(html).not.toMatch(/networkSecret|--network-secret/)
  expect(render({ networkName: 'bad; command' })).not.toContain('docker run')
})

it('warns about TUN interference only when detected, with or without an adapter name', () => {
  const render = (change: Partial<P2pStatus>) => renderToStaticMarkup(
    <P2pSettings status={{ ...status, ...change }} busy={false} save={() => {}} rotate={() => {}}/>)
  const markup = render({ proxyTunDetected: true, proxyTunAdapter: 'ChatGPTSplit' })
  expect(markup).toContain('<p class="warn">检测到 TUN 代理（ChatGPTSplit）')
  expect(markup).toContain('easytier-core.exe')
  expect(markup).toContain('关闭 TUN 模式')
  expect(render({ proxyTunDetected: true, proxyTunAdapter: null })).toContain('检测到 TUN 代理。')
  expect(render({})).not.toContain('TUN 代理')
  expect(render({ proxyTunDetected: false })).not.toContain('TUN 代理')
})

it('labels only proxied probe results, including zero millisecond responses', () => {
  const row = { url: 'tcp://relay.net:90', protocol: 'tcp' as const, reachable: true, latencyMs: 0 }
  const label = '（经代理，延迟仅供参考）'
  const markup = renderToStaticMarkup(<RelayChip row={{ ...row, proxied: true }}/>)
  expect(markup).toContain('可达 · 0 ms')
  expect(markup).toContain(label)
  expect(renderToStaticMarkup(<RelayChip row={{ ...row, proxied: false }}/>)).not.toContain(label)
  expect(renderToStaticMarkup(<RelayChip row={row}/>)).not.toContain(label)
})

it('distinguishes the actual IPv6 direct link from a relay or no client', () => {
  const render = (p2pLink: P2pStatus['p2pLink']) => renderToStaticMarkup(
    <P2pSettings status={{ ...status, p2pLink, ipv6Available: false }} busy={false} save={() => {}} rotate={() => {}}/>)
  expect(render({ ...status.p2pLink!, ipv6: true, tunnelProto: 'udp6' })).toContain('IPv6 直连 · 38.9 ms')
  expect(render({ ...status.p2pLink!, mode: 'relay', latencyMs: 160 })).toContain('中继转发 · 160 ms')
  expect(render(null)).toContain('仅 IPv4')
  expect(render(null)).not.toMatch(/直连|中继转发|链路未知/)
})

it('posts the unsaved relay draft for 测速排序节点 without applying the result to settings', async () => {
  const draft = ['tcp://relay.net:9', 'wss://relay.net/et']
  const result = { recommendedPeers: ['wss://relay.net:443/et', draft[0]], results: [
    { url: 'wss://relay.net:443/et', protocol: 'wss', reachable: true, latencyMs: 42 },
    { url: draft[0], protocol: 'tcp', reachable: false, latencyMs: null },
  ] }
  const fetcher = vi.fn(async () => Response.json(result))
  vi.stubGlobal('fetch', fetcher)
  try {
    expect(await api.probeP2pRelays(draft)).toEqual(result)
    expect(fetcher).toHaveBeenCalledExactlyOnceWith('/api/v1/network/p2p/probe',
      expect.objectContaining({ method: 'POST', body: JSON.stringify({ relayPeers: draft }) }))
    fetcher.mockImplementationOnce(async () => Response.json({ error: 'invalid_p2p_config' }, { status: 400 }))
    await expect(api.probeP2pRelays([])).rejects.toThrow('1 到 8 个')
  } finally { vi.unstubAllGlobals() }
})

it('offers relay guidance only for a running, enabled P2P core without a relay', () => {
  const render = (change: Partial<typeof status>) => renderToStaticMarkup(
    <P2pSettings status={{ ...status, relayConnected: false, p2pLink: null, ...change }} busy={false} save={() => {}} rotate={() => {}}/>)
  const hint = '当前信令中继未连通，5G 内置穿透暂不可用（局域网 / Tailscale 仍可直接扫码）。如需 5G 穿透，请在下方「高级」填入在线的 EasyTier 中继节点。'
  expect(render({})).toContain(hint)
  for (const change of [{ enabled: false }, { running: false }, { relayConnected: true }])
    expect(render(change)).not.toContain(hint)
})

it('offers zoom for both live QR variants and replaces expired images with an inline refresh', () => {
  const props = { image: 'test-qr.png', legacy: false, busy: false, refresh: () => {} }
  for (const legacy of [false, true]) {
    const markup = renderToStaticMarkup(<PairQr {...props} legacy={legacy} remaining={1}/>)
    expect(markup).toContain(legacy ? '旧版局域网配对二维码' : '本机一次性配对二维码')
    expect(markup).toContain('aria-haspopup="dialog"')
    expect(markup).toContain('放大二维码')
    expect(markup).not.toContain('二维码已过期')
  }
  const expired = renderToStaticMarkup(<PairQr {...props} remaining={0}/>)
  expect(expired).toContain('<div class="qr"><button')
  expect(expired).toContain('二维码已过期，点击刷新')
  expect(expired).not.toContain('放大二维码')
  expect(expired).not.toContain('<img')
})

it('renders ordered LAN, VPN and remote destinations with the preset ports and HTTPS selection', () => {
  const markup = renderToStaticMarkup(<RemoteSettings busy={false} save={() => {}}
    status={{ config: { enabled: true, remoteHost: 'pc.example.net', remoteCompanionPort: 443, remoteApolloPort: 48989,
      remoteScheme: 'https', updateFeedUrl: '' }, tlsPort: 19528, tlsCertSha256: 'abcdef1234567890'.repeat(4), endpoints: [
      { address: '192.168.2.9', kind: 'lan', companionPort: 19527, apolloPort: 47989, scheme: 'http' },
      { address: '100.64.2.9', kind: 'vpn', companionPort: 19527, apolloPort: 47989, scheme: 'http' },
      { address: 'pc.example.net', kind: 'remote', companionPort: 443, apolloPort: 48989, scheme: 'https' },
    ], requiredPorts: [{ protocol: 'UDP', purpose: 'apollo', ports: ['47998-48000', 48010] }] }}/>)
  expect(markup.indexOf('192.168.2.9')).toBeLessThan(markup.indexOf('100.64.2.9'))
  expect(markup.indexOf('100.64.2.9')).toBeLessThan(markup.indexOf('pc.example.net'))
  for (const label of ['VPN / 组网', '端口检查清单', 'UDP 47998-48000、48010', 'name="remoteHost"',
    'HTTPS 端口 19528', 'abcdef1234567890…', 'Tailscale', 'ZeroTier', '保存并更新二维码'])
    expect(markup).toContain(label)
  expect(markup).toMatch(/<details><summary>[^<]*DDNS<\/summary><form[^>]*>.*name="remoteHost".*<\/form><\/details>/)
})

it('distinguishes detected IPv6 from paired publication and points to the Apollo dual-stack setting', () => {
  const address = '240e::a'
  const render = (enabled: boolean, publish: boolean) => renderToStaticMarkup(<RemoteSettings busy={false} save={() => {}}
    status={{ config: { enabled: false, remoteHost: '', remoteCompanionPort: 19528, remoteApolloPort: 47989,
      remoteScheme: 'https', updateFeedUrl: '', ipv6DirectEnabled: publish }, tlsPort: 19528, endpoints: [],
      requiredPorts: [], apolloIpv6Enabled: enabled, ipv6Addresses: [address], ipv6Endpoints: enabled && publish ?
        [{ address, companionPort: 19528, apolloPort: 47989, scheme: 'https', kind: 'ipv6' }] : [] }}/>)
  const pending = render(false, true)
  for (const label of ['原生公网 IPv6 直连地址', address, 'Apollo IPv6 双栈未启用', '「环境体检」', '未发布',
    '在已配对同步中发布本机公网 IPv6 直连']) expect(pending).toContain(label)
  expect(pending).toMatch(/<input[^>]*name="ipv6DirectEnabled"[^>]*checked=""/)
  expect(render(true, true)).toContain('Apollo IPv6 双栈已启用')
  expect(render(true, true)).toContain('已发布 · HTTPS 19528')
  expect(render(true, false)).not.toContain('已发布')
  expect(render(true, false)).not.toMatch(/<input[^>]*name="ipv6DirectEnabled"[^>]*checked=""/)
})

it('renders installed APK details, edits, a refresh action and an unavailable state', () => {
  const manifest = { available: true, versionName: '20.3.0', versionCode: 58, sha256: 'a'.repeat(64),
    sizeBytes: 2 * 1048576, source: 'hosted' as const, releaseNotes: '修复远程连接', externalFeedUrl: 'https://example.net/ota.json' }
  const props = { busy: false, refresh: () => {}, save: () => {} }
  const markup = renderToStaticMarkup(<UpdateSettings manifest={manifest} {...props}/>)
  for (const label of ['20.3.0（58）', '2 MiB', 'aaaaaaaaaaaa…', '刷新安装包信息', '保存更新设置',
    '修复远程连接', 'https://example.net/ota.json'])
    expect(markup).toContain(label)
  const missing = renderToStaticMarkup(<UpdateSettings manifest={{ ...manifest, available: false }} {...props} busy/>)
  expect(missing).toContain('未发现可用 APK')
  expect(missing).toContain('disabled=""')
  expect(missing).not.toContain('SHA-256')
})

it('shows current GPU load, temperature, VRAM, isolated display mode and the emergency action', () => {
  const telemetry: HostTelemetry = {
    p2pLink: null,
    gpu: { name: 'RTX 3060', utilPercent: 54, tempC: 49, vramUsedMb: 2048, vramTotalMb: 6144 },
    cpuLoadPercent: 21, memory: { usedMb: 6500, totalMb: 16000 }, activeGame: null, encodingProfile: null,
    display: { topology: 'extended', virtualDisplayWidth: 2560, virtualDisplayHeight: 1440, virtualDisplayHz: 144 },
  }
  const markup = renderToStaticMarkup(<TelemetryStrip telemetry={telemetry} busy={false} restore={() => {}}/>)
  for (const label of ['RTX 3060', '54%', '49°C', '2048/6144 MB', '独立扩展屏', '2560×1440@144Hz', '恢复单屏'])
    expect(markup).toContain(label)
  const unavailable = renderToStaticMarkup(<TelemetryStrip telemetry={{ ...telemetry, gpu: null,
    display: { topology: 'single_physical' } }} busy restore={() => {}}/>)
  expect(unavailable).toContain('GPU 遥测不可用')
  expect(unavailable).toContain('disabled=""')
  expect(unavailable).not.toContain('2560×1440')
})

it('renders discovery and search controls and prioritizes recently played games with adapter badges', () => {
  const games = [
    { id: 'first', name: 'Earlier game', sourcePath: 'C:/Earlier.exe', lastPlayedAt: 10 },
    { id: 'second', name: 'Newest game', sourcePath: 'C:/Newest.exe', lastPlayedAt: 20, playCount: 2,
      configAdapter: { supported: true, label: 'Unreal Engine' } },
  ] as Game[]
  const props: Page = { hub: { games, layouts: [], devices: [], presets: [] }, reload: async () => {},
    run: async () => {}, scan: async () => {}, busy: false, scanning: false }
  const markup = renderToStaticMarkup(<Library {...props}/>)
  expect(markup).toContain('aria-label="搜索游戏"')
  expect(markup).toContain('扫描本机游戏 (Steam/Epic/快捷方式)')
  expect(markup).toContain('最近游玩 · 2 次')
  expect(markup).toContain('Unreal Engine')
  expect(markup.indexOf('Newest game')).toBeLessThan(markup.indexOf('Earlier game'))
  const hero = markup.match(/<section[^>]*aria-label="精选游戏"[^>]*>(.*?)<\/section>/)?.[1]
  for (const label of ['Newest game', '本地试跑', '同步到 Apollo', '手柄方案', '最近游玩']) expect(hero).toContain(label)
  expect(markup.match(/<article/g)).toHaveLength(games.length)
  const empty = renderToStaticMarkup(<Library {...props} hub={{ ...props.hub, games: [] }}/>)
  expect(empty).not.toContain('精选游戏')
  expect(empty).toContain('拖放快捷方式')
})

it('bounds the QR timer on both sides of the two-minute interval', () => {
  expect([0,1000,1001,120999,121000,125000].map(t => secondsLeft(121000, t))).toEqual([120,120,120,1,0,0])
})

it('does not rediscover a renamed Longshot entry with a matching source or target', () => {
  expect(hasLongshot([])).toBe(false)
  expect(hasLongshot([{ sourcePath: longshot.toUpperCase() + '\\Longshot.lnk' } as Game])).toBe(true)
  expect(hasLongshot([{ sourcePath: 'x', executable: longshot + '\\LongshotLauncher.exe' } as Game])).toBe(true)
})

it('renders scaled sticks, DPAD, macros, touch area and buttons and separates custom identities', () => {
  const layout: Layout = {
    layoutId: 'preset_action_standard', name: 'test', gameId: 'g', updatedAt: 0, settings: {}, version: 1,
    controls: [
      { id: '1', type: 'BUTTON', label: 'A', x: .5, y: .5, radius: .1 },
      { id: '2', type: 'JOYSTICK', binding: 'LEFT_STICK', x: .1, y: .6 },
      { id: '3', type: 'TOUCH_LOOK_PAD', x: .5, y: .1, width: .4, height: .7 },
      { id: '4', type: 'MACRO_BUTTON', bindings: ['LB','RB'], x: .8, y: .8 },
      { id: '5', type: 'DPAD', x: .35, y: .65 },
    ],
  }
  const svg = renderToStaticMarkup(<ControllerPreview layout={layout}/>)
  for (const text of ['0 0 1568 720','translate(784 360)','触控视角','LB+RB','>L<','>A<','M-1 -3']) {
    expect(svg).toContain(text)
  }
  expect(templateKey(layout)).toBe('preset_action_standard')
  expect(templateKey({ ...layout, updatedAt: 1 })).toBe('game:g')
})

it('renders unified managed engine status, one-click bootstrap, desktop shortcut action and sync feedback', () => {
  const baseHub: Hub = { games: [], devices: [], layouts: [], presets: [], health: { version: '20.9.0', hostName: 'PC' } }
  const makePage = (apollo: Hub['apollo']): Page => ({
    hub: { ...baseHub, apollo },
    reload: async () => {},
    run: async () => {},
    busy: false,
    scan: async () => {},
    scanning: false,
    openOnboarding: () => {},
  })

  const unmanagedHtml = renderToStaticMarkup(<Diagnostics {...makePage({ credentialsConfigured: false, configDir: 'E:\\Apollo\\config' })}/>)
  expect(unmanagedHtml).toContain('内置串流引擎状态')
  expect(unmanagedHtml).toContain('打开快速上手向导')
  expect(unmanagedHtml).toContain('一键自动初始化串流引擎')
  expect(unmanagedHtml).toContain('高级：修改外部引擎凭据')

  const managedHtml = renderToStaticMarkup(<Diagnostics {...makePage({ credentialsConfigured: true, configDir: 'E:\\Apollo\\config' })}/>)
  for (const [runtimeMode, label] of [
    ['managed_child', '单一体托管运行中 · 同开同关'],
    ['external_service', '当前由旧版独立 Apollo 系统服务提供串流'],
    ['stopped', '启动内置串流引擎'],
  ] as const) {
    const html = renderToStaticMarkup(<Diagnostics {...makePage({ credentialsConfigured: true, configDir: '', runtimeMode })}/>)
    expect(html).toContain(label)
    expect(html.includes('switch-to-single-app.ps1')).toBe(runtimeMode === 'external_service')
    expect(html.includes('同开同关')).toBe(runtimeMode === 'managed_child')
  }
  expect(managedHtml).toContain('重载引擎')
  expect(managedHtml.match(/name="encoding-profile"/g)).toHaveLength(4)
  for (const label of ['value="wan_stable"', '跨网稳连（防突发高容错）', 'Apollo 跨网网络能力',
    'IPv6 原生双栈', 'UPnP 自动端口映射', 'name="ipv6Enabled"', 'name="upnpEnabled"']) expect(managedHtml).toContain(label)
  for (const label of ['NVENC 低延迟编码预设', '极速竞技', '均衡 2K144', '超清画质', '免 UAC 开机自启',
    'setup-autostart.ps1', '复制安装命令', '复制查询命令', '复制卸载命令']) expect(managedHtml).toContain(label)
  expect(managedHtml).toContain('独享虚拟屏 · 串流时自动熄灭电脑屏')
  expect(managedHtml).toContain('双屏独立扩展 · 电脑照常用，手机独享独立虚拟屏（推荐）')

  const nonElevatedHtml = renderToStaticMarkup(<Diagnostics {...makePage({
    credentialsConfigured: true,
    configDir: 'E:\\Apollo\\config',
    runtimeMode: 'managed_child',
    elevated: false,
    virtualDisplayApiAvailable: false,
    lastVirtualDisplayError: 'Trying to apply display device settings. API is available: false',
    nonAsciiDevices: [{ name: '真我GT8 Pro', sanitizedName: 'GT8 Pro' }],
  })}/>)
  expect(nonElevatedHtml).toContain('SudoVDA 独立虚拟屏隔离需管理员权限')
  expect(nonElevatedHtml).toContain('relaunch-elevated.ps1')
  expect(nonElevatedHtml).toContain('检测到非 ASCII 配对设备名')
  expect(nonElevatedHtml).toContain('真我GT8 Pro → GT8 Pro')
  expect(nonElevatedHtml).toContain('一键修复配对设备名（保留证书）')

  const aboutHtml = renderToStaticMarkup(<About {...makePage({ credentialsConfigured: true, configDir: 'E:\\Apollo\\config' })}/>)
  expect(aboutHtml).toContain('生成桌面快捷方式')
  expect(aboutHtml).toContain('v20.9.0')
  expect(aboutHtml).toContain('检查桌面端更新')

  expect(syncApolloMessage({ changed: true, managed: 1, reloaded: true })).toContain('自动重载引擎，手机端立即可玩')
  expect(syncApolloMessage({ changed: false, managed: 1, reloaded: false })).toContain('已是最新配置')
})

it('renders the install, bootstrap and scan/pair onboarding stages from Apollo status', () => {
  const apollo = { credentialsConfigured: false, configDir: 'C:/Apollo/config', binaryPath: null }
  const props = { busy: false, run: async () => {}, reload: async () => {}, dismiss: () => {}, scanGames: () => {} }
  const install = renderToStaticMarkup(<Onboarding {...props} apollo={apollo}/>)
  for (const text of ['PocketRig 快速上手向导', '关闭向导', 'Apollo + SudoVDA', '下载、校验并打开安装程序',
    'https://github.com/ClassicOldSong/Apollo/releases/latest', '刷新安装状态']) expect(install).toContain(text)
  const installed = { ...apollo, binaryPath: 'C:/Apollo/sunshine.exe' }
  const bootstrap = renderToStaticMarkup(<Onboarding {...props} apollo={installed} busy/>)
  expect(bootstrap).toContain('一键初始化串流引擎')
  expect(bootstrap).toContain('disabled=""')
  expect(bootstrap).not.toContain('下载、校验并打开安装程序')
  const finish = renderToStaticMarkup(<Onboarding {...props} apollo={{ ...installed, managedReady: true }}/>)
  expect(finish).toContain('扫描本机游戏')
  expect(finish).toContain('href="#pair"')
  expect(finish).not.toContain('一键初始化串流引擎')
})
