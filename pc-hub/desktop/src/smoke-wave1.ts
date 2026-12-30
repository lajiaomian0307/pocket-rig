// Serialized into the renderer only during desktop smoke. Every Wave 1 operation
// exercised here has a fixture response, including the mutating endpoints.
export async function smokeWave1() {
  const fetchLocal = window.fetch
  const calls: string[] = []
  const fixturePath = 'C:\\Fixture\\Sample.exe'
  const candidate = {
    source: 'steam', name: 'Sample Adventure', path: fixturePath, executable: fixturePath,
    workingDir: 'C:\\Fixture', alreadyImported: false,
  }
  const game = {
    id: 'sample', name: candidate.name, sourcePath: fixturePath, executable: fixturePath, args: '',
    workingDir: candidate.workingDir, iconUrl: null, apolloManaged: true, useVirtualDisplay: true,
    defaultLayoutId: 'preset_action_standard', launchMode: 'detached', lastPlayedAt: 12345, playCount: 2,
  }
  let imported = false
  let apolloInstalled = false
  let apolloInitialized = false
  const networkName = 'pr-' + 'a'.repeat(24)
  const pool = ['tcp://relay.example:90', 'wss://relay.example:443/et']
  let relayPeers = [...pool]
  let pairSessions = 0
  window.fetch = async (input, init) => {
    const url = String(input)
    let body: unknown
    switch (url) {
      case '/api/v1/pair/session':
        pairSessions++
        body = { qr: { expiresAt: Date.now() + 120000, ips: [], p2p: { networkName } },
          uri: 'gc://pair?d=' + 'a'.repeat(2400) + pairSessions }
        break
      case '/api/v1/network/p2p':
        // Reproduce the first status arriving after a matching, dense QR is already visible.
        await waitFor(() => Boolean(document.querySelector('.qr img')), 'initial QR missing')
        if (init?.method === 'PUT') {
          relayPeers = JSON.parse(String(init.body)).relayPeers
          calls.push('save:' + relayPeers.join(','))
        }
        body = { enabled: true, binaryAvailable: true, running: true, networkName,
          relayConnected: false, peerCount: 0, relayPeers, connectedRelayCount: 0, totalRelayCount: 2,
          ipv6Available: true, p2pLink: null, proxyTunDetected: true, proxyTunAdapter: 'ChatGPTSplit',
          relays: relayPeers.map(url => ({ url, protocol: url.split(':')[0], connected: false, latencyMs: null })) }
        break
      case '/api/v1/network/p2p/probe':
        calls.push('probe:' + init?.method + ':' + JSON.parse(String(init?.body)).relayPeers.join(','))
        body = { recommendedPeers: [...pool].reverse(), results: [
          { url: pool[1], protocol: 'wss', reachable: true, proxied: false, latencyMs: 38.9 },
          { url: pool[0], protocol: 'tcp', reachable: true, proxied: true, latencyMs: 0 },
        ] }
        break
      case '/api/v1/host/telemetry':
        body = { gpu: { name: 'RTX Fixture', utilPercent: 40, tempC: 50, vramUsedMb: 512, vramTotalMb: 6144 },
          display: { topology: 'extended', virtualDisplayWidth: 2560, virtualDisplayHeight: 1440, virtualDisplayHz: 144 } }
        break
      case '/api/v1/display/restore':
        calls.push('restore:' + init?.method)
        body = { ok: true, topology: 'single_physical' }
        break
      case '/api/v1/games/discover':
        body = [candidate]
        break
      case '/api/v1/games/import-batch': {
        const payload = JSON.parse(String(init?.body))
        calls.push('batch:' + init?.method + ':' + payload.paths.join(',') + ':' + String(payload.syncApollo))
        imported = true
        body = { imported: [game], failures: [], sync: { changed: false, managed: 1, reloaded: false } }
        break
      }
      case '/api/v1/games':
        body = imported ? [game] : []
        break
      case '/api/v1/desktop/autostart':
        body = { installed: false }
        break
      case '/api/v1/apollo/display-mode':
        body = { mode: 'keep_physical', watchdogActive: true, autoReclaimedAt: Date.now() }
        break
      case '/api/v1/desktop/update-check':
        body = { currentVersion: '20.8.0', latestVersion: '20.8.1', hasUpdate: true,
          releaseUrl: 'https://github.com/lajiaomian0307/pocket-rig/releases/tag/v20.8.1' }
        break
      case '/api/v1/apollo/status':
        body = { binaryPath: apolloInstalled ? 'C:\\Fixture\\Apollo\\sunshine.exe' : null,
          managedReady: apolloInitialized, credentialsConfigured: apolloInitialized, configDir: 'C:\\Fixture\\Apollo\\config' }
        break
      case '/api/v1/apollo/install':
        calls.push('install:' + init?.method)
        apolloInstalled = true
        body = { installed: true }
        break
      case '/api/v1/core/bootstrap':
        calls.push('bootstrap:' + init?.method)
        apolloInitialized = true
        body = { ready: true, initialized: true, mode: 'managed' }
        break
      case '/api/v1/apollo/encoding-profile':
        if (init?.method === 'POST') {
          const { profile } = JSON.parse(String(init.body))
          calls.push('profile:' + profile)
          body = { profile, changed: true, reloaded: true }
        } else body = { profile: 'ultra_low_latency' }
        break
      default: return fetchLocal(input, init)
    }
    return new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } })
  }
  async function waitFor(check: () => boolean, error: string) {
    for (let attempt = 0; attempt < 100; attempt++) {
      if (check()) return
      await new Promise(resolve => setTimeout(resolve, 50))
    }
    throw Error(error)
  }
  const button = (label: string) => Array.from(document.querySelectorAll('button'))
    .find(element => element.textContent?.includes(label))
  try {
    await waitFor(() => document.body.textContent?.includes('RTX Fixture') === true, 'GPU telemetry not rendered')
    button('恢复单屏')?.click()
    await waitFor(() => calls.includes('restore:POST') && document.querySelector('.telemetry-display .badge')?.textContent === '单屏',
      'restore action not confirmed')
    window.location.hash = 'doctor'
    await waitFor(() => Boolean(button('打开快速上手向导') && button('下载、校验并打开安装程序')), 'first-run wizard not visible')
    document.querySelector<HTMLButtonElement>('.onboarding [aria-label="关闭向导"]')?.click()
    await waitFor(() => !document.querySelector('.onboarding'), 'wizard did not dismiss')
    button('打开快速上手向导')?.click()
    await waitFor(() => Boolean(button('下载、校验并打开安装程序')), 'wizard did not reopen')
    button('下载、校验并打开安装程序')?.click()
    await waitFor(() => calls.includes('install:POST') && Boolean(button('一键初始化串流引擎')), 'mock install did not advance wizard')
    button('一键初始化串流引擎')?.click()
    await waitFor(() => calls.includes('bootstrap:POST') && Boolean(document.querySelector('.onboarding a[href="#pair"]')),
      'mock bootstrap did not advance wizard')
    document.querySelector<HTMLButtonElement>('.onboarding button.primary')?.click()
    await waitFor(() => Boolean(document.querySelector('dialog[open]')), 'wizard scan did not open discovery dialog')
    const sync = Array.from(document.querySelectorAll<HTMLLabelElement>('dialog label'))
      .find(label => label.textContent?.includes('同时同步'))?.querySelector('input')
    sync?.click()
    button('导入所选 (1)')?.click()
    await waitFor(() => calls.includes('batch:POST:' + fixturePath + ':true') &&
      document.querySelector('dialog')?.textContent?.includes('已导入') === true &&
      document.querySelector('.game')?.textContent?.includes('最近游玩') === true, 'batch import result not rendered')
    document.querySelector<HTMLButtonElement>('dialog [aria-label="关闭"]')?.click()
    const search = document.querySelector<HTMLInputElement>('input[type=search]')!
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(search, 'no match')
    search.dispatchEvent(new Event('input', { bubbles: true }))
    await waitFor(() => !document.querySelector('.game'), 'library search did not filter')
    window.location.hash = 'doctor'
    const profile = () => document.querySelector<HTMLInputElement>('input[value="cinema_hq"]')
    await waitFor(() => document.body.textContent?.includes('已开启虚拟屏自动回收') === true &&
      document.body.textContent?.includes('上次自动回收于') === true, 'display watchdog status not rendered')
    await waitFor(() => Boolean(profile() && !profile()!.closest('fieldset')?.disabled), 'NVENC controls not ready')
    profile()?.click()
    await waitFor(() => calls.includes('profile:cinema_hq') && profile()?.checked === true &&
      document.querySelector('.autostart-card')?.textContent?.includes('未注册') === true,
      'NVENC preset result or task status not rendered')
    document.querySelector<HTMLAnchorElement>('.onboarding a[href="#pair"]')?.click()
    await waitFor(() => window.location.hash === '#pair' && Boolean(document.querySelector('.qr img')) &&
      document.querySelector('.p2p-settings')?.textContent?.includes('检测到 TUN 代理（ChatGPTSplit）') === true &&
      document.querySelector('.p2p-settings')?.textContent?.includes('当前信令中继未连通') === true,
      'wizard pairing link did not show the QR and relay guidance')
    const qr = document.querySelector<HTMLImageElement>('.qr img')!
    button('放大二维码')?.click()
    await waitFor(() => {
      const large = document.querySelector<HTMLImageElement>('dialog[open] .qr img')
      return !!large?.naturalWidth && large.src === qr.src && large.width > qr.width
    }, 'QR zoom did not enlarge the original image')
    document.querySelector<HTMLButtonElement>('dialog [aria-label="关闭"]')?.click()
    await waitFor(() => !document.querySelector('dialog[open]'), 'QR zoom did not close')
    if (pairSessions !== 1) throw Error('Matching P2P status or zoom regenerated the QR')
    document.querySelector<HTMLElement>('.p2p-settings summary')?.click()
    const draft = () => document.querySelector<HTMLTextAreaElement>('textarea[name=relayPeers]')?.value
    const sorted = [...pool].reverse()
    button('测速排序节点')?.click()
    await waitFor(() => calls.includes('probe:POST:' + pool.join(',')) && draft() === sorted.join('\n') &&
      document.querySelector('.relay-chips')?.textContent?.includes('可达 · 38.9 ms') === true &&
      document.querySelector('.relay-chips')?.textContent?.includes('可达 · 0 ms（经代理，延迟仅供参考）') === true,
      'relay probe did not sort the draft or show RTT')
    if (calls.some(call => call.startsWith('save:')) || pairSessions !== 1) throw Error('Probe persisted the draft')
    button('恢复已保存顺序')?.click()
    await waitFor(() => draft() === pool.join('\n'), 'saved relay order not restored')
    button('测速排序节点')?.click()
    await waitFor(() => draft() === sorted.join('\n'), 'relay probe retry failed')
    button('保存并刷新二维码')?.click()
    await waitFor(() => calls.includes('save:' + sorted.join(',')) && pairSessions > 1 &&
      Boolean(document.querySelector('.qr img')), 'relay order not saved or QR not refreshed')
    window.location.hash = 'settings'
    await waitFor(() => Boolean(button('检查桌面端更新')), 'desktop update check action missing')
    button('检查桌面端更新')?.click()
    await waitFor(() => Boolean(document.querySelector('a[href="https://github.com/lajiaomian0307/pocket-rig/releases/tag/v20.8.1"]')) &&
      document.body.textContent?.includes('发现桌面端新版本 v20.8.1（当前 v20.8.0）') === true, 'desktop update result not rendered')
  } finally { window.fetch = fetchLocal }
}
