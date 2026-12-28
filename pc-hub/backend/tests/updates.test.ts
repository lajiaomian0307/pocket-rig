import { createHash } from 'node:crypto'
import { mkdirSync, symlinkSync, truncateSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { expect, it } from 'vitest'
import { base, fixture, pair, remoteAddress, temp } from './fixture.js'
import { DEFAULT_EXTERNAL_FEED_URL } from '../src/updates/index.js'

const manifestUrl = base + '/app/update/manifest'
const apkUrl = base + '/app/update/apk'
const configUrl = base + '/app/update/config'
const file = Buffer.from([0x50, 0x4b, 0x03, 0x04, 0, 255])
const sha256 = (bytes: Buffer) => createHash('sha256').update(bytes).digest('hex')
const hostedManifest = { apkFile: 'game.apk', versionCode: 58, versionName: '20.3.0', minSupportedCode: 57,
  releaseNotes: '支持远程连接', publishedAt: '2026-12-28T00:00:00.000Z' }
const writeJson = (path: string, contents: object) => writeFileSync(path, JSON.stringify(contents))

function hosted(dir: string) {
  const path = join(dir, 'updates')
  mkdirSync(path, { recursive: true })
  writeJson(join(path, 'manifest.json'), hostedManifest)
  writeFileSync(join(path, hostedManifest.apkFile), file)
  return path
}

function built(androidDir: string, variant: 'release' | 'debug') {
  const dir = join(androidDir, 'app/build/outputs/apk', variant)
  mkdirSync(dir, { recursive: true })
  writeFileSync(join(dir, `app-${variant}.apk`), file)
  return dir
}

it('requires binding for remote manifest/download and streams exact bytes and headers locally and remotely', async () => {
  const { app, cfg } = fixture({ androidDir: temp() })
  hosted(cfg.dataDir)
  for (const url of [manifestUrl, apkUrl])
    expect((await app.inject({ url, remoteAddress })).statusCode).toBe(401)
  const headers = await pair(app)
  for (const access of [{}, { remoteAddress, headers }]) {
    const manifest = await app.inject({ url: manifestUrl, ...access })
    expect(manifest.json()).toEqual({
      available: true, versionCode: 58, versionName: '20.3.0', minSupportedCode: 57, sha256: sha256(file),
      sizeBytes: file.length, releaseNotes: hostedManifest.releaseNotes, downloadPath: apkUrl,
      externalFeedUrl: DEFAULT_EXTERNAL_FEED_URL, publishedAt: hostedManifest.publishedAt, source: 'hosted',
    })
    const apk = await app.inject({ url: apkUrl, ...access })
    expect(apk.statusCode).toBe(200)
    expect(apk.headers).toMatchObject({
      'content-type': 'application/vnd.android.package-archive', 'content-length': String(file.length),
      'x-apk-sha256': sha256(file), 'cache-control': 'no-store',
    })
    expect(apk.rawPayload).toEqual(file)
  }
})

it('persists editable settings locally and validates HTTPS, with remote feed fallback', async () => {
  const androidDir = temp()
  const { app, cfg } = fixture({ androidDir })
  const headers = await pair(app)
  const updateFeedUrl = 'https://fallback.example.net/releases.json'
  await app.inject({ method: 'PUT', url: base + '/network/remote', payload: { updateFeedUrl } })
  expect((await app.inject(manifestUrl)).json().externalFeedUrl).toBe(updateFeedUrl)
  const payload = { releaseNotes: '修复闪退', externalFeedUrl: 'https://downloads.example.net/ota.json' }
  const request = { method: 'PUT' as const, url: configUrl, payload }
  expect((await app.inject({ ...request, headers, remoteAddress })).statusCode).toBe(403)
  expect((await app.inject({ ...request, payload: { ...payload, externalFeedUrl: 'http://example.net/ota.json' } })).json())
    .toEqual({ error: 'invalid_update_feed_url' })
  expect((await app.inject({ ...request, payload: { ...payload, releaseNotes: '1'.repeat(10001) } })).statusCode).toBe(400)
  expect((await app.inject(request)).json()).toMatchObject({ ...payload, available: false })
  const other = fixture({ cfg, androidDir }).app
  expect((await other.inject(manifestUrl)).json()).toMatchObject(payload)
  expect((await other.inject({ ...request, payload: { releaseNotes: '' } })).json()).toMatchObject({
    releaseNotes: '', externalFeedUrl: updateFeedUrl,
  })
  expect((await other.inject(apkUrl)).statusCode).toBe(404)
})

it('ships the official feed on clean installs and persists an explicit opt-out', async () => {
  const { app, cfg } = fixture({ androidDir: temp() })
  expect((await app.inject(manifestUrl)).json().externalFeedUrl).toBe(DEFAULT_EXTERNAL_FEED_URL)
  await app.inject({ method: 'PUT', url: base + '/network/remote', payload: { updateFeedUrl: 'https://fallback.example/manifest.json' } })
  const save = { method: 'PUT' as const, url: configUrl, payload: { releaseNotes: '', disableDefaultFeed: true } }
  expect((await app.inject(save)).json().externalFeedUrl).toBe('')
  const restarted = fixture({ cfg, androidDir: temp() }).app
  expect((await restarted.inject(manifestUrl)).json().externalFeedUrl).toBe('')
  await restarted.inject({ method: 'PUT', url: base + '/network/remote', payload: {} })
  expect((await restarted.inject(manifestUrl)).json().externalFeedUrl).toBe('')
  expect((await restarted.inject({ ...save, payload: { releaseNotes: '', disableDefaultFeed: false } })).json().externalFeedUrl)
    .toBe(DEFAULT_EXTERNAL_FEED_URL)
})

it('uses matching release output metadata first, then debug Gradle metadata, with hosted override', async () => {
  const androidDir = temp()
  const { app, cfg } = fixture({ androidDir })
  built(androidDir, 'debug')
  writeFileSync(join(androidDir, 'app/build.gradle'), 'android {\nversionCode = 57\nversionName "20.2.6"\n}')
  expect((await app.inject(manifestUrl)).json()).toMatchObject({ source: 'debug', versionCode: 57, versionName: '20.2.6' })
  const release = built(androidDir, 'release')
  writeJson(join(release, 'output-metadata.json'), { elements: [
    { outputFile: 'app-release-unsigned.apk', versionCode: 70, versionName: 'wrong' },
    { outputFile: 'app-release.apk', versionCode: 60, versionName: '21.0.0' },
  ] })
  expect((await app.inject(manifestUrl)).json()).toMatchObject({ source: 'release', versionCode: 60, versionName: '21.0.0' })
  hosted(cfg.dataDir)
  expect((await app.inject(manifestUrl)).json()).toMatchObject({ source: 'hosted', versionCode: 58, versionName: '20.3.0' })
})

it('refreshes cached digest and byte length when the APK is replaced, including a same-size update', async () => {
  const { app, cfg } = fixture({ androidDir: temp() })
  const dir = hosted(cfg.dataDir)
  await Promise.all([app.inject(manifestUrl), app.inject(apkUrl), app.inject(manifestUrl)]).then(results => {
    for (const result of results) expect(result.statusCode).toBe(200)
  })
  const apk = join(dir, hostedManifest.apkFile)
  for (const next of [Buffer.alloc(file.length, 0x41), Buffer.alloc(file.length + 5, 0x42)]) {
    writeFileSync(apk, next)
    const manifest = (await app.inject(manifestUrl)).json()
    const response = await app.inject(apkUrl)
    expect(manifest).toMatchObject({ sha256: sha256(next), sizeBytes: next.length })
    expect(response.headers['x-apk-sha256']).toBe(manifest.sha256)
    expect(response.rawPayload).toEqual(next)
  }
})

it('rejects unsafe filenames, missing files, invalid versions and APKs over 300 MiB', async () => {
  const { app, cfg } = fixture({ androidDir: temp() })
  const dir = hosted(cfg.dataDir)
  const path = join(dir, 'manifest.json')
  const sibling = temp()
  writeFileSync(join(sibling, 'outside.apk'), file)
  writeFileSync(join(dir, 'other.zip'), file)
  for (const apkFile of ['../outside.apk', '..\\outside.apk', join(sibling, 'outside.apk'), 'game.apk:stream',
    'other.zip', 'missing.apk', 'sub/game.apk']) {
    writeJson(path, { ...hostedManifest, apkFile })
    expect((await app.inject(manifestUrl)).json().available, apkFile).toBe(false)
    expect((await app.inject(apkUrl)).statusCode, apkFile).toBe(404)
  }
  writeJson(path, { ...hostedManifest, minSupportedCode: 59 })
  expect((await app.inject(manifestUrl)).json().available).toBe(false)
  writeJson(path, hostedManifest)
  truncateSync(join(dir, hostedManifest.apkFile), 300 * 1024 * 1024 + 1)
  expect((await app.inject(manifestUrl)).json().available).toBe(false)
  expect((await app.inject(apkUrl)).statusCode).toBe(404)
})

it('rejects junctions that redirect hosted or Android output directories outside their allowed roots', async () => {
  const androidDir = temp()
  const { app, cfg } = fixture({ androidDir })
  const outside = temp()
  const hostedOutside = hosted(outside)
  mkdirSync(join(androidDir, 'app/build/outputs/apk'), { recursive: true })
  const releaseOutside = built(outside, 'release')
  writeJson(join(releaseOutside, 'output-metadata.json'), { elements: [
    { outputFile: 'app-release.apk', versionCode: 58, versionName: '20.3.0' },
  ] })
  symlinkSync(releaseOutside, join(androidDir, 'app/build/outputs/apk/release'), 'junction')
  expect((await app.inject(manifestUrl)).json().available).toBe(false)
  expect((await app.inject(apkUrl)).statusCode).toBe(404)
  symlinkSync(hostedOutside, join(cfg.dataDir, 'updates'), 'junction')
  expect((await app.inject(manifestUrl)).json().available).toBe(false)
  expect((await app.inject(apkUrl)).statusCode).toBe(404)
})
