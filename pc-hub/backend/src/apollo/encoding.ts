import { readFileSync } from 'node:fs'
import { join } from 'node:path'

export const encodingProfiles = ['ultra_low_latency', 'balanced_2k144', 'cinema_hq'] as const
export type EncodingProfile = typeof encodingProfiles[number]

export function readEncodingProfile(dir: string): EncodingProfile | null {
  let config: string
  try { config = readFileSync(join(dir, 'sunshine.conf'), 'utf8') }
  catch { return null }
  const settings = new Map<string, string | null>()
  for (const [, name, value] of config.replace(/^\uFEFF/, '').matchAll(/^[ \t]*([\w-]+)[ \t]*=[ \t]*([^\s#]*)/gm)) {
    const key = name!.toLowerCase()
    settings.set(key, settings.has(key) ? null : value!)
  }
  if (settings.get('encoder') !== 'nvenc' || settings.get('hevc_mode') !== '3' ||
      settings.get('fec_percentage') !== '20' || settings.get('min_threads') !== '2') return null
  const preset = [settings.get('nvenc_preset'), settings.get('nvenc_twopass'), settings.get('nvenc_spatial_aq')].join(':')
  if (preset === '1:disabled:disabled') return 'ultra_low_latency'
  if (preset === '2:quarter_res:disabled') return 'balanced_2k144'
  if (preset === '4:quarter_res:enabled') return 'cinema_hq'
  return null
}
