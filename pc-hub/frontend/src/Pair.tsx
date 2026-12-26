import { useState, useEffect } from 'react'
import { RefreshCw, Smartphone, Unlink2, Check, QrCode, Copy } from 'lucide-react'
import { api, secondsLeft, timeText, type Device, type Page, type Session } from './api'
import { Heading, Modal } from './ui'

export function Pair({ hub, reload, busy, run }: Page) {
  const [current, setCurrent] = useState<{ image: string; uri: string; end: number; ips: string[] }>()
  const [tick, setTick] = useState(Date.now)
  const [generation, refresh] = useState(0)
  const [copied, setCopied] = useState(false)
  const [remove, setRemove] = useState<Device>()
  const [error, setError] = useState(false)
  useEffect(() => {
    let active = true
    setCurrent(undefined); setError(false); setCopied(false)
    void Promise.all([api<Session>('/pair/session', 'POST'), import('qrcode')]).then(async ([{ qr, uri }, { default: QRCode }]) => {
      const image = await QRCode.toDataURL(uri, { width: 800, margin: 3, errorCorrectionLevel: 'L' })
      if (active) { setTick(Date.now()); setCurrent({ image, uri, end: qr.expiresAt, ips: qr.ips }) }
    }).catch(() => { if (active) setError(true) })
    const timer = setInterval(() => setTick(Date.now()), 300)
    return () => { active = false; clearInterval(timer) }
  }, [generation])
  const remaining = current ? secondsLeft(current.end, tick) : 0
  const paired = current && hub.devices.some(d => d.pairedAt >= current.end - 120000)
  const copyUri = async () => {
    if (!current) return
    try { await navigator.clipboard.writeText(current.uri); setCopied(true); setTimeout(() => setCopied(false), 2000) } catch { /* clipboard optional */ }
  }
  return <>
    <Heading title="手机配对"/>
    <div className="split">
      <section className="panel pair">
        <h2><QrCode/>扫码连接本机</h2>
        <p>手机和电脑需接入同一可信局域网。</p>
        <div className="qr">
          {paired ? <span className="ok"><Check/> 配对成功</span> : error ? '生成失败' : !current ? '正在生成…' :
            !remaining ? '二维码已过期' : <img alt="本机一次性配对二维码" src={current.image}/>}
        </div>
        {current && !paired && !!remaining && <div className="countdown">剩余 <b>{remaining}</b> 秒</div>}
        {current && !current.ips.length && <p className="warn">未检测到局域网地址，联网后请刷新。</p>}
        <div className="flex flex-wrap justify-center gap-2">
          <button disabled={!current && !error} onClick={() => refresh(n => n + 1)}><RefreshCw/>刷新二维码</button>
          {current && !paired && !!remaining && <button onClick={() => void copyUri()}><Copy/>{copied ? '已复制链接' : '复制配对链接'}</button>}
        </div>
      </section>
      <section className="panel presets">
        <h2>真我 GT8 Pro 专属推荐档位</h2>
        {hub.presets.map(p => <div key={p.id} className={'preset ' + (p.recommended ? 'preferred' : '')}>
          <div className="flex justify-between items-center gap-2"><h3>{p.name}</h3>{p.recommended && <span className="badge ok">推荐</span>}</div>
          <strong>{p.width}×{p.height} <span>@ {p.fps}Hz</span></strong>
          <p>{p.codec} {p.bitDepth}-bit {p.hdr && 'HDR'} · {p.bitrateMbps} Mbps</p>
        </div>)}
      </section>
    </div>
    <section className="panel mt-5">
      <h2>已配对设备 · {hub.devices.length}</h2>
      {!hub.devices.length && <p className="mt-3">暂无已配对设备</p>}
      {hub.devices.map(d => <div key={d.deviceId} className="row">
        <Smartphone/><div className="flex-1"><h3>{d.deviceName}</h3><p>{d.model} · {timeText(d.pairedAt)}</p></div>
        <button className="danger" onClick={() => setRemove(d)}><Unlink2/>吊销权限</button></div>)}
    </section>
    {remove && <Modal title="吊销设备权限" close={() => setRemove(undefined)}>
      <p>「{remove.deviceName}」将立即失去 Companion 访问权限，重新扫码后才能连接。</p>
      <button disabled={busy} className="danger" onClick={() => run(async () => {
        await api('/devices/' + encodeURIComponent(remove.deviceId), 'DELETE')
        setRemove(undefined); refresh(n => n + 1); await reload(); return '已吊销设备权限。'
      })}>确认吊销</button>
    </Modal>}
  </>
}
