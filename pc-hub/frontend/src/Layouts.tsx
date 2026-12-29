import { useEffect, useState } from 'react'
import { Check, Download, RotateCcw, Upload } from 'lucide-react'
import { api, templateKey, timeText, type Control, type Layout, type Page } from './api'
import { Heading, Modal } from './ui'

const width = 1568, height = 720
function PadControl({ c }: { c: Control }) {
  const r = (c.radius ?? 0.05) * height
  const label = c.bindings?.join('+') ?? c.label ?? (c.binding === 'LEFT_STICK' ? 'L' : 'R')
  return <g transform={'translate(' + (c.x * width) + ' ' + (c.y * height) + ')'}>
    {c.type === 'TOUCH_LOOK_PAD' ? <>
      <rect width={width * (c.width ?? 0)} height={height * (c.height ?? 0)} rx="24" fill="#9399a8" fillOpacity=".16"
        stroke="#9399a8" strokeWidth="2" strokeDasharray="10 10"/>
      <text x="16" y="35" fill="#c4c6d0" fontSize="22">触控视角</text>
    </> : c.type === 'DPAD' ? <path transform={'scale(' + r / 3 + ')'} d="M-1 -3h2v2h2v2h-2v2h-2v-2h-2v-2h2Z"
      stroke="#bcbfc9" strokeWidth=".15" strokeLinejoin="round" fill="#34343e"/> : <>
      <circle r={r} fill={c.type === 'MACRO_BUTTON' ? '#494956' : '#282831'} stroke="#9599a7" strokeWidth="3"/>
      {c.type === 'JOYSTICK' && <circle r={r * .62} fill="#494956" stroke="#f4f4f6" strokeWidth="3"/>}
      <text textAnchor="middle" dominantBaseline="central" fontWeight="600" fill="#f4f4f6"
        fontSize={Math.max(12, Math.min(32, r * 2.75 / label.length))}>{label}</text>
    </>}
  </g>
}

export function ControllerPreview({ layout }: { layout: Layout }) {
  return <svg viewBox="0 0 1568 720" className="preview" role="img" aria-label={layout.name + ' 手柄预览'}>
    <defs><pattern id="grid" width="56" height="48" patternUnits="userSpaceOnUse">
      <path d="M56 0H0V48" fill="none" stroke="#222229" strokeWidth="2"/></pattern></defs>
    <rect width="100%" height="100%" fill="url(#grid)"/>
    {[...layout.controls].sort((a,b) => Number(b.type === 'TOUCH_LOOK_PAD') - Number(a.type === 'TOUCH_LOOK_PAD'))
      .map(c => <PadControl key={c.id} c={c}/>)}
  </svg>
}

export function Layouts({ hub, busy, run, reload }: Page) {
  const [key, select] = useState('')
  const [target, setTarget] = useState('')
  const [dialog, open] = useState<'import' | 'reset'>()
  const [file, setFile] = useState<File>()
  const selected = hub.layouts.find(l => templateKey(l) === key) ?? hub.layouts[0]
  const gameName = (id: string) => hub.games.find(g => g.id === id)?.name ?? id
  useEffect(() => { if (!dialog) setFile(undefined) }, [dialog])
  function exportLayout(layout: Layout) {
    const link = document.createElement('a')
    link.href = URL.createObjectURL(new Blob([JSON.stringify(layout, null, 2)], { type: 'application/json' }))
    link.download = layout.layoutId + '.json'
    link.click()
    setTimeout(() => URL.revokeObjectURL(link.href), 1000)
  }
  const importFile = () => run(async () => {
    if (!file || !target) throw Error('请选择游戏和 JSON 文件。')
    if (file.size > 256 * 1024) throw Error('布局文件不能超过 256 KB。')
    let input: unknown
    try { input = JSON.parse((await file.text()).replace(/^\uFEFF/, '')) }
    catch { throw Error('无法读取 JSON，请检查文件格式。') }
    if (!input || typeof input !== 'object' || Array.isArray(input)) throw Error('无效的布局文件。')
    const version = hub.layouts.find(l => l.gameId === target)?.updatedAt ?? 0
    const layout = await api<Layout>('/layouts/' + target, 'PUT', { ...input, gameId: target, updatedAt: version })
      .catch(async error => { await reload(); throw error })
    open(undefined); select(templateKey(layout)); await reload(); return '已导入游戏手柄方案。'
  })
  return <>
    <Heading title="手柄方案">
      <button className="primary" onClick={() => { setTarget(hub.games.find(g => g.id === selected?.gameId)?.id ?? hub.games[0]?.id ?? ''); open('import') }}>
        <Upload/>导入 JSON</button>
    </Heading>
    <div className="layout-columns">
      <section className="panel options">
        {['内置模板','游戏自定义'].map((title, i) => {
          const list = hub.layouts.filter(l => Number(!!l.updatedAt) === i)
          return <div key={title}><h3>{title}</h3>
            {list.map(l => <button key={templateKey(l)} aria-pressed={selected === l} onClick={() => select(templateKey(l))}>
              <span>{l.name}{!!l.updatedAt && <small>{gameName(l.gameId)}</small>}</span>
              {selected === l && <Check/>}
            </button>)}
            {!list.length && <p>暂无自定义方案</p>}</div>
        })}
      </section>
      {selected && <section className="panel layout">
        <h2>{selected.name}</h2>
        <p>真我 GT8 Pro · 3136 × 1440 · {selected.controls.length} 个控件</p>
        <ControllerPreview layout={selected}/>
        <div className="setting-row">
          <p>{selected.updatedAt ? gameName(selected.gameId) + ' · 更新于 ' + timeText(selected.updatedAt) : '内置模板 · 以屏幕安全区为基准预览'}</p>
          <div className="toolbar">
            <button onClick={() => exportLayout(selected)}><Download/>导出 JSON</button>
            {!!selected.updatedAt && <button onClick={() => open('reset')}><RotateCcw/>恢复默认</button>}
          </div>
        </div>
      </section>}
    </div>
    {dialog === 'import' && <Modal title="导入手柄方案" close={() => open(undefined)}>
      {hub.games.length ? <>
        <label>目标游戏<select value={target} onChange={e => setTarget(e.target.value)}>
          {hub.games.map(g => <option key={g.id} value={g.id}>{g.name}</option>)}</select></label>
        <label>布局 JSON<input type="file" accept=".json,application/json" onChange={e => setFile(e.target.files?.[0])}/></label>
        <p>导入后将覆盖该游戏当前的自定义方案，建议先导出备份。</p>
        <button disabled={busy || !file} className="primary" onClick={importFile}>确认导入并覆盖</button>
      </> : <p>请先在游戏库中添加游戏，再选择导入目标。</p>}
    </Modal>}
    {dialog === 'reset' && selected && <Modal title="恢复默认方案" close={() => open(undefined)}>
      <p>确认删除「{gameName(selected.gameId)}」的自定义布局并恢复默认模板？</p>
      <button disabled={busy} className="danger" onClick={() => run(async () => {
        await api('/layouts/' + selected.gameId + '?updatedAt=' + selected.updatedAt, 'DELETE')
        select(hub.games.find(g => g.id === selected.gameId)?.defaultLayoutId ?? '')
        open(undefined); await reload(); return '已恢复默认方案。'
      })}>确认恢复</button>
    </Modal>}
  </>
}
