import { useState } from 'react'
import { Check, Download, ExternalLink, QrCode, ScanLine, Sparkles, X } from 'lucide-react'
import { api, type Apollo, type BootstrapResponse, type Run } from './api'

const apolloReleases = 'https://github.com/ClassicOldSong/Apollo/releases/latest'
const steps = ['安装 Apollo + SudoVDA', '初始化串流引擎', '扫描游戏并配对']

export function Onboarding({ apollo, busy, run, reload, dismiss, scanGames }: {
  apollo: Apollo; busy: boolean; run: Run; reload: () => Promise<void>; dismiss: () => void; scanGames: () => void
}) {
  const [installationConfirmed, confirmInstallation] = useState(false)
  const [initialized, setInitialized] = useState(false)
  const [needsCredentials, setNeedsCredentials] = useState(false)
  const installed = Boolean(apollo.binaryPath || apollo.hasExistingState || installationConfirmed)
  const current = apollo.managedReady || initialized ? 2 : installed ? 1 : 0
  return <section className="panel onboarding" aria-labelledby="onboarding-title">
    <div className="onboarding-header">
      <h2 id="onboarding-title"><Sparkles className="accent"/>PocketRig 快速上手向导</h2>
      <button className="icon" aria-label="关闭向导" onClick={dismiss}><X/></button>
    </div>
    <ol className="onboarding-steps">
      {steps.map((label, index) => <li key={label} aria-current={index === current ? 'step' : undefined}>
        <span aria-hidden="true">{index < current ? <Check/> : index + 1}</span>{label}
      </li>)}
    </ol>
    {current === 0 && <>
      <p>从 Apollo 官方发布页下载并校验安装包。请在安装程序中勾选 SudoVDA 虚拟显示驱动，然后返回这里。</p>
      <div className="flex flex-wrap gap-2">
        <button className="primary" disabled={busy} onClick={() => void run(async () => {
          const result = await api<{ installed: boolean }>('/apollo/install', 'POST')
          confirmInstallation(result.installed)
          await reload()
          return result.installed ? 'Apollo 已安装。' : '未检测到 Apollo，请确认安装是否完成。'
        })}><Download/>下载、校验并打开安装程序</button>
        <a className="button" href={apolloReleases} target="_blank" rel="noopener noreferrer" onClick={event => {
          if (window.gameConnector) {
            event.preventDefault()
            void run(() => window.gameConnector!.openExternal(apolloReleases))
          }
        }}><ExternalLink/>Apollo 官方发布页</a>
        <button disabled={busy} onClick={() => void run(reload)}>刷新安装状态</button>
      </div>
    </>}
    {current === 1 && <>
      <p>初始化本机串流凭据并启动引擎。已有 Apollo 凭据可在环境体检中绑定。</p>
      <div className="flex flex-wrap gap-2">
        <button className="primary" disabled={busy} onClick={() => void run(async () => {
          const result = await api<BootstrapResponse>('/core/bootstrap', 'POST')
          setInitialized(result.ready)
          setNeedsCredentials(result.mode === 'external_auth_needed')
          await reload()
          return result.ready ? '串流引擎已就绪。' : result.mode === 'external_auth_needed' ?
            '检测到已有 Apollo 凭据，请绑定现有账号。' : '引擎暂未就绪，请在环境体检中查看状态。'
        })}><Sparkles/>一键初始化串流引擎</button>
        {needsCredentials && <a className="button" href="#doctor">前往环境体检绑定凭据</a>}
      </div>
    </>}
    {current === 2 && <>
      <p>扫描并导入本机游戏，然后用 PocketRig 扫描二维码连接这台电脑。</p>
      <div className="flex flex-wrap gap-2">
        <button className="primary" disabled={busy} onClick={scanGames}><ScanLine/>扫描本机游戏</button>
        <a className="button" href="#pair" onClick={dismiss}><QrCode/>打开手机配对二维码</a>
      </div>
    </>}
  </section>
}
