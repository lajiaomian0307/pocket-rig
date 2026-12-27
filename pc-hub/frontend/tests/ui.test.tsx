import { expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { About, Diagnostics } from '../src/Diagnostics'
import { ControllerPreview } from '../src/Layouts'
import { hasLongshot, longshot, secondsLeft, syncApolloMessage, templateKey, type Game, type Hub, type Layout, type Page } from '../src/api'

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
