'use strict';
// Fox PS5 für Windows – gleiche Oberfläche wie die Android-App (app/index.html), Technik in backend.js
const { app, BrowserWindow, ipcMain, dialog, Notification, shell } = require('electron');
const path = require('path');
const { createBackend } = require('./backend');

let win = null;
if (!app.requestSingleInstanceLock()) app.quit();
app.setAppUserModelId('de.foxps5.win');

function createWindow() {
  win = new BrowserWindow({
    width: 480, height: 900, minWidth: 380, minHeight: 600,
    title: 'Fox PS5', backgroundColor: '#0c0c0f', icon: path.join(__dirname, 'fox.ico'),
    autoHideMenuBar: true,
    webPreferences: { preload: path.join(__dirname, 'preload.js'), contextIsolation: true, nodeIntegration: false }
  });
  win.loadFile(path.join(__dirname, 'app', 'index.html'));
  win.webContents.setWindowOpenHandler(({ url }) => { shell.openExternal(url); return { action: 'deny' }; });
  win.on('closed', () => { win = null; });
}

const backend = createBackend({
  emit: (name, data) => { if (win && !win.isDestroyed()) win.webContents.send('ps5-ev', name, data); },
  isVisible: () => !!(win && win.isVisible() && win.isFocused() && !win.isMinimized()),
  notify: (title, body) => { try { const n = new Notification({ title, body, icon: path.join(__dirname, 'fox.ico') }); n.on('click', () => { if (win) { win.show(); win.focus(); } }); n.show(); } catch (e) {} },
  downloadsDir: app.getPath('downloads'),
  dataDir: app.getPath('userData'),
  dialogs: {
    openFiles: async (multi, filters) => {
      const r = await dialog.showOpenDialog(win, { properties: multi ? ['openFile', 'multiSelections'] : ['openFile'], filters });
      return r.canceled ? [] : r.filePaths;
    },
    openFolder: async () => {
      const r = await dialog.showOpenDialog(win, { properties: ['openDirectory'] });
      return r.canceled ? null : r.filePaths[0];
    }
  }
});

ipcMain.handle('ps5', async (e, method, args) => {
  const fn = backend[method];
  if (typeof fn !== 'function') throw new Error('Unbekannte Funktion: ' + method);
  try {
    return (await fn(args || {})) || {};
  } catch (err) {
    throw new Error(String((err && err.message) || err));
  }
});
ipcMain.handle('app-info', () => ({ version: app.getVersion() }));
ipcMain.handle('open-path', (e, p) => shell.openPath(p));

app.on('second-instance', () => { if (win) { if (win.isMinimized()) win.restore(); win.focus(); } });
app.whenReady().then(createWindow);
app.on('window-all-closed', () => app.quit());
