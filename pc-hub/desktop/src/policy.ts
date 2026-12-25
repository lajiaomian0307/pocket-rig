export function allowedExternal(input: unknown): input is string {
  return input === 'https://github.com/ClassicOldSong/Apollo/releases/latest'
}

export function allowedPage(input: string, origin: string) {
  try {
    const url = new URL(input)
    return url.origin === origin && !url.username && !url.password && url.pathname === '/' && !url.search
  } catch { return false }
}
