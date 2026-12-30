'use strict';
// Fox PS5 für Windows – gleiche Oberfläche wie die Android-App (app/index.html), Technik in backend.js
const { app, BrowserWindow, ipcMain, dialog, Notification, shell } = require('electron');
const path = require('path');
const fs = require('fs');

// ---- Fehler-Protokoll: %APPDATA%\Fox PS5\fox-ps5-log.txt ----
function logFile() { try { return path.join(app.getPath('userData'), 'fox-ps5-log.txt'); } catch (e) { return null; } }
function log(...a) {
  const f = logFile(); if (!f) return;
  try { fs.mkdirSync(path.dirname(f), { recursive: true }); fs.appendFileSync(f, new Date().toISOString() + ' ' + a.map(String).join(' ') + '\r\n'); } catch (e) {}
}
function fatal(title, err) {
  const msg = String((err && err.stack) || err);
  log(title, msg);
  try { dialog.showErrorBox('Fox PS5 – ' + title, msg + '\n\nProtokoll: ' + (logFile() || '-') + '\nBitte ein Bildschirmfoto davon an Mr.Fox schicken.'); } catch (e) {}
}
process.on('uncaughtException', (e) => fatal('Fehler', e));
process.on('unhandledRejection', (e) => log('Unbehandelt', (e && e.stack) || e));

// Grafikkarte macht Probleme? Dann beim nächsten Start ohne Hardware-Beschleunigung
const gpuFlag = () => path.join(app.getPath('userData'), 'no-gpu.flag');
try { if (fs.existsSync(gpuFlag()) || process.argv.includes('--no-gpu')) { app.disableHardwareAcceleration(); log('Start ohne Hardware-Beschleunigung'); } } catch (e) {}
app.on('child-process-gone', (e, d) => {
  log('Prozess beendet', d.type, d.reason, d.exitCode);
  if (d.type === 'GPU' && d.reason !== 'clean-exit') {
    try { if (!fs.existsSync(gpuFlag())) { fs.writeFileSync(gpuFlag(), '1'); app.relaunch({ args: process.argv.slice(1).concat(['--no-gpu']) }); app.exit(0); } } catch (x) {}
  }
});

let createBackend;
try { ({ createBackend } = require('./backend')); }
catch (e) { app.whenReady().then(() => { fatal('Start fehlgeschlagen', e); app.exit(1); }); }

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
  win.webContents.on('render-process-gone', (e, d) => {
    log('Oberfläche abgestürzt', d.reason, d.exitCode);
    if (d.reason !== 'clean-exit' && win) { const r = dialog.showMessageBoxSync(win, { type: 'error', title: 'Fox PS5', message: 'Die Oberfläche ist abgestürzt (' + d.reason + ').', buttons: ['Neu laden', 'Beenden'] }); if (r === 0) win.reload(); else app.quit(); }
  });
  win.webContents.on('did-fail-load', (e, code, desc) => log('Laden fehlgeschlagen', code, desc));
  win.webContents.on('console-message', (e, level, message) => { if (level >= 3) log('Oberfläche:', message); });
}

const backend = !createBackend ? {} : createBackend({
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
app.whenReady().then(() => { if (!createBackend) return; log('Start', app.getVersion(), process.platform, process.arch, process.getSystemVersion()); try { createWindow(); } catch (e) { fatal('Fenster', e); } });
app.on('window-all-closed', () => app.quit());
