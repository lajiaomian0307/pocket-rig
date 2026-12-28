export function allowedExternal(input: unknown): input is string {
  return input === 'https://github.com/ClassicOldSong/Apollo/releases/latest' ||
    (typeof input === 'string' && /^https:\/\/github\.com\/lajiaomian0307\/pocket-rig\/releases\/(?:latest|tag\/v?\d+\.\d+\.\d+)$/.test(input))
}

export function allowedPage(input: string, origin: string) {
  try {
    const url = new URL(input)
    return url.origin === origin && !url.username && !url.password && url.pathname === '/' && !url.search
  } catch { return false }
}
