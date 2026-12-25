import { expect, it } from 'vitest'
import { allowedExternal, allowedPage } from '../src/policy'

it('restricts external navigation to the canonical Apollo download page', () => {
  expect(allowedExternal('https://github.com/ClassicOldSong/Apollo/releases/latest')).toBe(true)
  for (const url of ['https://github.com.evil.example/ClassicOldSong/Apollo/releases/latest',
    'https://github.com/ClassicOldSong/Apollo/../other','file:///C:/Windows','javascript:alert(1)',
    'https://github.com/ClassicOldSong/Apollo/releases/latest?redirect=bad', 23, null]) {
    expect(allowedExternal(url)).toBe(false)
  }
})

it('restricts bridge callers to the managed loopback renderer and hash routes', () => {
  const origin = 'http://127.0.0.1:19527'
  expect(allowedPage(origin + '/#pair', origin)).toBe(true)
  for (const page of [origin + '/api/v1/health', 'http://localhost:19527/', 'http://127.0.0.1:19526/',
    'https://github.com/', 'file:///', 'http://x@127.0.0.1:19527/', 'about:blank']) {
    expect(allowedPage(page, origin)).toBe(false)
  }
})
