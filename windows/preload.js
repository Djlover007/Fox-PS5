'use strict';
// Brücke: die Oberfläche spricht mit "Capacitor.Plugins.PS5" – hier zeigt das auf backend.js
const { contextBridge, ipcRenderer } = require('electron');

const METHODS = ['connect', 'disconnect', 'cancel', 'cancelOp', 'askNotify', 'setShortcuts', 'getShared', 'list', 'mkdir', 'rename', 'remove',
  'search', 'du', 'readFile', 'writeFile', 'saveLocal', 'download', 'pickFiles', 'pickFolder', 'upload', 'copy', 'pickTree', 'sync',
  'pickPayload', 'listPayloads', 'deletePayload', 'sharedToPayload', 'sendPayload', 'watchStart', 'watchStop',
  'klogStart', 'klogStop', 'klogSetAlarm', 'scan', 'probe', 'urlInfo', 'urlToPs5'];

const listeners = {};
ipcRenderer.on('ps5-ev', (e, name, data) => { (listeners[name] || []).forEach((cb) => { try { cb(data); } catch (x) {} }); });

const PS5 = {};
METHODS.forEach((m) => {
  PS5[m] = (args) => ipcRenderer.invoke('ps5', m, args || {}).catch((e) => {
    const msg = String((e && e.message) || e).replace(/^Error invoking remote method 'ps5':\s*(Error:\s*)?/, '');
    throw new Error(msg);
  });
});
PS5.addListener = (name, cb) => {
  (listeners[name] = listeners[name] || []).push(cb);
  return { remove: () => { listeners[name] = (listeners[name] || []).filter((x) => x !== cb); } };
};

contextBridge.exposeInMainWorld('Capacitor', {
  isNativePlatform: () => true,
  getPlatform: () => 'windows',
  Plugins: { PS5 },
  registerPlugin: () => null
});
contextBridge.exposeInMainWorld('FOX_PLATFORM', 'windows');

// Texte für den PC: "Handy" -> "PC"
const RULES = [[/aufs Handy/g, 'auf den PC'], [/Aufs Handy/g, 'Auf den PC'], [/vom Handy/g, 'vom PC'], [/auf dem Handy/g, 'auf dem PC'],
  [/Handy-Ordner/g, 'PC-Ordner'], [/das Handy/g, 'den PC'], [/Das Handy/g, 'Der PC'], [/im Handy/g, 'auf dem PC'], [/Handy/g, 'PC'],
  [/Download\/Fox PS5/g, 'Downloads\\Fox PS5'], [/Android-App/g, 'App'], [/im WLAN/g, 'im Netzwerk'], [/gleiche WLAN/g, 'gleiche Netzwerk'],
  [/das Display ausmachen/g, 'das Fenster minimieren'], [/Display/g, 'Bildschirm']];
function fix(node) {
  if (node.nodeType === 3) {
    let t = node.nodeValue, o = t;
    if (!/Handy|Download\/|Android|WLAN|Display/.test(t)) return;
    RULES.forEach(([a, b]) => { t = t.replace(a, b); });
    if (t !== o) node.nodeValue = t;
  } else if (node.nodeType === 1) {
    if (node.tagName === 'SCRIPT' || node.tagName === 'STYLE' || node.tagName === 'TEXTAREA') return;
    if (node.placeholder && /Handy|WLAN/.test(node.placeholder)) RULES.forEach(([a, b]) => { node.placeholder = node.placeholder.replace(a, b); });
    node.childNodes.forEach(fix);
  }
}
window.addEventListener('DOMContentLoaded', () => {
  fix(document.body);
  new MutationObserver((ms) => ms.forEach((m) => { m.addedNodes.forEach(fix); if (m.type === 'characterData') fix(m.target); }))
    .observe(document.body, { childList: true, subtree: true, characterData: true });
});
