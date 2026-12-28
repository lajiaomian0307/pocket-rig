import type { Config } from '../config/index.js'
import { sanitizeApolloStateDevices } from '../apollo/isolation.js'
import { ajv, ApiError, powershell, schema } from '../core.js'

const validReport = ajv.compile(schema('doctor-report'))

export class Doctor {
  private cached?: { time: number; report: unknown }
  private pending?: Promise<unknown>
  private fixing = false
  private readonly controller = new AbortController()

  stop() { this.controller.abort() }

  invalidate() { delete this.cached }

  constructor(private cfg: Config, private run = powershell) {}

  async report(refresh = false): Promise<unknown> {
    if (!refresh && this.cached && Date.now() - this.cached.time < 30_000) return this.cached.report
    if (!this.pending) {
      this.pending = this.run('doctor-windows.ps1', { GC_APOLLO_CONFIG_DIR: this.cfg.apolloDir },
        ['-Json', '-Port', String(this.cfg.port)], undefined, this.controller.signal).then(raw => {
        const report: unknown = JSON.parse(raw)
        if (!validReport(report)) throw new Error('Invalid diagnostic report')
        if (!this.fixing) this.cached = { time: Date.now(), report }
        return report
      }).catch(() => { throw new ApiError(503, 'doctor_unavailable') })
        .finally(() => { delete this.pending })
    }
    return this.pending
  }

  async fix(action: string) {
    if (action === 'install_apollo') {
      return { action, applied: false, url: 'https://github.com/ClassicOldSong/Apollo/releases/latest',
        instruction: '请从官方发布页安装 Apollo 和 SudoVDA，再初始化管理员账号。' }
    }
    if (action === 'sanitize_apollo_devices') {
      const res = sanitizeApolloStateDevices(this.cfg.apolloDir)
      delete this.cached
      return { action, applied: res.changed, migrated: res.migrated, backup: res.backup }
    }
    if (action !== 'pin_nvidia_apollo' && action !== 'allow_firewall') throw new ApiError(404, 'unknown_action')
    if (this.fixing) throw new ApiError(409, 'fix_in_progress')
    this.fixing = true
    try {
      const args = action === 'allow_firewall' ? ['-AllowFirewall', '-Port', String(this.cfg.port)] : ['-ApplyConfig']
      await this.run('setup-apollo.ps1', { GC_APOLLO_CONFIG_DIR: this.cfg.apolloDir }, args)
      return { action, applied: true }
    } catch {
      throw new ApiError(409, action === 'allow_firewall' ? 'firewall_requires_admin' : 'check_apollo_install_and_permissions')
    } finally {
      delete this.cached
      this.fixing = false
    }
  }
}
