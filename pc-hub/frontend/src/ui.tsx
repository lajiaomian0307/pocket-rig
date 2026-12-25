import { useEffect, useRef, type ReactNode } from 'react'
import { X } from 'lucide-react'

export function Heading({ title, count, children }: { title: string; count?: string; children?: ReactNode }) {
  return <div className="heading flex items-center justify-between gap-4 flex-wrap">
    <div className="flex items-center gap-5"><h1>{title}</h1>{count && <span className="muted">{count}</span>}</div>
    {children}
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
      <div className="flex items-center justify-between gap-4"><h2>{title}</h2>
        <button type="button" className="icon" onClick={close} aria-label="关闭"><X/></button></div>
      {children}
      <div id="dialog-message" aria-live="polite"/>
    </section>
  </dialog>
}
