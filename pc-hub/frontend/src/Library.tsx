import { useEffect, useState, useRef, type DragEvent } from 'react'
import { ArrowRight, Clock3, File, Folder, Gamepad2, Monitor, Pencil, Play, Plus, RefreshCw, ScanLine, Search, Trash2 } from 'lucide-react'
import { api, hasLongshot, longshot, syncApolloMessage, timeText, type BatchImport, type Game, type GameCandidate, type Page, type SyncApolloResponse } from './api'
import { Heading, Modal } from './ui'

const sources = { steam: 'Steam', epic: 'Epic', shortcut: '快捷方式', longshot: 'Longshot' }

function GameIcon({ url, cover = false }: { url: string | null; cover?: boolean }) {
  const [broken, setBroken] = useState<string>()
  return <div className={cover ? 'art' : 'hero-icon'} aria-hidden="true">
    {url && url !== broken ? <>
      {cover && <img className="ambient" alt="" src={url}/>}
      <img className="game-icon" alt="" src={url} onError={() => setBroken(url)}/>
    </> : <Gamepad2/>}
  </div>
}

export function Library({ hub, run, busy, reload, scanRequested, onScanHandled }: Page & {
  scanRequested?: boolean; onScanHandled?: () => void
}) {
  const [add, setAdd] = useState(false)
  const [path, setPath] = useState('')
  const [drag, setDrag] = useState(false)
  const [selected, edit] = useState<Game>()
  const [remove, setRemove] = useState(false)
  const [sync, setSync] = useState(false)
  const [launch, setLaunch] = useState<Game>()
  const [hint, setHint] = useState('')
  const [query, setQuery] = useState('')
  const [candidates, setCandidates] = useState<GameCandidate[]>()
  const [picked, setPicked] = useState<string[]>([])
  const [syncDiscovery, setSyncDiscovery] = useState(false)
  const [discoveryErrors, setDiscoveryErrors] = useState<Record<string, string>>({})
  const desktop = typeof window === 'undefined' ? undefined : window.gameConnector
  const templates = hub.layouts.filter(l => !l.updatedAt)
  const found = hub.local?.longshot && !hasLongshot(hub.games)
  const filtered = hub.games.filter(game => game.name.toLowerCase().includes(query.trim().toLowerCase()))
    .sort((a, b) => (b.lastPlayedAt ?? 0) - (a.lastPlayedAt ?? 0))
  const featured = !query.trim() && filtered[0]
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
  const discover = () => run(async () => {
    const games = await api<GameCandidate[]>('/games/discover')
    setPicked(games.filter(game => !game.alreadyImported).map(game => game.path))
    setDiscoveryErrors({})
    setSyncDiscovery(false)
    setCandidates(games)
  })
  useEffect(() => {
    if (!scanRequested || busy) return
    onScanHandled?.()
    void discover()
  }, [scanRequested, busy, onScanHandled, discover])
  const importFound = (paths: string[]) => run(async () => {
    const result = await api<BatchImport>('/games/import-batch', 'POST', { paths, syncApollo: syncDiscovery })
    const failed = new Set(result.failures.map(entry => entry.path))
    const completed = new Set(paths.filter(path => !failed.has(path)))
    setCandidates(previous => previous?.map(game => completed.has(game.path) ? { ...game, alreadyImported: true } : game))
    setPicked(previous => previous.filter(path => !completed.has(path)))
    setDiscoveryErrors(Object.fromEntries(result.failures.map(entry => [entry.path, entry.error])))
    await reload()
    return '已导入 ' + result.imported.length + ' 款游戏' + (failed.size ? '，' + failed.size + ' 款导入失败。' : '。') +
      (result.sync ? ' ' + syncApolloMessage(result.sync) : result.syncError ? ' Apollo 同步失败，可从游戏库重试。' : '')
  })
  function gameBadges(game: Game, hero = false) {
    const layout = templates.find(t => t.layoutId === game.defaultLayoutId)
    return <div className="game-badges">
      <span className="badge"><Monitor/>{game.useVirtualDisplay ? '虚拟屏' : '物理屏'}</span>
      <a href="#layouts" className="badge"><Gamepad2/>{hero && '手柄方案 · '}{layout?.name ?? game.defaultLayoutId}</a>
      {game.lastPlayedAt !== undefined ? <span className="badge" title={timeText(game.lastPlayedAt)}>
        <Clock3/>最近游玩{game.playCount ? ' · ' + game.playCount + ' 次' : ''}</span>
        : hero && <span className="badge"><Clock3/>尚未游玩</span>}
      {!hero && game.configAdapter?.supported && <span className="badge">{game.configAdapter.label}</span>}
    </div>
  }
  function gameActions(game: Game) {
    return <div className="game-actions">
      <button className="primary" onClick={() => setLaunch(game)}><Play/>本地试跑</button>
      <button disabled={busy} title="将游戏库内所有托管游戏同步至串流引擎并自动重载" onClick={() => run(async () => {
        const result = await api<SyncApolloResponse>('/games/sync-apollo', 'POST')
        return syncApolloMessage(result)
      })}><RefreshCw/>同步到 Apollo</button>
    </div>
  }
  return <div className={drag ? 'dragging library' : 'library'}
    onDragOver={e => { e.preventDefault(); setDrag(true) }} onDragLeave={e => {
      if (!e.currentTarget.contains(e.relatedTarget as Node | null)) setDrag(false)
    }} onDrop={drop}>
    <Heading title="游戏库" count={hub.games.length + ' 款游戏'}>
      <div className="library-search"><Search/><input type="search" aria-label="搜索游戏" placeholder="搜索游戏"
        value={query} onChange={event => setQuery(event.target.value)}/></div>
      <button disabled={busy} onClick={discover}><ScanLine/>扫描本机游戏 (Steam/Epic/快捷方式)</button>
      <button className="primary" onClick={openAdd}><Plus/>添加游戏</button>
    </Heading>
    {featured && <section className="panel feature" aria-label="精选游戏">
      <div className="feature-title"><GameIcon url={featured.iconUrl}/><h2>{featured.name}</h2></div>
      {gameBadges(featured, true)}
      {gameActions(featured)}
    </section>}
    {found && <section className={'panel discovery ' + (hub.games.length ? 'setting-row' : 'feature')}>
      <div>
        <p className="flex items-center gap-2"><ScanLine/>发现本机游戏</p>
        <h2>Longshot</h2>
        <p className="flex items-center gap-2"><Folder/>{longshot}</p>
      </div>
      <button className="primary" disabled={busy} onClick={() => importGame(longshot)}><ArrowRight/>一键导入 Longshot</button>
    </section>}
    <div className="game-grid">
      {filtered.map(game => <article key={game.id} className="panel game">
        <GameIcon url={game.iconUrl} cover/>
        <div className="game-info">
          <div className="setting-row">
            <div><h2>{game.name}</h2>
              <p>{game.launchMode === 'detached' ? '独立启动' : '跟踪进程'} · {game.launchMode}</p></div>
            <button className="icon" aria-label={'编辑 ' + game.name} onClick={() => {
              setRemove(false); setSync(false); edit(game)
            }}><Pencil/></button>
          </div>
          {gameBadges(game)}
          {gameActions(game)}
        </div>
      </article>)}
      {!query.trim() && <button className="dropzone" onClick={openAdd}><Plus/><strong>添加游戏</strong>
        <span>拖放快捷方式、程序或游戏文件夹到这里</span><small>.lnk / .exe</small>
      </button>}
    </div>
    {query.trim() && !filtered.length && <p>没有匹配的游戏。</p>}

    {candidates && <Modal title="扫描本机游戏" close={() => { if (!busy) setCandidates(undefined) }}>
      {!candidates.length && <p>未找到可导入的游戏。</p>}
      <div className="scan-results">
        {candidates.map(game => <div className="scan-result" key={game.path}>
          <label className="toggle">
            <input type="checkbox" aria-label={'选择 ' + game.name} disabled={busy || game.alreadyImported}
              checked={picked.includes(game.path)} onChange={event => {
                const checked = event.target.checked
                setPicked(previous => checked ? [...previous, game.path] : previous.filter(path => path !== game.path))
              }}/>
            <span><strong>{game.name}</strong><small title={game.path}>{sources[game.source]} · {game.path}</small>
              {discoveryErrors[game.path] && <small role="status">导入失败，请检查游戏路径后重试。</small>}</span>
          </label>
          {game.alreadyImported ? <span className="badge">已导入</span> :
            <button disabled={busy} onClick={() => importFound([game.path])}>导入</button>}
        </div>)}
      </div>
      {candidates.some(game => !game.alreadyImported) && <div className="actions discovery-actions">
        <label className="toggle"><input type="checkbox" disabled={busy} checked={syncDiscovery}
          onChange={event => setSyncDiscovery(event.target.checked)}/>同时同步到 Apollo</label>
        <button className="primary" disabled={busy || !picked.length} onClick={() => importFound(picked)}>导入所选 ({picked.length})</button>
      </div>}
    </Modal>}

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
        <label className="toggle"><input type="checkbox" role="switch" checked={selected.adaptGameConfig !== false}
          disabled={!selected.configAdapter?.supported} onChange={e => edit({ ...selected, adaptGameConfig: e.target.checked })}/>
          串流时自动对齐游戏本体画质与帧率（退出无损还原）</label>
        {selected.configAdapter?.backupPending && <button type="button" disabled={busy} onClick={() => run(async () => {
          await api('/games/' + selected.id + '/restore-config', 'POST')
          edit(undefined)
          await reload()
          return '已还原游戏原始配置'
        })}>还原游戏原始配置</button>}
        <label className="toggle"><input type="checkbox" role="switch" checked={selected.useVirtualDisplay}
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
