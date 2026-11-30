const { contextBridge, ipcRenderer, webUtils } = require('electron');
contextBridge.exposeInMainWorld('pf', {
  phone: () => ipcRenderer.invoke('pf:phone'),
  web: () => ipcRenderer.invoke('pf:browser'),
  mounts: () => ipcRenderer.invoke('pf:mounts'),
  mount: (name, removable) => ipcRenderer.invoke('pf:mount', name, removable),
  unmount: name => ipcRenderer.invoke('pf:unmount', name),
  list: p => ipcRenderer.invoke('pf:list', p),
  mkdir: (dir, name) => ipcRenderer.invoke('pf:mkdir', dir, name),
  del: p => ipcRenderer.invoke('pf:delete', p),
  download: (p, name) => ipcRenderer.invoke('pf:download', p, name),
  upload: (dir, paths) => ipcRenderer.invoke('pf:upload', dir, paths),
  pathFor: f => webUtils.getPathForFile(f),
  onProgress: cb => ipcRenderer.on('pf:progress', (_, d) => cb(d)),
  onPhone: cb => ipcRenderer.on('phone', (_, on) => cb(on)),
});
