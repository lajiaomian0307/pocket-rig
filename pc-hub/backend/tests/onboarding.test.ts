import { readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { expect, it, vi } from 'vitest'
import { base, fixture, pair, remoteAddress } from './fixture.js'

const installUrl = base + '/apollo/install'
const updateUrl = base + '/desktop/update-check'
const releases = 'https://github.com/lajiaomian0307/pocket-rig/releases'

it('locks Apollo installation until the runner settles and refuses to touch an installation', async () => {
  let started!: () => void
  let finish!: () => void
  const start = new Promise<void>(resolve => { started = resolve })
  const ready = new Promise<void>(resolve => { finish = resolve })
  const installApollo = vi.fn(async () => { started(); await ready })
  const { app, cfg } = fixture({ installApollo })
  const headers = await pair(app)
  const devicesPath = join(cfg.dataDir, 'devices.json')
  const devicesBefore = readFileSync(devicesPath)
  const launch = { method: 'POST' as const, url: installUrl }
  expect((await app.inject({ ...launch, headers, remoteAddress })).statusCode).toBe(403)
  expect((await app.inject({ ...launch, headers: { 'x-forwarded-for': remoteAddress } })).statusCode).toBe(403)
  expect((await app.inject({ ...launch, payload: { args: ['-ApplyConfig'] } })).statusCode).toBe(400)
  expect(installApollo).not.toHaveBeenCalled()

  const pending = app.inject(launch).then(response => response)
  try {
    await start
    const duplicate = await app.inject(launch)
    expect(duplicate.statusCode).toBe(409)
    expect(duplicate.json()).toEqual({ error: 'apollo_install_in_progress' })
    writeFileSync(join(cfg.apolloDir, 'sunshine.exe'), '')
  } finally { finish() }
  expect((await pending).json()).toEqual({ installed: true })
  const existing = await app.inject(launch)
  expect(existing.statusCode).toBe(409)
  expect(existing.json()).toEqual({ error: 'apollo_already_installed' })
  expect(installApollo).toHaveBeenCalledTimes(1)
  expect(readFileSync(devicesPath)).toEqual(devicesBefore)
})

it('releases the installation lock on failure, hides runner errors and protects existing Apollo state', async () => {
  const installApollo = vi.fn().mockRejectedValueOnce(Error('private path')).mockResolvedValue(undefined)
  const { app, cfg } = fixture({ installApollo })
  const launch = { method: 'POST' as const, url: installUrl }
  const failure = await app.inject(launch)
  expect(failure.statusCode).toBe(502)
  expect(failure.json()).toEqual({ error: 'apollo_install_failed' })
  expect((await app.inject(launch)).json()).toEqual({ installed: false })
  const state = join(cfg.apolloDir, 'sunshine_state.json')
  const contents = '{"username":"existing"}'
  writeFileSync(state, contents)
  expect((await app.inject(launch)).statusCode).toBe(409)
  expect(readFileSync(state, 'utf8')).toBe(contents)
  expect(installApollo).toHaveBeenCalledTimes(2)
})

it('checks updates from loopback only, compares numeric versions and shares a ten-minute cache', async () => {
  let now = 1000
  let tag = 'v20.10.0'
  const desktopUpdateFetcher = vi.fn<typeof fetch>(async () => Response.json({ tag_name: tag, html_url: 'https://untrusted.example/' }))
  const { app } = fixture({ now: () => now, desktopUpdateFetcher })
  expect((await app.inject({ url: updateUrl, remoteAddress })).statusCode).toBe(403)
  expect((await app.inject({ url: updateUrl, headers: { forwarded: 'for=8.8.8.8' } })).statusCode).toBe(403)
  expect(desktopUpdateFetcher).not.toHaveBeenCalled()
  const responses = await Promise.all([app.inject(updateUrl), app.inject(updateUrl)])
  for (const response of responses) expect(response.json()).toEqual({
    currentVersion: '20.6.0', latestVersion: '20.10.0', hasUpdate: true, releaseUrl: releases + '/tag/v20.10.0',
  })
  expect(desktopUpdateFetcher).toHaveBeenCalledTimes(1)
  expect(desktopUpdateFetcher).toHaveBeenCalledWith('https://api.github.com/repos/lajiaomian0307/pocket-rig/releases/latest',
    expect.objectContaining({ signal: expect.any(AbortSignal), redirect: 'error' }))
  now += 599_999
  tag = '20.6.0'
  expect((await app.inject(updateUrl)).json().hasUpdate).toBe(true)
  now++
  expect((await app.inject(updateUrl)).json()).toMatchObject({ latestVersion: '20.6.0', hasUpdate: false })
  now += 600_000
  tag = 'v20.2.99'
  expect((await app.inject(updateUrl)).json()).toMatchObject({ latestVersion: '20.2.99', hasUpdate: false })
  expect(desktopUpdateFetcher).toHaveBeenCalledTimes(3)
  expect((await app.inject(base + '/health')).json().version).toBe('20.6.0')
})

it('falls back safely for invalid release tags, bad responses and offline errors', async () => {
  for (const fetcher of [async () => Response.json({ tag_name: 'v20.03.2' }),
    async () => Response.json({ tag_name: 'v20.3.2-rc.1' }), async () => new Response('rate limited', { status: 429 }),
    async () => new Response('not JSON'), async () => { throw Error('offline') }]) {
    const desktopUpdateFetcher = vi.fn(fetcher)
    const { app } = fixture({ desktopUpdateFetcher })
    for (let i = 0; i < 2; i++) expect((await app.inject(updateUrl)).json()).toEqual({
      currentVersion: '20.6.0', latestVersion: null, hasUpdate: false, releaseUrl: releases + '/latest',
    })
    expect(desktopUpdateFetcher).toHaveBeenCalledTimes(1)
  }
})

it('aborts the release fetch after four seconds and returns the offline fallback', async () => {
  const desktopUpdateFetcher: typeof fetch = (_url, options) => new Promise((_resolve, reject) => {
    options!.signal!.addEventListener('abort', () => reject(options!.signal!.reason), { once: true })
  })
  const { app } = fixture({ desktopUpdateFetcher })
  const start = performance.now()
  expect((await app.inject(updateUrl)).json()).toMatchObject({ latestVersion: null, hasUpdate: false })
  expect(performance.now() - start).toBeGreaterThanOrEqual(3900)
}, 8000)
