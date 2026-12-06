'use strict';
// Fox PS5 für Windows: gleiche Funktionen wie das Android-Plugin "PS5", umgesetzt mit Node (basic-ftp).
const ftp = require('basic-ftp');
const fs = require('fs');
const fsp = require('fs/promises');
const path = require('path');
const os = require('os');
const net = require('net');
const { Readable, Writable, PassThrough } = require('stream');
const { once } = require('events');

class NoRetry extends Error {}
class Abort extends Error { constructor() { super('Abgebrochen'); } }

function createBackend(opts) {
  const emit = opts.emit;                 // (event, data) => void
  const dialogs = opts.dialogs;           // { openFiles, openFolder }
  const notify = opts.notify || (() => {});
  const isVisible = opts.isVisible || (() => true);
  const downloadsDir = opts.downloadsDir; // Ordner "Fox PS5" liegt darin
  const dataDir = opts.dataDir;           // Payloads usw.

  let cfg = null;          // {host, port, user, pass}
  let main = null;         // Verbindung fürs Blättern
  let mainQ = Promise.resolve();
  let xferQ = Promise.resolve();
  let cancel = false, cancelOp = false;
  let klogSock = null, klogAlarm = false, lastAlarm = 0;
  let watchTimer = null, watchId = 0;
  const BAD = /error|panic|fatal|crash|exception|kernel trap|segfault/i;

  const payDir = path.join(dataDir, 'payloads');
  fs.mkdirSync(payDir, { recursive: true });

  const join = (d, n) => (d.endsWith('/') ? d + n : d + '/' + n);
  const baseName = (p) => { const b = p.replace(/\/+$/, ''); return b.slice(b.lastIndexOf('/') + 1); };
  const safe = (n) => { const s = String(n || 'payload.elf').replace(/[\\/:*?"<>|]/g, '_').trim(); return s || 'payload.elf'; };
  const mb = (b) => b < 1048576 ? Math.max(1, Math.round(b / 1024)) + ' KB' : b < 1073741824 ? (b / 1048576).toFixed(1).replace('.', ',') + ' MB' : (b / 1073741824).toFixed(2).replace('.', ',') + ' GB';
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  const skipName = (n) => !n || n === '.' || n === '..';
  const isNet = (e) => /ECONNRESET|ETIMEDOUT|EPIPE|ECONNREFUSED|ENETUNREACH|EHOSTUNREACH|closed|Timeout|socket/i.test(String(e && (e.code || e.message)));

  async function open() {
    if (!cfg) throw new NoRetry('Nicht verbunden. Gib zuerst die IP der PS5 ein.');
    const c = new ftp.Client(20000);
    c.ftp.encoding = 'utf8';
    try {
      await c.access({ host: cfg.host, port: cfg.port, user: cfg.user, password: cfg.pass, secure: false });
    } catch (e) {
      c.close();
      if (/530|login|Login/.test(String(e.message))) throw new NoRetry('Anmeldung abgelehnt: ' + e.message);
      throw new Error('Keine Verbindung zu ' + cfg.host + ':' + cfg.port + '. Läuft der FTP-Server auf der PS5 und ist der PC im selben Netzwerk?');
    }
    return c;
  }

  // Blätter-Verbindung, Befehle nacheinander
  function onMain(fn) {
    const run = async () => {
      for (let attempt = 0; attempt < 2; attempt++) {
        try {
          if (!main || main.closed) main = await open();
          return await fn(main);
        } catch (e) {
          if (attempt === 0 && !(e instanceof NoRetry) && !(e instanceof Abort) && isNet(e)) { try { main && main.close(); } catch (x) {} main = null; continue; }
          throw e;
        }
      }
    };
    const p = mainQ.then(run, run);
    mainQ = p.catch(() => {});
    return p;
  }

  function onXfer(fn) {
    const p = xferQ.then(fn, fn);
    xferQ = p.catch(() => {});
    return p;
  }

  class Conn {
    constructor() { this.c = null; }
    async get() { if (this.c && !this.c.closed) return this.c; this.c = await open(); return this.c; }
    drop() { try { this.c && this.c.close(); } catch (e) {} this.c = null; }
  }

  function fileObj(f, dir) {
    return { name: f.name, dir: f.isDirectory, link: f.isSymbolicLink, size: f.size || 0, time: f.modifiedAt ? f.modifiedAt.getTime() : 0, path: join(dir, f.name) };
  }

  // ---------- Fortschritt ----------
  function makeProg(id, title, total, count) {
    const p = { id, title, total, count, done: 0, finished: 0, cur: '', last: 0 };
    p.add = (n, name) => { p.done += n; p.cur = name; p.emit(0, false); };
    p.emit = (retry, force) => {
      const now = Date.now();
      if (!force && !retry && now - p.last < 250) return;
      p.last = now;
      emit('progress', { id, name: p.cur, done: p.done, total, finished: p.finished, count, retry: retry || 0, index: Math.min(p.finished, Math.max(0, count - 1)) });
    };
    return p;
  }

  async function runAll(tasks, par, failed) {
    let next = 0, fatal = null;
    const n = Math.max(1, Math.min(par, tasks.length));
    const worker = async (wi) => {
      const c = new Conn();
      try {
        if (wi > 0) { try { await c.get(); } catch (e) { return; } }
        while (true) {
          if (cancel || fatal) return;
          const i = next++;
          if (i >= tasks.length) return;
          try { await tasks[i](c); }
          catch (e) {
            if (e instanceof Abort) return;
            if (e instanceof NoRetry) failed.push(e.message);
            else { fatal = fatal || e; return; }
          }
        }
      } finally { c.drop(); }
    };
    const ws = [];
    for (let w = 0; w < n; w++) ws.push(worker(w));
    await Promise.all(ws);
    if (cancel) throw new Abort();
    if (fatal) throw fatal;
  }

  // Datei herunterladen mit Fortsetzen
  async function downloadOne(c, remote, local, name, p) {
    let got = 0, tries = 0;
    await fsp.mkdir(path.dirname(local), { recursive: true });
    while (true) {
      try {
        const cl = await c.get();
        let last = 0;
        cl.trackProgress((info) => {
          const d = info.bytes - last; last = info.bytes;
          if (d > 0) { got += d; p.add(d, name); }
          if (cancel) cl.close();
        });
        try {
          await cl.downloadTo(local, remote, got);
        } finally { cl.trackProgress(); }
        if (cancel) throw new Abort();
        p.finished++;
        return;
      } catch (e) {
        if (cancel) throw new Abort();
        if (e instanceof NoRetry || e instanceof Abort) throw e;
        if (/^5\d\d/.test(String(e.code)) || /550|553|No such|not found/i.test(String(e.message))) throw new NoRetry(name + ': nicht lesbar (' + e.message + ')');
        c.drop();
        if (++tries > 6) throw e;
        p.emit(tries, true);
        await sleep(1500 * tries);
      }
    }
  }

  async function remoteSize(cl, remote) { try { return await cl.size(remote); } catch (e) { return -1; } }

  async function uploadOne(c, local, remote, name, p) {
    let sent = 0, tries = 0;
    while (true) {
      try {
        const cl = await c.get();
        if (sent > 0) { const s = await remoteSize(cl, remote); if (s >= 0 && s < sent) { p.done -= (sent - s); sent = s; } }
        let last = 0;
        cl.trackProgress((info) => {
          const d = info.bytes - last; last = info.bytes;
          if (d > 0) { sent += d; p.add(d, name); }
          if (cancel) cl.close();
        });
        try {
          if (sent > 0) await cl.appendFrom(fs.createReadStream(local, { start: sent }), remote);
          else await cl.uploadFrom(local, remote);
        } finally { cl.trackProgress(); }
        if (cancel) throw new Abort();
        p.finished++;
        return;
      } catch (e) {
        if (cancel) throw new Abort();
        if (e instanceof NoRetry || e instanceof Abort) throw e;
        if (e.code === 'ENOENT') throw new NoRetry(name + ': auf dem PC nicht lesbar');
        if (/^5\d\d/.test(String(e.code))) throw new NoRetry(name + ': Die PS5 nimmt die Datei nicht an (' + e.message + ')');
        c.drop();
        if (++tries > 6) throw e;
        p.emit(tries, true);
        await sleep(1500 * tries);
      }
    }
  }

  async function walk(cl, remote, sub, out, dirsOut) {
    if (cancel) throw new Abort();
    let list;
    try { list = await cl.list(remote); } catch (e) { return; }
    if (dirsOut) dirsOut.push(sub);
    const dirs = [];
    for (const f of list) {
      if (skipName(f.name)) continue;
      if (f.isDirectory) dirs.push([join(remote, f.name), sub ? sub + '/' + f.name : f.name]);
      else out.push({ remote: join(remote, f.name), sub, name: f.name, size: f.size || 0 });
    }
    for (const [r, s] of dirs) await walk(cl, r, s, out, dirsOut);
  }

  async function ensureRemoteDirs(cl, dir, made) {
    const parts = dir.split('/').filter(Boolean);
    let cur = '';
    for (const part of parts) {
      cur += '/' + part;
      if (made.has(cur)) continue;
      try { await cl.send('MKD ' + cur); } catch (e) { /* gibt es schon */ }
      made.add(cur);
    }
  }

  function localTarget(sub, name) {
    const dir = path.join(downloadsDir, 'Fox PS5', ...(sub ? sub.split('/') : []));
    return path.join(dir, safe(name));
  }

  async function walkLocal(dir, rel, out, dirs) {
    if (dirs) dirs.push(rel);
    for (const e of await fsp.readdir(dir, { withFileTypes: true })) {
      const full = path.join(dir, e.name);
      const r = rel ? rel + '/' + e.name : e.name;
      if (e.isDirectory()) await walkLocal(full, r, out, dirs);
      else if (e.isFile()) out.push({ full, rel: r, name: e.name, size: (await fsp.stat(full)).size, dirRel: rel });
    }
  }

  function result(count, bytes, failed, extra) { return Object.assign({ count, bytes, failed }, extra || {}); }

  function portOpen(host, port, ms) {
    return new Promise((resolve) => {
      const s = net.connect({ host, port });
      const done = (v) => { s.destroy(); resolve(v); };
      s.setTimeout(ms, () => done(false));
      s.once('connect', () => done(true));
      s.once('error', () => done(false));
    });
  }

  function sendFile(host, port, file) {
    return new Promise((resolve, reject) => {
      const s = net.connect({ host, port });
      let n = 0, ok = false;
      s.setTimeout(20000, () => { s.destroy(); reject(new Error('Zeitüberschreitung beim Senden')); });
      s.once('error', (e) => { if (!ok) reject(new Error('Port ' + port + ' ist zu. Läuft der Payload-Loader (elfldr / etaHEN) auf der PS5?')); });
      s.once('connect', () => {
        const rs = fs.createReadStream(file);
        rs.on('data', (d) => { n += d.length; });
        rs.on('end', () => { ok = true; s.end(); });
        rs.on('error', (e) => { s.destroy(); reject(e); });
        rs.pipe(s, { end: false });
      });
      s.once('close', () => { if (ok) { try { const t = new Date(); fs.utimesSync(file, t, t); } catch (e) {} resolve(n); } });
    });
  }

  // ---------- Links ----------
  const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Safari/537.36 FoxPS5';
  function nameFrom(disp, url) {
    if (disp) {
      let m = /filename\*=(?:UTF-8'')?"?([^";]+)/i.exec(disp);
      if (m) { try { return decodeURIComponent(m[1]); } catch (e) {} }
      m = /filename="?([^";]+)/i.exec(disp);
      if (m) return m[1].trim();
    }
    try { const n = decodeURIComponent(new URL(url).pathname.split('/').pop()); if (n) return n; } catch (e) {}
    return 'download.bin';
  }
  async function probeUrl(url) {
    if (!/^https?:\/\/.+/i.test(url)) throw new NoRetry('Das ist kein gültiger Link (muss mit http:// oder https:// beginnen).');
    let res;
    try { res = await fetch(url, { headers: { 'User-Agent': UA, Range: 'bytes=0-0', 'Accept-Encoding': 'identity' }, redirect: 'follow' }); }
    catch (e) { throw new NoRetry('Adresse nicht erreichbar. Ist der PC online? (' + ((e.cause && e.cause.code) || e.message) + ')'); }
    try {
      const code = res.status;
      if (code === 404) throw new NoRetry('Datei nicht gefunden (404).');
      if (code === 401 || code === 403) throw new NoRetry('Zugriff verweigert (' + code + '). Der Link ist evtl. abgelaufen oder braucht eine Anmeldung.');
      if (code >= 400) throw new NoRetry('Der Server meldet Fehler ' + code + '.');
      const type = res.headers.get('content-type') || '';
      const i = { url: res.url, type, html: /^text\/html/i.test(type), size: -1, ranges: false };
      const cr = res.headers.get('content-range');
      if (code === 206 && cr && cr.includes('/')) { i.ranges = true; i.size = parseInt(cr.split('/').pop(), 10) || -1; }
      else { i.size = parseInt(res.headers.get('content-length') || '-1', 10); i.ranges = /bytes/i.test(res.headers.get('accept-ranges') || ''); }
      i.name = safe(nameFrom(res.headers.get('content-disposition'), i.url));
      return i;
    } finally { try { await res.body?.cancel(); } catch (e) {} }
  }
  function makeLimiter(bps) {
    const t0 = Date.now(); let n = 0;
    return async (k) => { if (!bps) return; n += k; const should = n * 1000 / bps, el = Date.now() - t0; if (should > el) await sleep(should - el); };
  }
  async function fetchRange(url, a, b) {
    for (let tries = 0; ; tries++) {
      try {
        const res = await fetch(url, { headers: { 'User-Agent': UA, Range: 'bytes=' + a + '-' + b, 'Accept-Encoding': 'identity' } });
        if (res.status !== 206) { try { await res.body?.cancel(); } catch (e) {} throw new NoRetry('Der Server unterstützt keine Teilstücke mehr (' + res.status + ').'); }
        const buf = Buffer.from(await res.arrayBuffer());
        if (buf.length !== b - a + 1) throw new Error('Teilstück unvollständig');
        return buf;
      } catch (e) {
        if (e instanceof NoRetry || cancel) throw e;
        if (tries >= 4) throw e;
        await sleep(1000 * (tries + 1));
      }
    }
  }
  async function writeOut(w, buf, p, name, lim) {
    for (let off = 0; off < buf.length; off += 65536) {
      if (cancel) throw new Abort();
      const part = buf.subarray(off, Math.min(buf.length, off + 65536));
      if (!w.write(part)) await once(w, 'drain');
      p.add(part.length, name);
      await lim(part.length);
    }
  }
  async function pump(info, start, w, p, conns, lim) {
    if (info.ranges && info.size > 0 && conns > 1) {
      const chunk = conns > 8 ? 2 * 1048576 : 4 * 1048576;
      const win = [];
      let next = start;
      while (next < info.size || win.length) {
        while (next < info.size && win.length < conns + 2) {
          const a = next, b = Math.min(info.size, next + chunk) - 1;
          const pr = fetchRange(info.url, a, b); pr.catch(() => {});
          win.push(pr); next = b + 1;
        }
        await writeOut(w, await win.shift(), p, info.name, lim);
      }
    } else {
      const headers = { 'User-Agent': UA, 'Accept-Encoding': 'identity' };
      if (start > 0) headers.Range = 'bytes=' + start + '-';
      const res = await fetch(info.url, { headers });
      if (start > 0 && res.status !== 206) throw new NoRetry('Der Server kann nicht fortsetzen (' + res.status + ').');
      if (res.status >= 400) throw new NoRetry('Der Server meldet Fehler ' + res.status + '.');
      let got = 0;
      for await (const ch of res.body) { got += ch.length; await writeOut(w, Buffer.from(ch), p, info.name, lim); }
      if (info.size > 0 && start + got < info.size) throw new Error('Verbindung abgerissen (' + mb(start + got) + ' von ' + mb(info.size) + ')');
    }
  }

  const api = {
    async connect(o) {
      const host = String(o.host || '').trim();
      if (!host) throw new Error('Bitte die IP der PS5 eingeben.');
      try { main && main.close(); } catch (e) {}
      main = null;
      cfg = { host, port: o.port || 1337, user: (o.user || '').trim() || 'anonymous', pass: o.pass || 'fox@ps5' };
      return onMain(async (c) => {
        let pwd = '/';
        try { pwd = await c.pwd(); } catch (e) {}
        let system = '';
        try { system = (await c.send('SYST')).message.replace(/^215\s*/, ''); } catch (e) {}
        return { system, pwd };
      });
    },
    async disconnect() { try { main && main.close(); } catch (e) {} main = null; cfg = null; return {}; },
    async cancel() { cancel = true; return {}; },
    async cancelOp() { cancelOp = true; return {}; },
    async askNotify() { return {}; },
    async setShortcuts() { return {}; },
    async getShared() { return { files: [], action: null }; },

    list(o) {
      const p = o.path || '/';
      return onMain(async (c) => ({ path: p, items: (await c.list(p)).filter((f) => !skipName(f.name)).map((f) => fileObj(f, p)) }));
    },
    mkdir(o) { return onMain(async (c) => { await c.send('MKD ' + o.path); return {}; }); },
    rename(o) { return onMain(async (c) => { try { await c.rename(o.from, o.to); } catch (e) { throw new Error('Umbenennen/Verschieben fehlgeschlagen: ' + baseName(o.from) + ' (' + e.message + ')'); } return {}; }); },
    remove(o) {
      cancelOp = false;
      return onMain(async (c) => {
        if (!o.path || o.path === '/') throw new Error('Das Hauptverzeichnis kann nicht gelöscht werden.');
        const rm = async (p, dir) => {
          if (cancelOp) throw new Abort();
          if (!dir) { await c.remove(p); return; }
          for (const f of await c.list(p)) { if (!skipName(f.name)) await rm(join(p, f.name), f.isDirectory); }
          await c.send('RMD ' + p);
        };
        try { await rm(o.path, !!o.dir); } catch (e) { if (e instanceof Abort) throw e; throw new Error('Löschen fehlgeschlagen: ' + e.message); }
        return {};
      });
    },
    search(o) {
      cancelOp = false;
      const q = String(o.q || '').toLowerCase(), max = o.max || 300;
      return onMain(async (c) => {
        const hits = [], todo = [o.path || '/'];
        let dirs = 0, last = 0, cut = false;
        while (todo.length && !cancelOp) {
          const d = todo.shift(); dirs++;
          let list; try { list = await c.list(d); } catch (e) { continue; }
          for (const f of list) {
            if (skipName(f.name)) continue;
            if (f.name.toLowerCase().includes(q)) { hits.push(fileObj(f, d)); if (hits.length >= max) { cut = true; break; } }
            if (f.isDirectory) todo.push(join(d, f.name));
          }
          if (cut) break;
          if (Date.now() - last > 300) { last = Date.now(); emit('opProgress', { dirs, found: hits.length, cur: d }); }
        }
        return { items: hits, dirs, cut, stopped: cancelOp };
      });
    },
    du(o) {
      cancelOp = false;
      return onMain(async (c) => {
        let bytes = 0, files = 0, dirs = 0, last = 0;
        const todo = [o.path || '/'];
        while (todo.length) {
          if (cancelOp) throw new Abort();
          const d = todo.shift();
          let list; try { list = await c.list(d); } catch (e) { continue; }
          for (const f of list) {
            if (skipName(f.name)) continue;
            if (f.isDirectory) { dirs++; todo.push(join(d, f.name)); } else if (!f.isSymbolicLink || f.size) { files++; bytes += f.size || 0; }
          }
          if (Date.now() - last > 300) { last = Date.now(); emit('opProgress', { bytes, files, dirs }); }
        }
        return { bytes, files, dirs };
      });
    },
    readFile(o) {
      const max = o.max || 8 * 1048576;
      return onMain(async (c) => {
        const chunks = []; let size = 0;
        const w = new Writable({ write(ch, enc, cb) { size += ch.length; if (size > max) return cb(new NoRetry('Datei ist zu groß für die Vorschau.')); chunks.push(ch); cb(); } });
        await c.downloadTo(w, o.path);
        return { data: Buffer.concat(chunks).toString('base64'), size };
      });
    },
    writeFile(o) {
      return onMain(async (c) => { const b = Buffer.from(o.data || '', 'base64'); await c.uploadFrom(Readable.from([b]), o.path); return { size: b.length }; });
    },
    async saveLocal(o) {
      const file = localTarget(o.sub || '', o.name || 'datei.txt');
      await fsp.mkdir(path.dirname(file), { recursive: true });
      await fsp.writeFile(file, Buffer.from(o.data || '', 'base64'));
      return { where: file };
    },

    download(o) {
      cancel = false;
      return onXfer(async () => {
        const items = o.items || [], dest = o.dest || '';
        const walker = new Conn();
        const list = []; let firstDir = null;
        try {
          const cl = await walker.get();
          for (const it of items) {
            const name = baseName(it.path);
            if (it.dir || it.link) {
              const before = list.length, sub = dest || name;
              await walk(cl, it.path, sub, list, null);
              if (list.length === before && it.link && !it.dir) list.push({ remote: it.path, sub: dest, name, size: it.size || 0 });
              else if (!firstDir) firstDir = sub;
            } else list.push({ remote: it.path, sub: dest, name, size: it.size || 0 });
          }
        } finally { walker.drop(); }
        if (!list.length) throw new Error('Keine Dateien gefunden.');
        const total = list.reduce((s, e) => s + (e.size || 0), 0);
        const p = makeProg(o.id || 'dl', 'Lade von der PS5', total, list.length);
        const failed = [];
        await runAll(list.map((e) => async (c) => {
          const local = localTarget(e.sub, e.name);
          try { await downloadOne(c, e.remote, local, e.name, p); }
          catch (err) { try { await fsp.unlink(local); } catch (x) {} throw err; }
        }), list.length < 2 ? 1 : (o.par || 3), failed);
        p.emit(0, true);
        let where = path.join(downloadsDir, 'Fox PS5');
        if (dest) where = path.join(where, ...dest.split('/'));
        else if (items.length === 1 && firstDir) where = path.join(where, firstDir);
        if (!isVisible()) notify('Fertig geladen', (list.length - failed.length) + ' Dateien · ' + mb(p.done));
        return result(list.length - failed.length, p.done, failed, { where });
      });
    },

    async pickFiles(o) {
      const files = await dialogs.openFiles(o && o.multiple !== false);
      const out = [];
      for (const f of files) { const st = await fsp.stat(f); out.push({ uri: f, name: path.basename(f), size: st.size }); }
      return { files: out };
    },
    async pickFolder() {
      const dir = await dialogs.openFolder();
      if (!dir) return { files: [] };
      const name = path.basename(dir), out = [];
      await walkLocal(dir, '', out, null);
      return { name, files: out.map((f) => ({ uri: f.full, name: f.name, size: f.size, rel: f.dirRel ? name + '/' + f.dirRel : name })) };
    },

    upload(o) {
      cancel = false;
      return onXfer(async () => {
        const files = o.files || [], dir = o.dir || '/';
        const total = files.reduce((s, f) => s + (f.size || 0), 0);
        const p = makeProg(o.id || 'up', 'Lade auf die PS5', total, files.length);
        const mk = new Conn(), made = new Set();
        try {
          for (const f of files) if (f.rel) await ensureRemoteDirs(await mk.get(), join(dir, f.rel), made);
        } finally { mk.drop(); }
        const failed = [];
        await runAll(files.map((f) => async (c) => {
          const target = f.rel ? join(dir, f.rel) : dir;
          await uploadOne(c, f.uri, join(target, f.name), f.name, p);
        }), files.length < 2 ? 1 : (o.par || 3), failed);
        p.emit(0, true);
        if (!isVisible()) notify('Fertig hochgeladen', (files.length - failed.length) + ' Dateien · ' + mb(p.done));
        return result(files.length - failed.length, p.done, failed);
      });
    },

    copy(o) {
      cancel = false;
      return onXfer(async () => {
        const items = o.items || [], target = o.target || '/';
        const src = new Conn(), dst = new Conn();
        const tmp = await fsp.mkdtemp(path.join(os.tmpdir(), 'foxps5-'));
        try {
          const cl = await src.get();
          const list = [], dirs = [];
          for (const it of items) {
            const name = baseName(it.path);
            if (target === it.path || target.startsWith(it.path.replace(/\/+$/, '') + '/')) throw new Error('Ein Ordner kann nicht in sich selbst kopiert werden.');
            if (it.dir) await walk(cl, it.path, name, list, dirs);
            else list.push({ remote: it.path, sub: '', name, size: it.size || 0 });
          }
          const made = new Set(), dc = await dst.get();
          for (const d of dirs) await ensureRemoteDirs(dc, join(target, d), made);
          const total = list.reduce((s, e) => s + (e.size || 0), 0);
          const p = makeProg(o.id || 'cp', 'Kopiere auf der PS5', total * 2, list.length);
          const failed = [];
          let k = 0;
          for (const e of list) {
            if (cancel) throw new Abort();
            const t = path.join(tmp, 'f' + (k++));
            try {
              await downloadOne(src, e.remote, t, e.name, p);
              p.finished--;
              await uploadOne(dst, t, join(e.sub ? join(target, e.sub) : target, e.name), e.name, p);
            } catch (err) { if (err instanceof NoRetry) failed.push(err.message); else throw err; }
            finally { try { await fsp.unlink(t); } catch (x) {} }
          }
          p.emit(0, true);
          return result(list.length - failed.length, Math.round(p.done / 2), failed);
        } finally { src.drop(); dst.drop(); try { await fsp.rm(tmp, { recursive: true, force: true }); } catch (x) {} }
      });
    },

    async pickTree() {
      const dir = await dialogs.openFolder();
      return dir ? { uri: dir, name: path.basename(dir) } : {};
    },
    sync(o) {
      cancel = false;
      return onXfer(async () => {
        const root = o.tree, remote = o.remote || '/', down = o.mode !== 'up';
        if (!root || !fs.existsSync(root)) throw new Error('Der Ordner auf dem PC ist nicht mehr da. Bitte den Abgleich neu einrichten.');
        const lf = []; await walkLocal(root, '', lf, null);
        const lmap = new Map(lf.map((f) => [f.rel, f]));
        const rf = [], rd = [];
        const walker = new Conn();
        try {
          const cl = await walker.get();
          await walk(cl, remote, '', rf, rd);
          if (!down) {
            const have = new Set(rd), made = new Set();
            for (const f of lf) if (f.dirRel && !have.has(f.dirRel)) await ensureRemoteDirs(cl, join(remote, f.dirRel), made);
            if (!rd.length) await ensureRemoteDirs(cl, remote, made);
          }
        } finally { walker.drop(); }
        const tasks = []; let total = 0, skipped = 0;
        let p;
        if (down) {
          for (const e of rf) {
            const rel = e.sub ? e.sub + '/' + e.name : e.name;
            const have = lmap.get(rel);
            if (have && have.size === e.size) { skipped++; continue; }
            total += e.size;
            const local = path.join(root, ...rel.split('/'));
            tasks.push(async (c) => { try { await fsp.unlink(local); } catch (x) {} await downloadOne(c, e.remote, local, e.name, p); });
          }
        } else {
          const rs = new Map(rf.map((e) => [e.sub ? e.sub + '/' + e.name : e.name, e.size]));
          for (const f of lf) {
            if (rs.get(f.rel) === f.size) { skipped++; continue; }
            total += f.size;
            tasks.push(async (c) => uploadOne(c, f.full, join(remote, f.rel), f.name, p));
          }
        }
        p = makeProg(o.id || 'sync', 'Abgleich', total, tasks.length);
        const failed = [];
        await runAll(tasks, o.par || 3, failed);
        p.emit(0, true);
        if (!isVisible()) notify('Abgleich fertig', (tasks.length - failed.length) + ' übertragen, ' + skipped + ' unverändert');
        return result(tasks.length - failed.length, p.done, failed, { skipped });
      });
    },

    // ---------- Link aus dem Internet → PS5 (der PC leitet nur weiter) ----------
    async urlInfo(o) { const i = await probeUrl(String(o.url || '').trim()); return { url: i.url, name: i.name, size: i.size, ranges: i.ranges, html: i.html, type: i.type }; },
    urlToPs5(o) {
      cancel = false;
      return onXfer(async () => {
        const conns = Math.max(1, Math.min(16, o.conns || 8)), limit = (o.limit || 0) * 1048576;
        const info = await probeUrl(String(o.url || '').trim());
        if (info.html) throw new Error('Der Link führt zu einer Webseite, nicht zu einer Datei. Füge einen direkten Download-Link ein (er endet meist auf den Dateinamen).');
        if (o.name) info.name = safe(o.name);
        const remote = join(o.dir || '/', info.name);
        const p = makeProg(o.id || 'url', 'Link → PS5', Math.max(0, info.size), 1);
        const lim = makeLimiter(limit);
        const c = new Conn();
        let start = 0, tries = 0, ok = false;
        try {
          while (true) {
            let pt = null;
            try {
              const cl = await c.get();
              if (start > 0) {
                const sz = await remoteSize(cl, remote);
                if (sz >= 0 && sz <= start) { p.done += sz - start; start = sz; } else if (sz > start) { p.done = 0; start = 0; }
              }
              pt = new PassThrough({ highWaterMark: 4 * 1048576 });
              const up = start > 0 ? cl.appendFrom(pt, remote) : cl.uploadFrom(pt, remote);
              let ftpErr = null;
              up.catch((e) => { ftpErr = e; pt.destroy(e); });
              await pump(info, start, pt, p, conns, lim);
              pt.end();
              await up;
              if (ftpErr) throw ftpErr;
              break;
            } catch (e) {
              if (pt) pt.destroy();
              if (cancel) throw new Abort();
              if (e instanceof NoRetry || e instanceof Abort) throw e;
              c.drop();
              if (++tries > 8) throw e;
              p.emit(tries, true);
              await sleep(2000 * tries);
              if (info.ranges) { start = p.done; try { info.url = (await probeUrl(String(o.url || '').trim())).url; } catch (x) {} }
              else { p.done = 0; start = 0; }
            }
          }
          p.finished = 1; p.emit(0, true); ok = true;
          if (!isVisible()) notify('Fertig auf der PS5', info.name + ' · ' + mb(p.done));
          return result(1, p.done, [], { name: info.name, path: remote });
        } finally {
          if (!ok && cancel) { try { const cl = await c.get(); await cl.remove(remote); } catch (x) {} }
          c.drop();
        }
      });
    },
    // ---------- Payloads ----------
    async pickPayload() {
      const files = await dialogs.openFiles(true, [{ name: 'Payloads', extensions: ['elf', 'bin', 'self', 'so'] }, { name: 'Alle Dateien', extensions: ['*'] }]);
      const out = [];
      for (const f of files) { const to = path.join(payDir, safe(path.basename(f))); await fsp.copyFile(f, to); out.push({ name: path.basename(to), size: (await fsp.stat(to)).size }); }
      return { files: out };
    },
    async listPayloads() {
      const out = [];
      for (const n of await fsp.readdir(payDir)) { const st = await fsp.stat(path.join(payDir, n)); if (st.isFile()) out.push({ name: n, size: st.size, time: st.mtimeMs }); }
      out.sort((a, b) => b.time - a.time);
      return { files: out };
    },
    async deletePayload(o) { try { await fsp.unlink(path.join(payDir, safe(o.name))); } catch (e) {} return {}; },
    async sharedToPayload() { return {}; },
    async sendPayload(o) {
      const f = path.join(payDir, safe(o.name));
      if (!fs.existsSync(f)) throw new Error('Payload nicht gefunden.');
      return { bytes: await sendFile(String(o.host || '').trim(), o.port || 9021, f) };
    },

    async watchStart(o) {
      api.watchStop();
      const host = String(o.host || '').trim(), port = o.port || 9021, names = o.names || [], pause = o.pause || 5;
      if (!host || !names.length) throw new Error('IP und Payload-Kette nötig.');
      const id = ++watchId;
      let was = await portOpen(host, port, 1500);
      emit('watch', { type: 'state', text: was ? 'PS5 ist schon da – die Kette wird beim nächsten Start gesendet.' : 'Wartet auf die PS5 …', sent: 0 });
      const tick = async () => {
        if (id !== watchId) return;
        const now = await portOpen(host, port, 1500);
        if (now && !was) {
          await sleep(3000);
          let sent = 0, err = null;
          for (let i = 0; i < names.length && id === watchId; i++) {
            try { emit('watch', { type: 'sending', text: 'Sende ' + names[i] + ' …', sent }); await sendFile(host, port, path.join(payDir, safe(names[i]))); sent++; if (i < names.length - 1) await sleep(pause * 1000); }
            catch (e) { err = e.message; break; }
          }
          const text = err ? 'Gestoppt nach ' + sent + ': ' + err : sent + ' Payload' + (sent === 1 ? '' : 's') + ' an ' + host + ' gesendet';
          emit('watch', { type: err ? 'error' : 'sent', text, sent });
          notify('Autostart', text);
        }
        was = now;
        if (id === watchId) watchTimer = setTimeout(tick, 6000);
      };
      watchTimer = setTimeout(tick, 6000);
      return {};
    },
    watchStop() { watchId++; if (watchTimer) clearTimeout(watchTimer); watchTimer = null; return {}; },

    // ---------- klog ----------
    klogStart(o) {
      api.klogStop();
      const host = String(o.host || '').trim(), port = o.port || 9081;
      klogAlarm = !!o.alarm;
      return new Promise((resolve, reject) => {
        const s = net.connect({ host, port });
        klogSock = s;
        let started = false, buf = '', lines = [], last = 0, timer = null;
        const flush = () => { if (lines.length) { emit('klog', { lines }); lines = []; } };
        s.setTimeout(5000, () => { if (!started) { s.destroy(); reject(new Error('Port ' + port + ' ist zu. Läuft etaHEN mit Klog-Server?')); } });
        s.once('connect', () => { started = true; s.setTimeout(0); timer = setInterval(flush, 300); resolve({}); });
        s.on('data', (d) => {
          buf += d.toString('utf8');
          let k;
          while ((k = buf.indexOf('\n')) >= 0) {
            const line = buf.slice(0, k).replace(/\r$/, ''); buf = buf.slice(k + 1);
            lines.push(line);
            if (klogAlarm && BAD.test(line) && Date.now() - lastAlarm > 20000) {
              lastAlarm = Date.now(); emit('klogAlarm', { line });
              if (!isVisible()) notify('Fehler im PS5-Protokoll', line.slice(0, 300));
            }
          }
          if (lines.length > 200) flush();
        });
        s.once('error', (e) => { if (!started) reject(new Error('Port ' + port + ' ist zu. Läuft etaHEN mit Klog-Server?')); });
        s.once('close', () => {
          if (timer) clearInterval(timer);
          flush();
          if (klogSock === s) { klogSock = null; if (started) emit('klogState', { on: false, error: 'Die PS5 hat die Verbindung beendet.' }); }
        });
      });
    },
    klogStop() { const s = klogSock; klogSock = null; if (s) s.destroy(); return {}; },
    klogSetAlarm(o) { klogAlarm = !!o.alarm; return {}; },

    // ---------- Suche im Netzwerk ----------
    async scan(o) {
      const ports = (o.ports && o.ports.length) ? o.ports : [1337, 2121, 9021];
      const mine = [];
      for (const list of Object.values(os.networkInterfaces())) for (const a of list || []) if (a.family === 'IPv4' && !a.internal) mine.push(a.address);
      const me = mine.find((a) => /^(192\.168|10\.|172\.(1[6-9]|2\d|3[01]))/.test(a)) || mine[0];
      if (!me) throw new Error('Keine Netzwerk-Adresse gefunden. Ist der PC im Netzwerk?');
      const pre = me.slice(0, me.lastIndexOf('.') + 1);
      const hosts = []; for (let i = 1; i < 255; i++) if (pre + i !== me) hosts.push(pre + i);
      const found = [];
      let idx = 0;
      const worker = async () => {
        while (idx < hosts.length) {
          const h = hosts[idx++], open = [];
          for (const p of ports) if (await portOpen(h, p, 400)) open.push(p);
          if (open.length) found.push({ host: h, ports: open });
        }
      };
      await Promise.all(Array.from({ length: 48 }, worker));
      return { me, found };
    },
    async probe(o) {
      const open = [];
      for (const p of o.ports || []) if (await portOpen(String(o.host || '').trim(), p, 1200)) open.push(p);
      return { open };
    },
  };
  return api;
}

module.exports = { createBackend };
