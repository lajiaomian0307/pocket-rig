export interface Game {
  adaptGameConfig?: boolean
  configAdapter?: { id: string; label: string; supported: boolean; backupPending: boolean }
  id: string; name: string; sourcePath: string; iconUrl: string | null; executable: string
  args: string; workingDir: string; launchMode: 'cmd' | 'detached'; apolloAppName: string
  defaultLayoutId: string; useVirtualDisplay: boolean; apolloManaged: boolean
  lastPlayedAt?: number; playCount?: number
}
export type EncodingProfile = 'ultra_low_latency' | 'balanced_2k144' | 'cinema_hq' | 'wan_stable'
export interface ApolloNetworkMode { ipv6Enabled: boolean; upnpEnabled: boolean }
export interface HostTelemetry {
  p2pLink: P2pLinkQuality | null
  gpu: { name: string; utilPercent: number; tempC: number; vramUsedMb: number; vramTotalMb: number } | null
  cpuLoadPercent: number | null
  memory: { usedMb: number; totalMb: number }
  display: { topology: 'single_physical' | 'extended' | 'cloned' | 'virtual_only' | 'unknown'
    virtualDisplayWidth?: number; virtualDisplayHeight?: number; virtualDisplayHz?: number }
  activeGame: { id: string; name: string } | null
  encodingProfile: EncodingProfile | null
}
export interface GameCandidate {
  source: 'steam' | 'epic' | 'shortcut' | 'longshot'
  name: string; path: string; executable: string; workingDir: string; alreadyImported: boolean
}
export interface BatchImport {
  imported: Game[]; failures: Array<{ path: string; error: string }>
  sync?: SyncApolloResponse; syncError?: string
}
export interface Device { deviceName: string; deviceId: string; model: string; pairedAt: number }
export interface Preset {
  id: string; name: string; width: number; height: number; fps: number; bitrateMbps: number
  codec: string; bitDepth: number; hdr: boolean; recommended: boolean
}
export interface Control {
  id: string; type: string; binding?: string; label?: string; bindings?: string[]
  x: number; y: number; width?: number; height?: number; radius?: number
}
export interface Layout {
  layoutId: string; gameId: string; name: string; updatedAt: number; controls: Control[]
  version: number; settings: Record<string, number | boolean>
}
export interface Endpoint {
  address: string; companionPort: number; apolloPort: number
  kind: 'lan' | 'vpn' | 'remote' | 'ipv6'; scheme: 'http' | 'https'
}
export interface RemoteConfig {
  enabled: boolean; remoteHost: string; remoteCompanionPort: number; remoteApolloPort: number
  remoteScheme: Endpoint['scheme']; updateFeedUrl: string; ipv6DirectEnabled?: boolean
}
export interface RemoteStatus {
  config: RemoteConfig; endpoints: Endpoint[]
  ipv6Addresses?: string[]; ipv6Endpoints?: Endpoint[]
  apolloIpv6Enabled?: boolean; apolloUpnpEnabled?: boolean
  tlsPort: number; tlsCertSha256?: string
  requiredPorts: Array<{ protocol: 'TCP' | 'UDP'; ports: Array<number | string>; purpose: 'companion' | 'apollo' }>
}
export interface P2pRelayState {
  url: string; protocol: 'udp' | 'tcp' | 'ws' | 'wss'; connected: boolean; latencyMs: number | null
}
export interface RelayProbeResult extends Omit<P2pRelayState, 'connected'> {
  reachable: boolean; proxied?: boolean
}
export interface RelayProbe {
  results: RelayProbeResult[]
  recommendedPeers: string[]
}
export interface P2pLinkQuality {
  mode: 'direct' | 'relay' | 'unknown'; latencyMs: number | null; lossPct: number | null
  tunnelProto: string | null; ipv6: boolean
}
export interface P2pStatus {
  enabled: boolean; running: boolean; binaryAvailable: boolean; relayConnected: boolean
  kcpProxy?: boolean; derpMapUrl?: string
  connectedRelayCount: number; totalRelayCount: number; relays: P2pRelayState[]
  ipv6Available: boolean; p2pLink: P2pLinkQuality | null
  proxyTunDetected?: boolean; proxyTunAdapter?: string | null
  natType: string | null; peerCount: number; networkName: string; relayPeers: string[]
  hostIp: string; error: string | null
}
export interface UpdateConfig { releaseNotes: string; externalFeedUrl: string; disableDefaultFeed?: boolean }
export interface DesktopUpdate {
  currentVersion: string; latestVersion: string | null; hasUpdate: boolean; releaseUrl: string
}
export interface UpdateManifest extends UpdateConfig {
  available: boolean; versionCode: number | null; versionName: string | null
  sizeBytes: number; sha256: string | null; source: 'hosted' | 'release' | 'debug' | null
}
export interface Session {
  qr: { expiresAt: number; ips: string[]; endpoints?: Endpoint[]; p2p?: { networkName: string } }
  uri: string; legacyUri?: string | null
}
export type Status = 'ok' | 'warn' | 'error'
export interface Check { id: string; title: string; status: Status; summary: string; fixActionId?: string }
export interface Doctor { overall: Status; checkedAt: number; checks: Check[] }
export interface Local { ips: string[]; host: string; port: number; dataDir: string; mdns: boolean; longshot: boolean }
export interface Apollo {
  runtimeMode?: 'managed_child' | 'external_service' | 'stopped' | 'not_installed'
  enginePid?: number | null
  credentialsConfigured: boolean
  configDir: string
  managedReady?: boolean
  hasExistingState?: boolean
  binaryPath?: string | null
  elevated?: boolean
  virtualDisplayApiAvailable?: boolean | null
  lastVirtualDisplayError?: string | null
  nonAsciiDevices?: Array<{ name: string; sanitizedName: string }>
}
export interface BootstrapResponse {
  mode: 'managed' | 'external_auth_needed'
  ready: boolean
  initialized?: boolean
  reason?: string
}
export interface SyncApolloResponse {
  changed: boolean
  managed: number
  backup?: string | null
  reloaded: boolean
}
export interface ShortcutResponse {
  shortcutPath: string
  created: boolean
}
export interface Health { version: string; hostName: string }
export interface Hub {
  health?: Health; local?: Local; apollo?: Apollo; doctor?: Doctor
  games: Game[]; devices: Device[]; layouts: Layout[]; presets: Preset[]
}
export type Run = (operation: () => Promise<string | void>) => Promise<void>
export interface Page {
  hub: Hub
  reload: () => Promise<void>
  run: Run
  busy: boolean
  scan: () => Promise<void>
  scanning: boolean
  openOnboarding?: () => void
}
declare global {
  interface Window {
    gameConnector?: {
      pickGameSource(kind: 'file' | 'folder'): Promise<string | null>
      openExternal(url: string): Promise<void>
    }
  }
}
const errors: Record<string,string> = {
  invalid_p2p_config: '请输入 1 到 8 个不同的公网中继地址，每行一个。DERP Map 须为不含账号和密码的 HTTPS 地址，也可留空。',
  p2p_config_unavailable: '无法保存内置 P2P 设置，请检查本机数据目录权限。',
  apollo_not_configured: '找不到 Apollo 配置目录，请先在环境体检中查看安装指引。',
  apollo_not_installed: '未检测到本地 Apollo 串流引擎，请先按体检指引安装 Apollo。',
  apollo_already_installed: '检测到现有 Apollo，请刷新安装状态。',
  apollo_install_in_progress: 'Apollo 安装正在进行，请完成安装程序中的操作。',
  apollo_install_failed: '安装程序未完成。可以重试，或前往 Apollo 官方发布页。',
  apollo_unreachable: '本地串流引擎暂时不可达，请确认 Apollo 服务正在运行。',
  bootstrap_failed: '自动初始化串流引擎失败，请检查安装目录与写入权限。',
  save_in_progress: '正在保存或初始化引擎凭据，请稍候再试。',
  shortcut_failed: '无法生成桌面快捷方式，请检查桌面目录权限与构建状态。',
  invalid_apollo_apps: 'Apollo 应用列表格式异常，未覆盖原文件。',
  invalid_apollo_state: 'Apollo 配对状态文件格式异常，已保护原文件未做修改。',
  apollo_apps_changed: 'Apollo 应用列表已变化，请重新同步。',
  invalid_layout: '布局格式不符合要求，请检查控件和坐标。',
  layout_conflict: '布局已由其他设备更新，请重新选择布局后再试。',
  invalid_credentials: '请填写有效的账号和密码。',
  missing_source: '找不到该路径，请确认文件或目录存在。',
  unsupported_source: '请选择 .lnk、.exe 或游戏文件夹。',
  unsupported_target: '快捷方式需要指向本地 .exe。',
  no_launch_target: '该目录下没有 .lnk 或 .exe 文件。',
  invalid_local_path: '请输入完整的本地 Windows 路径。',
  missing_executable: '快捷方式指向的程序不存在。',
  invalid_game_target: '无法启动，请检查程序和工作目录。',
  launch_failed: 'Windows 未能启动游戏，请检查权限和路径。',
  firewall_requires_admin: '防火墙设置需要管理员权限，请使用窗口中的 PowerShell 命令。',
  check_apollo_install_and_permissions: '请确认已安装并初始化 Apollo，且当前用户可以写入配置目录。',
  doctor_unavailable: '体检暂不可用，请检查 Windows PowerShell。',
  display_restore_failed: '无法确认电脑单屏已恢复，请检查物理屏幕连接和管理员权限。',
  encoding_profile_failed: '无法写入编码预设，请检查 Apollo 配置目录和写入权限。',
  network_mode_failed: '无法写入网络设置，请检查 Apollo 配置目录和写入权限。',
  invalid_remote_config: '请检查远程连接设置，端口须为 1 至 65535 的整数。',
  invalid_remote_host: '请输入公网 IPv4 或有效的 DDNS 域名，例如 Tailscale DNS 名称。',
  remote_https_required: '远程地址必须使用 HTTPS。',
  invalid_update_feed_url: '更新源须为 HTTPS 地址，也可以留空。',
  invalid_update_config: '请检查更新说明和更新源的长度。',
  too_many_requests: '尝试次数过多，请稍后再试。',
}
export async function api<T>(path: string, method = 'GET', body?: unknown): Promise<T> {
  const response = await fetch('/api/v1' + path, {
    method, cache: 'no-store',
    ...(body === undefined ? {} : { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }),
  }).catch(() => { throw Error('无法连接本机 Companion 服务。') })
  if (response.status === 204) return undefined as T
  const data = await response.json()
  if (!response.ok) throw Error(errors[data.error] ?? '操作失败，请检查输入或服务状态（' + response.status + '）。')
  return data
}
api.probeP2pRelays = (relayPeers?: string[]) =>
  api<RelayProbe>('/network/p2p/probe', 'POST', { relayPeers })

export function syncApolloMessage(result: SyncApolloResponse): string {
  if (!result.changed) return '串流引擎已是最新配置，手机端可直接游玩。'
  return result.reloaded
    ? '已同步 ' + result.managed + ' 款游戏并自动重载引擎，手机端立即可玩！'
    : '已同步 ' + result.managed + ' 款游戏（引擎暂未在线重载，启动服务后自动生效）。'
}

export const timeText = (ms: number) => new Date(ms).toLocaleString('zh-CN', { hour12: false })
export const longshot = 'D:\\Games\\Longshot'
export const hasLongshot = (games: Game[]) => games.some(g =>
  g.sourcePath.toLowerCase() === (longshot + '\\Longshot.lnk').toLowerCase()
  || g.executable.toLowerCase() === (longshot + '\\LongshotLauncher.exe').toLowerCase())
export const secondsLeft = (end: number, now: number) => Math.min(120, Math.max(0, Math.ceil((end - now) / 1000)))
export const templateKey = (layout: Layout) => layout.updatedAt === 0 ? layout.layoutId : 'game:' + layout.gameId
