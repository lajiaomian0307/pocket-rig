import { expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { About, Diagnostics } from '../src/Diagnostics'
import { ControllerPreview } from '../src/Layouts'
import { Library } from '../src/Library'
import { TelemetryStrip } from '../src/ui'
import { hasLongshot, longshot, secondsLeft, syncApolloMessage, templateKey, type Game, type HostTelemetry, type Hub, type Layout, type Page } from '../src/api'

it('shows current GPU load, temperature, VRAM, isolated display mode and the emergency action', () => {
  const telemetry: HostTelemetry = {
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
  const baseHub: Hub = { games: [], devices: [], layouts: [], presets: [], health: { version: '0.1.0', hostName: 'PC' } }
  const makePage = (apollo: Hub['apollo']): Page => ({
    hub: { ...baseHub, apollo },
    reload: async () => {},
    run: async () => {},
    busy: false,
    scan: async () => {},
    scanning: false,
  })

  const unmanagedHtml = renderToStaticMarkup(<Diagnostics {...makePage({ credentialsConfigured: false, configDir: 'E:\\Apollo\\config' })}/>)
  expect(unmanagedHtml).toContain('内置串流引擎状态')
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

  expect(syncApolloMessage({ changed: true, managed: 1, reloaded: true })).toContain('自动重载引擎，手机端立即可玩')
  expect(syncApolloMessage({ changed: false, managed: 1, reloaded: false })).toContain('已是最新配置')
})
