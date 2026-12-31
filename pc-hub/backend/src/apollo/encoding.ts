import { readFileSync } from 'node:fs'
import { join } from 'node:path'

export const encodingProfiles = ['ultra_low_latency', 'balanced_2k144', 'cinema_hq', 'wan_stable'] as const
export type EncodingProfile = typeof encodingProfiles[number]

function readSettings(dir: string) {
  const settings = new Map<string, string | null>()
  let config: string
  try { config = readFileSync(join(dir, 'sunshine.conf'), 'utf8') }
  catch { return settings }
  for (const [, name, value] of config.replace(/^\uFEFF/, '').matchAll(/^[ \t]*([\w-]+)[ \t]*=[ \t]*([^\s#]*)/gm)) {
    const key = name!.toLowerCase()
    settings.set(key, settings.has(key) ? null : value!)
  }
  return settings
}

export function readApolloNetworkMode(dir: string) {
  const settings = readSettings(dir)
  return { ipv6Enabled: settings.get('address_family') === 'both', upnpEnabled: settings.get('upnp') === 'enabled' }
}

export function readEncodingProfile(dir: string): EncodingProfile | null {
  const settings = readSettings(dir)
  if (settings.get('encoder') !== 'nvenc' || settings.get('hevc_mode') !== '3' ||
      settings.get('min_threads') !== '2') return null
  const preset = [settings.get('nvenc_preset'), settings.get('nvenc_twopass'), settings.get('nvenc_spatial_aq')].join(':')
  const vbv = settings.get('nvenc_vbv_increase')
  const refresh = settings.get('nvenc_intra_refresh')
  const fec = settings.get('fec_percentage')
  if (preset === '2:quarter_res:disabled' && fec === '30' && vbv === '0' && refresh === 'enabled') return 'wan_stable'
  // Legacy LAN profiles omitted these two keys. Duplicates are ambiguous (null), not missing.
  if (fec !== '20' || (vbv !== undefined && vbv !== '0') || (refresh !== undefined && refresh !== 'disabled')) return null
  if (preset === '1:disabled:disabled') return 'ultra_low_latency'
  if (preset === '2:quarter_res:disabled') return 'balanced_2k144'
  if (preset === '4:quarter_res:enabled') return 'cinema_hq'
  return null
}
