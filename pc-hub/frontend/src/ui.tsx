import { useEffect, useRef, type ReactNode } from 'react'
import { Cpu, Monitor, RotateCcw, X } from 'lucide-react'
import type { HostTelemetry } from './api'

export function Heading({ title, count, children }: { title: string; count?: string; children?: ReactNode }) {
  return <div className="heading">
    <div className="heading-title"><h1>{title}</h1>{count && <span className="muted">{count}</span>}</div>
    {children && <div className="toolbar">{children}</div>}
  </div>
}

const topologyLabels = {
  single_physical: '单屏', extended: '独立扩展屏', cloned: '镜像显示', virtual_only: '仅虚拟屏', unknown: '拓扑未知',
}

export function TelemetryStrip({ telemetry, detectedGpu, busy, restore }: {
  telemetry?: HostTelemetry; detectedGpu?: string; busy: boolean; restore: () => void
}) {
  const display = telemetry?.display
  const gpu = telemetry?.gpu
  const gpuName = gpu?.name.replace(/^NVIDIA (GeForce )?/i, '').replace(/ Laptop GPU$/i, '') ?? detectedGpu
  const dimensions = display?.virtualDisplayWidth && display.virtualDisplayHeight && display.virtualDisplayHz
    ? display.virtualDisplayWidth + '×' + display.virtualDisplayHeight + '@' + display.virtualDisplayHz + 'Hz' : null
  return <div className="telemetry-strip" role="group" aria-label="实时主机状态">
    <div className="telemetry-metric"><Cpu/>
      {gpuName && <strong title={gpu?.name}>{gpuName}</strong>}
      {gpu ? <span className="telemetry-values">负载 {gpu.utilPercent}% · 温度 {gpu.tempC}°C · 显存 {gpu.vramUsedMb}/{gpu.vramTotalMb} MB</span>
        : <span>{telemetry ? 'GPU 遥测不可用' : '正在读取 GPU'}</span>}
    </div>
    <div className="telemetry-display">
      <span className={'badge ' + (display?.topology === 'extended' || display?.topology === 'single_physical' ? 'ok' : 'warn')}>
        <Monitor/>{display ? topologyLabels[display.topology] : '读取显示拓扑'}{dimensions && ' · ' + dimensions}
      </span>
      <button className="compact" disabled={busy} onClick={restore}><RotateCcw/>恢复单屏</button>
    </div>
  </div>
}

export function Modal({ title, close, children }: { title: string; close: () => void; children: ReactNode }) {
  const ref = useRef<HTMLDialogElement>(null)
  useEffect(() => {
    const dialog = ref.current!
    dialog.showModal()
    return () => dialog.close()
  }, [])
  return <dialog ref={ref} aria-label={title} onCancel={close} onClick={e => { if (e.target === ref.current) close() }}>
    <section className="dialog-body">
      <div className="dialog-header"><h2>{title}</h2>
        <button type="button" className="icon" onClick={close} aria-label="关闭"><X/></button></div>
      {children}
      <div id="dialog-message" aria-live="polite"/>
    </section>
  </dialog>
}
