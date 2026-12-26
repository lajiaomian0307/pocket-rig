import { useEffect, useState, useRef, type DragEvent } from 'react'
import { ArrowRight, File, Folder, FolderPlus, Gamepad2, Monitor, Pencil, Play, Plus, RefreshCw, ScanLine, Trash2 } from 'lucide-react'
import { api, hasLongshot, longshot, syncApolloMessage, type Game, type Page, type SyncApolloResponse } from './api'
import { Heading, Modal } from './ui'

export function Library({ hub, run, busy, reload }: Page) {
  const [add, setAdd] = useState(false)
  const [path, setPath] = useState('')
  const [drag, setDrag] = useState(false)
  const [selected, edit] = useState<Game>()
  const [remove, setRemove] = useState(false)
  const [sync, setSync] = useState(false)
  const [launch, setLaunch] = useState<Game>()
  const [hint, setHint] = useState('')
  const desktop = window.gameConnector
  const templates = hub.layouts.filter(l => !l.updatedAt)
  const found = hub.local?.longshot && !hasLongshot(hub.games)
  const importGame = (input: string) => run(async () => {
    const game = await api<Game>('/games/import', 'POST', { path: input.trim().replace(/^"|"$/g, '') })
    setAdd(false)
    setPath('')
    await reload()
    return game.name + ' 已加入游戏库。'
  })
  const importer = useRef(importGame)
  importer.current = importGame
  useEffect(() => {
    function dropped(event: Event) {
      setDrag(false)
      void importer.current((event as CustomEvent<string>).detail)
    }
    window.addEventListener('gc:game-drop', dropped)
    return () => window.removeEventListener('gc:game-drop', dropped)
  }, [])
  function drop(event: DragEvent) {
    event.preventDefault()
    setDrag(false)
    if (desktop) return
    const text = event.dataTransfer.getData('text/plain').trim()
    if (/^[a-z]:[\\/]/i.test(text)) { void importGame(text); return }
    const name = event.dataTransfer.files[0]?.name ?? ''
    setPath('')
    setHint('浏览器隐藏了本地完整路径，请粘贴' + (name ? ' “' + name + '” ' : '文件或目录') + '的完整路径。')
    setAdd(true)
  }
  const save = () => run(async () => {
    if (!selected) return
    const { id, name, apolloAppName, args, workingDir, launchMode, defaultLayoutId, useVirtualDisplay, adaptGameConfig } = selected
    await api('/games/' + id, 'PATCH', { name, apolloAppName, args, workingDir, launchMode, defaultLayoutId, useVirtualDisplay, adaptGameConfig })
    edit(undefined)
    await reload()
    return '已保存游戏设置。'
  })
  const pick = async (kind: 'file' | 'folder') => {
    try {
      const value = await desktop?.pickGameSource(kind)
      if (!value) return
      setPath(value)
      setHint(kind === 'file' && value.toLowerCase().endsWith('.exe')
        ? '当前选择的是程序。如需保留快捷方式参数，请选择含 .lnk 的目录，或直接拖入 .lnk 文件。' : '')
    } catch { setHint('无法打开选择器，请手动输入路径。') }
  }
  const openAdd = () => { setHint(''); setAdd(true) }
  return <div className={drag ? 'dragging library' : 'library'}
    onDragOver={e => { e.preventDefault(); setDrag(true) }} onDragLeave={e => {
      if (!e.currentTarget.contains(e.relatedTarget as Node | null)) setDrag(false)
    }} onDrop={drop}>
    <Heading title="游戏库" count={hub.games.length + ' 款游戏'}>
      <button className="primary" onClick={openAdd}><Plus/>添加游戏</button>
    </Heading>
    {found && <section className="discovery">
      <div className="flex items-center gap-3"><ScanLine className="accent"/>发现本机游戏</div>
      <h2>Longshot</h2>
      <div className="flex items-center gap-2"><Folder/>{longshot}</div>
      <button className="primary" disabled={busy} onClick={() => importGame(longshot)}><ArrowRight/>一键导入 Longshot</button>
    </section>}
    <div className="game-grid">
      {hub.games.map(game => <article key={game.id} className="panel game">
        <div className="flex items-center gap-4">
          <div className="art">{game.iconUrl ? <img alt="" src={game.iconUrl}/> : <Gamepad2/>}</div>
          <div className="flex-1 min-w-0"><h2>{game.name}</h2>
            <p>{game.launchMode === 'detached' ? '独立启动' : '跟踪进程'} · {game.launchMode}</p></div>
          <button className="icon" aria-label={'编辑 ' + game.name} onClick={() => {
            setRemove(false); setSync(false); edit(game)
          }}><Pencil/></button>
        </div>
        <div className="flex flex-wrap gap-2">
          <span className={'badge ' + (game.useVirtualDisplay ? 'ok' : '')}><Monitor/>{game.useVirtualDisplay ? '虚拟屏' : '物理屏'}</span>
          <a href="#layouts" className="badge"><Gamepad2/>{templates.find(t => t.layoutId === game.defaultLayoutId)?.name ?? game.defaultLayoutId}</a>
        </div>
        <div className="flex gap-2 flex-wrap">
          <button disabled={busy} title="将游戏库内所有托管游戏同步至串流引擎并自动重载" onClick={() => run(async () => {
            const result = await api<SyncApolloResponse>('/games/sync-apollo', 'POST')
            return syncApolloMessage(result)
          })}><RefreshCw/>同步到 Apollo</button>
          <button className="primary flex-1" onClick={() => setLaunch(game)}><Play/>本地试跑</button>
        </div>
      </article>)}
      <button className="dropzone" onClick={openAdd}><FolderPlus/>
        <span>拖放快捷方式、程序或游戏文件夹到这里</span><small>.lnk / .exe</small>
      </button>
    </div>

    {add && <Modal title="添加游戏" close={() => setAdd(false)}>
      {desktop && <div className="flex flex-wrap gap-3">
        <button onClick={() => pick('file')}><File/>选择快捷方式或程序</button>
        <button onClick={() => pick('folder')}><Folder/>选择文件夹</button></div>}
      <form onSubmit={e => { e.preventDefault(); void importGame(path) }}>
        <label>本机路径<input required autoFocus value={path} onChange={e => setPath(e.target.value)} placeholder={longshot}/></label>
        <p>{hint || '支持 .lnk、.exe 或游戏目录。优先读取快捷方式，保留完整启动参数。'}</p>
        <button className="primary" disabled={busy || !path.trim()}>导入游戏</button>
      </form>
    </Modal>}
    {selected && <Modal title={remove ? '移除游戏' : '编辑游戏'} close={() => edit(undefined)}>
      {remove ? <>
        <p>从游戏库中移除「{selected.name}」？本地游戏文件和存档会保留。</p>
        <label className="toggle"><input type="checkbox" checked={sync} onChange={e => setSync(e.target.checked)}/>同时更新 Apollo 应用列表</label>
        <div className="actions"><button onClick={() => setRemove(false)}>返回</button>
          <button className="danger" disabled={busy} onClick={() => run(async () => {
            await api('/games/' + selected.id + '?syncApollo=' + sync, 'DELETE')
            edit(undefined); await reload(); return '已从游戏库移除。'
          })}>确认移除</button></div>
      </> : <form onSubmit={e => { e.preventDefault(); void save() }}>
        <div className="fields">
          <label>游戏名称<input required value={selected.name} onChange={e => edit({ ...selected, name: e.target.value })}/></label>
          <label>Apollo 名称<input required value={selected.apolloAppName} onChange={e => edit({ ...selected, apolloAppName: e.target.value })}/></label>
        </div>
        <label>启动参数<textarea rows={3} value={selected.args} onChange={e => edit({ ...selected, args: e.target.value })}/></label>
        <label>工作目录<input required value={selected.workingDir} onChange={e => edit({ ...selected, workingDir: e.target.value })}/></label>
        <div className="fields">
          <label>启动模式<select value={selected.launchMode} onChange={e => edit({ ...selected, launchMode: e.target.value as Game['launchMode'] })}>
            <option value="detached">独立启动 · detached</option><option value="cmd">跟踪进程 · cmd</option></select></label>
          <label>默认手柄布局<select value={selected.defaultLayoutId} onChange={e => edit({ ...selected, defaultLayoutId: e.target.value })}>
            {templates.map(t => <option key={t.layoutId} value={t.layoutId}>{t.name}</option>)}</select></label>
        </div>
        <span className={'badge ' + (selected.configAdapter?.supported ? 'ok' : '')}>
          {selected.configAdapter?.supported ? '支持自动对齐 · ' + selected.configAdapter.label : '暂无游戏配置适配器'}
        </span>
        <label className="toggle"><input type="checkbox" checked={selected.adaptGameConfig !== false}
          disabled={!selected.configAdapter?.supported} onChange={e => edit({ ...selected, adaptGameConfig: e.target.checked })}/>
          串流时自动对齐游戏本体画质与帧率（退出无损还原）</label>
        {selected.configAdapter?.backupPending && <button type="button" disabled={busy} onClick={() => run(async () => {
          await api('/games/' + selected.id + '/restore-config', 'POST')
          edit(undefined)
          await reload()
          return '已还原游戏原始配置'
        })}>还原游戏原始配置</button>}
        <label className="toggle"><input type="checkbox" checked={selected.useVirtualDisplay}
          onChange={e => edit({ ...selected, useVirtualDisplay: e.target.checked })}/>使用 Apollo 虚拟显示器</label>
        <div className="actions"><button className="danger" type="button" onClick={() => setRemove(true)}><Trash2/>移除游戏</button>
          <button className="primary" disabled={busy}>保存更改</button></div>
      </form>}
    </Modal>}
    {launch && <Modal title="本地试跑" close={() => setLaunch(undefined)}>
      <p>将在本机直接启动「{launch.name}」。请确认以下程序和参数可信。</p>
      <code>{launch.executable} {launch.args}</code>
      <button disabled={busy} className="primary" onClick={() => run(async () => {
        await api('/games/' + launch.id + '/launch-test', 'POST')
        setLaunch(undefined); return '已请求 Windows 启动游戏。'
      })}><Play/>确认启动</button>
    </Modal>}
  </div>
}
