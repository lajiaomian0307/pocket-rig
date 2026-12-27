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
  window.fetch = async (input, init) => {
    const url = String(input)
    let body: unknown
    switch (url) {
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
    button('扫描本机游戏')?.click()
    await waitFor(() => Boolean(document.querySelector('dialog[open]')), 'discovery dialog not opened')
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
    await waitFor(() => Boolean(profile() && !profile()!.closest('fieldset')?.disabled), 'NVENC controls not ready')
    profile()?.click()
    await waitFor(() => calls.includes('profile:cinema_hq') && profile()?.checked === true &&
      document.querySelector('.autostart-card')?.textContent?.includes('未注册') === true,
      'NVENC preset result or task status not rendered')
  } finally { window.fetch = fetchLocal }
}
