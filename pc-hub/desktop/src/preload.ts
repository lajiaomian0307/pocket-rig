import { contextBridge, ipcRenderer, webUtils } from 'electron'

contextBridge.exposeInMainWorld('gameConnector', {
  pickGameSource: (kind: 'file' | 'folder') => ipcRenderer.invoke('gc:pick', kind),
  openExternal: (url: string) => ipcRenderer.invoke('gc:external', url),
})

// Only an actual drop provides a File backed by a local path. Never expose
// arbitrary path lookup, ipcRenderer or Node APIs to the renderer.
window.addEventListener('dragover', event => event.preventDefault())
window.addEventListener('drop', event => {
  event.preventDefault()
  const file = event.dataTransfer?.files[0]
  if (!event.isTrusted || !file || !document.querySelector('.library') || document.querySelector('dialog[open]')) return
  const path = webUtils.getPathForFile(file)
  if (path) window.dispatchEvent(new CustomEvent('gc:game-drop', { detail: path }))
}, true)
