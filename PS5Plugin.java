package de.foxps5.app;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import androidx.activity.result.ActivityResult;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPFile;
import org.apache.commons.net.ftp.FTPReply;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

// Fox PS5: FTP-Verbindung zur PS5 (etaHEN / ftpsrv), Dateien hin und her, Payloads senden, PS5 im WLAN suchen.
@CapacitorPlugin(name = "PS5")
public class PS5Plugin extends Plugin {

    private final ExecutorService ftpExec = Executors.newSingleThreadExecutor();
    private final ExecutorService misc = Executors.newCachedThreadPool();
    private FTPClient ftp;
    private String cHost, cUser = "anonymous", cPass = "fox@ps5";
    private int cPort = 1337;
    private volatile boolean cancel;

    private interface Job { JSObject run() throws Exception; }

    // ---------- Grundlagen ----------
    private FTPClient open() throws IOException {
        if (cHost == null) throw new IOException("Nicht verbunden. Gib zuerst die IP der PS5 ein.");
        FTPClient f = new FTPClient();
        f.setControlEncoding("UTF-8");
        f.setConnectTimeout(6000);
        f.setDefaultTimeout(20000);
        f.setDataTimeout(30000);
        try {
            f.connect(cHost, cPort);
        } catch (IOException e) {
            throw new IOException("Keine Verbindung zu " + cHost + ":" + cPort + ". Läuft der FTP-Server auf der PS5 und ist das Handy im selben WLAN?");
        }
        if (!FTPReply.isPositiveCompletion(f.getReplyCode())) {
            String r = f.getReplyString();
            try { f.disconnect(); } catch (IOException ignored) { }
            throw new IOException("Die PS5 lehnt ab: " + r);
        }
        if (!f.login(cUser, cPass)) {
            String r = f.getReplyString();
            try { f.disconnect(); } catch (IOException ignored) { }
            throw new IOException("Anmeldung abgelehnt: " + r);
        }
        f.enterLocalPassiveMode();
        f.setFileType(FTP.BINARY_FILE_TYPE);
        f.setBufferSize(256 * 1024);
        return f;
    }

    private FTPClient client() throws IOException {
        if (ftp != null && ftp.isConnected()) {
            try {
                if (ftp.sendNoOp()) return ftp;
            } catch (IOException ignored) { }
            drop();
        }
        ftp = open();
        return ftp;
    }

    private void drop() {
        FTPClient f = ftp;
        ftp = null;
        if (f != null) {
            try { f.disconnect(); } catch (Exception ignored) { }
        }
    }

    private void ftpRun(final PluginCall call, final Job job) {
        ftpExec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    call.resolve(job.run());
                } catch (Exception e) {
                    if (!(e instanceof Abort)) {
                        // Verbindung tot? einmal neu versuchen
                        drop();
                        if (e instanceof java.net.SocketException || e instanceof org.apache.commons.net.ftp.FTPConnectionClosedException) {
                            try {
                                call.resolve(job.run());
                                return;
                            } catch (Exception e2) {
                                e = e2;
                            }
                        }
                    } else {
                        drop();
                    }
                    call.reject(msg(e));
                }
            }
        });
    }

    private static class Abort extends IOException {
        Abort() { super("Abgebrochen"); }
    }

    private static String msg(Exception e) {
        String m = e.getMessage();
        if (m == null || m.isEmpty()) m = e.getClass().getSimpleName();
        if (e instanceof java.net.SocketTimeoutException) m = "Die PS5 antwortet nicht (Zeitüberschreitung).";
        return m;
    }

    private static String join(String dir, String name) {
        if (dir == null || dir.isEmpty()) dir = "/";
        return dir.endsWith("/") ? dir + name : dir + "/" + name;
    }

    private void progress(String id, String name, long done, long total, int index, int count) {
        JSObject o = new JSObject();
        o.put("id", id);
        o.put("name", name);
        o.put("done", done);
        o.put("total", total);
        o.put("index", index);
        o.put("count", count);
        notifyListeners("progress", o);
    }

    // ---------- Verbindung ----------
    @PluginMethod
    public void connect(final PluginCall call) {
        final String host = call.getString("host", "").trim();
        if (host.isEmpty()) {
            call.reject("Bitte die IP der PS5 eingeben.");
            return;
        }
        ftpExec.execute(new Runnable() {
            @Override
            public void run() {
                drop();
                cHost = host;
                cPort = call.getInt("port", 1337);
                String u = call.getString("user", "");
                cUser = (u == null || u.trim().isEmpty()) ? "anonymous" : u.trim();
                String p = call.getString("pass", "");
                cPass = (p == null || p.isEmpty()) ? "fox@ps5" : p;
                try {
                    FTPClient f = client();
                    JSObject o = new JSObject();
                    String sys = "";
                    try { sys = f.getSystemType(); } catch (Exception ignored) { }
                    o.put("system", sys);
                    o.put("welcome", f.getReplyString() == null ? "" : f.getReplyString().trim());
                    String pwd = "/";
                    try { String w = f.printWorkingDirectory(); if (w != null) pwd = w; } catch (Exception ignored) { }
                    o.put("pwd", pwd);
                    call.resolve(o);
                } catch (Exception e) {
                    drop();
                    call.reject(msg(e));
                }
            }
        });
    }

    @PluginMethod
    public void disconnect(final PluginCall call) {
        ftpExec.execute(new Runnable() {
            @Override
            public void run() {
                FTPClient f = ftp;
                if (f != null) {
                    try { f.logout(); } catch (Exception ignored) { }
                }
                drop();
                cHost = null;
                call.resolve();
            }
        });
    }

    @PluginMethod
    public void cancel(PluginCall call) {
        cancel = true;
        call.resolve();
    }

    // ---------- Dateien ----------
    private JSArray listDir(FTPClient f, String path) throws IOException {
        if (!f.changeWorkingDirectory(path)) throw new IOException("Ordner nicht gefunden: " + path);
        FTPFile[] files = f.listFiles();
        JSArray arr = new JSArray();
        if (files == null) return arr;
        for (FTPFile x : files) {
            if (x == null) continue;
            String n = x.getName();
            if (n == null || n.equals(".") || n.equals("..")) continue;
            JSObject o = new JSObject();
            o.put("name", n);
            o.put("dir", x.isDirectory());
            o.put("link", x.isSymbolicLink());
            o.put("size", x.getSize());
            o.put("time", x.getTimestamp() != null ? x.getTimestamp().getTimeInMillis() : 0);
            arr.put(o);
        }
        return arr;
    }

    @PluginMethod
    public void list(final PluginCall call) {
        final String path = call.getString("path", "/");
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                JSObject o = new JSObject();
                o.put("items", listDir(client(), path));
                o.put("path", path);
                return o;
            }
        });
    }

    @PluginMethod
    public void mkdir(final PluginCall call) {
        final String path = call.getString("path", "");
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                FTPClient f = client();
                if (!f.makeDirectory(path)) throw new IOException("Ordner konnte nicht angelegt werden: " + f.getReplyString());
                return new JSObject();
            }
        });
    }

    @PluginMethod
    public void rename(final PluginCall call) {
        final String from = call.getString("from", ""), to = call.getString("to", "");
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                FTPClient f = client();
                if (!f.rename(from, to)) throw new IOException("Umbenennen fehlgeschlagen: " + f.getReplyString());
                return new JSObject();
            }
        });
    }

    private void removeRec(FTPClient f, String path, boolean dir) throws IOException {
        if (cancel) throw new Abort();
        if (!dir) {
            if (!f.deleteFile(path)) throw new IOException("Löschen fehlgeschlagen: " + path + " (" + f.getReplyString().trim() + ")");
            return;
        }
        if (f.changeWorkingDirectory(path)) {
            FTPFile[] files = f.listFiles();
            if (files != null) {
                for (FTPFile x : files) {
                    if (x == null) continue;
                    String n = x.getName();
                    if (n == null || n.equals(".") || n.equals("..")) continue;
                    removeRec(f, join(path, n), x.isDirectory());
                }
            }
            f.changeWorkingDirectory("/");
        }
        if (!f.removeDirectory(path)) throw new IOException("Ordner nicht löschbar: " + path + " (" + f.getReplyString().trim() + ")");
    }

    @PluginMethod
    public void remove(final PluginCall call) {
        final String path = call.getString("path", "");
        final boolean dir = Boolean.TRUE.equals(call.getBoolean("dir", false));
        cancel = false;
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                if (path.isEmpty() || path.equals("/")) throw new IOException("Das Hauptverzeichnis kann nicht gelöscht werden.");
                removeRec(client(), path, dir);
                return new JSObject();
            }
        });
    }

    // ---------- Herunterladen (PS5 -> Handy, Ordner Download/Fox PS5) ----------
    private static class Out {
        OutputStream os;
        Uri uri;
        File file;
        String where;
    }

    private Out openOut(String sub, String name) throws IOException {
        Context ctx = getContext();
        Out o = new Out();
        String rel = "Fox PS5" + (sub == null || sub.isEmpty() ? "" : "/" + sub);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + rel);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri u = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (u == null) throw new IOException("Datei konnte auf dem Handy nicht angelegt werden.");
            o.uri = u;
            o.os = ctx.getContentResolver().openOutputStream(u);
        } else {
            File d = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), rel);
            if (!d.exists() && !d.mkdirs()) d = new File(ctx.getExternalFilesDir(null), rel);
            d.mkdirs();
            o.file = new File(d, name);
            o.os = new FileOutputStream(o.file);
        }
        o.where = "Download/" + rel;
        return o;
    }

    private void finishOut(Out o, boolean ok) {
        try { if (o.os != null) o.os.close(); } catch (Exception ignored) { }
        Context ctx = getContext();
        if (o.uri != null) {
            if (ok) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.IS_PENDING, 0);
                ctx.getContentResolver().update(o.uri, v, null, null);
            } else {
                try { ctx.getContentResolver().delete(o.uri, null, null); } catch (Exception ignored) { }
            }
        } else if (o.file != null && !ok) {
            o.file.delete();
        }
    }

    private static class Entry {
        String remote, sub, name;
        long size;
        Entry(String r, String s, String n, long z) { remote = r; sub = s; name = n; size = z; }
    }

    private void walk(FTPClient f, String remote, String sub, List<Entry> out) throws IOException {
        if (cancel) throw new Abort();
        if (!f.changeWorkingDirectory(remote)) return;
        FTPFile[] files = f.listFiles();
        if (files == null) return;
        for (FTPFile x : files) {
            if (x == null) continue;
            String n = x.getName();
            if (n == null || n.equals(".") || n.equals("..")) continue;
            if (x.isDirectory()) walk(f, join(remote, n), sub + "/" + n, out);
            else out.add(new Entry(join(remote, n), sub, n, x.getSize()));
        }
    }

    @PluginMethod
    public void download(final PluginCall call) {
        final String path = call.getString("path", "");
        final boolean dir = Boolean.TRUE.equals(call.getBoolean("dir", false));
        final String id = call.getString("id", "dl");
        cancel = false;
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                FTPClient f = client();
                String base = path.replaceAll("/+$", "");
                String name = base.substring(base.lastIndexOf('/') + 1);
                List<Entry> list = new ArrayList<>();
                if (dir) walk(f, path, name, list);
                else list.add(new Entry(path, "", name, call.getLong("size", 0L)));
                long total = 0;
                for (Entry e : list) total += Math.max(0, e.size);
                long done = 0;
                String where = "Download/Fox PS5";
                byte[] buf = new byte[256 * 1024];
                for (int i = 0; i < list.size(); i++) {
                    Entry e = list.get(i);
                    Out o = openOut(e.sub, e.name);
                    where = o.where;
                    boolean ok = false;
                    InputStream in = null;
                    try {
                        in = f.retrieveFileStream(e.remote);
                        if (in == null) throw new IOException("Datei nicht lesbar: " + e.name + " (" + f.getReplyString().trim() + ")");
                        long last = 0;
                        int r;
                        while ((r = in.read(buf)) != -1) {
                            if (cancel) throw new Abort();
                            o.os.write(buf, 0, r);
                            done += r;
                            long now = System.currentTimeMillis();
                            if (now - last > 250) {
                                last = now;
                                progress(id, e.name, done, total, i, list.size());
                            }
                        }
                        in.close();
                        in = null;
                        if (!f.completePendingCommand()) throw new IOException("Übertragung unvollständig: " + e.name);
                        ok = true;
                    } finally {
                        if (in != null) { try { in.close(); } catch (Exception ignored) { } }
                        finishOut(o, ok);
                    }
                }
                progress(id, name, done, total, list.size(), list.size());
                JSObject r = new JSObject();
                r.put("count", list.size());
                r.put("bytes", done);
                r.put("where", dir ? "Download/Fox PS5/" + name : where);
                return r;
            }
        });
    }

    // ---------- Hochladen (Handy -> PS5) ----------
    @PluginMethod
    public void pickFiles(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, Boolean.TRUE.equals(call.getBoolean("multiple", true)));
        startActivityForResult(call, i, "pickResult");
    }

    private JSObject describe(Uri u) {
        JSObject o = new JSObject();
        o.put("uri", u.toString());
        String name = "datei";
        long size = 0;
        Cursor c = null;
        try {
            c = getContext().getContentResolver().query(u, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME), si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0 && c.getString(ni) != null) name = c.getString(ni);
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        o.put("name", name);
        o.put("size", size);
        return o;
    }

    @ActivityCallback
    private void pickResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        JSArray arr = new JSArray();
        Intent data = result.getData();
        if (result.getResultCode() == Activity.RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) arr.put(describe(data.getClipData().getItemAt(i).getUri()));
            } else if (data.getData() != null) {
                arr.put(describe(data.getData()));
            }
        }
        JSObject o = new JSObject();
        o.put("files", arr);
        call.resolve(o);
    }

    @PluginMethod
    public void upload(final PluginCall call) {
        final String dir = call.getString("dir", "/");
        final String id = call.getString("id", "up");
        final JSArray files = call.getArray("files", new JSArray());
        cancel = false;
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                FTPClient f = client();
                ContentResolver cr = getContext().getContentResolver();
                long total = 0, done = 0;
                for (int i = 0; i < files.length(); i++) total += Math.max(0, files.getJSONObject(i).optLong("size", 0));
                byte[] buf = new byte[256 * 1024];
                for (int i = 0; i < files.length(); i++) {
                    JSONObject fo = files.getJSONObject(i);
                    String name = fo.optString("name", "datei");
                    InputStream in = cr.openInputStream(Uri.parse(fo.getString("uri")));
                    if (in == null) throw new IOException("Datei auf dem Handy nicht lesbar: " + name);
                    OutputStream out = null;
                    boolean ok = false;
                    try {
                        out = f.storeFileStream(join(dir, name));
                        if (out == null) throw new IOException("Die PS5 nimmt die Datei nicht an: " + name + " (" + f.getReplyString().trim() + ")");
                        long last = 0;
                        int r;
                        while ((r = in.read(buf)) != -1) {
                            if (cancel) throw new Abort();
                            out.write(buf, 0, r);
                            done += r;
                            long now = System.currentTimeMillis();
                            if (now - last > 250) {
                                last = now;
                                progress(id, name, done, total, i, files.length());
                            }
                        }
                        out.close();
                        out = null;
                        if (!f.completePendingCommand()) throw new IOException("Übertragung unvollständig: " + name);
                        ok = true;
                    } finally {
                        try { in.close(); } catch (Exception ignored) { }
                        if (out != null) { try { out.close(); } catch (Exception ignored) { } }
                        if (!ok && !cancel) { /* Fehler wird oben gemeldet */ }
                    }
                }
                progress(id, "", done, total, files.length(), files.length());
                JSObject o = new JSObject();
                o.put("count", files.length());
                o.put("bytes", done);
                return o;
            }
        });
    }

    // ---------- Payloads (.elf / .bin an den Loader der PS5 schicken) ----------
    private File payDir() {
        File d = new File(getContext().getFilesDir(), "payloads");
        d.mkdirs();
        return d;
    }

    private static String safe(String n) {
        String s = n == null ? "payload.elf" : n.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return s.isEmpty() ? "payload.elf" : s;
    }

    @PluginMethod
    public void pickPayload(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(call, i, "payloadResult");
    }

    @ActivityCallback
    private void payloadResult(final PluginCall call, ActivityResult result) {
        if (call == null) return;
        final List<Uri> uris = new ArrayList<>();
        Intent data = result.getData();
        if (result.getResultCode() == Activity.RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
            } else if (data.getData() != null) uris.add(data.getData());
        }
        misc.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSArray arr = new JSArray();
                    for (Uri u : uris) {
                        JSObject d = describe(u);
                        String name = safe(d.getString("name"));
                        File to = new File(payDir(), name);
                        InputStream in = getContext().getContentResolver().openInputStream(u);
                        if (in == null) continue;
                        OutputStream out = new FileOutputStream(to);
                        byte[] b = new byte[65536];
                        int r;
                        while ((r = in.read(b)) != -1) out.write(b, 0, r);
                        out.close();
                        in.close();
                        JSObject o = new JSObject();
                        o.put("name", name);
                        o.put("size", to.length());
                        arr.put(o);
                    }
                    JSObject o = new JSObject();
                    o.put("files", arr);
                    call.resolve(o);
                } catch (Exception e) {
                    call.reject("Payload konnte nicht übernommen werden: " + msg(e));
                }
            }
        });
    }

    @PluginMethod
    public void listPayloads(PluginCall call) {
        JSArray arr = new JSArray();
        File[] fs = payDir().listFiles();
        if (fs != null) {
            List<File> l = new ArrayList<>();
            Collections.addAll(l, fs);
            Collections.sort(l, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (File f : l) {
                JSObject o = new JSObject();
                o.put("name", f.getName());
                o.put("size", f.length());
                o.put("time", f.lastModified());
                arr.put(o);
            }
        }
        JSObject o = new JSObject();
        o.put("files", arr);
        call.resolve(o);
    }

    @PluginMethod
    public void deletePayload(PluginCall call) {
        File f = new File(payDir(), safe(call.getString("name", "")));
        f.delete();
        call.resolve();
    }

    @PluginMethod
    public void sendPayload(final PluginCall call) {
        final String host = call.getString("host", "").trim();
        final int port = call.getInt("port", 9021);
        final File f = new File(payDir(), safe(call.getString("name", "")));
        if (host.isEmpty()) { call.reject("Bitte die IP der PS5 eingeben."); return; }
        if (!f.exists()) { call.reject("Payload nicht gefunden."); return; }
        misc.execute(new Runnable() {
            @Override
            public void run() {
                Socket s = new Socket();
                try {
                    try {
                        s.connect(new InetSocketAddress(host, port), 5000);
                    } catch (IOException e) {
                        throw new IOException("Port " + port + " ist zu. Läuft der Payload-Loader (elfldr / etaHEN) auf der PS5?");
                    }
                    s.setSoTimeout(20000);
                    OutputStream out = s.getOutputStream();
                    InputStream in = new FileInputStream(f);
                    byte[] b = new byte[65536];
                    int r;
                    long n = 0;
                    while ((r = in.read(b)) != -1) { out.write(b, 0, r); n += r; }
                    in.close();
                    out.flush();
                    try { s.shutdownOutput(); } catch (Exception ignored) { }
                    f.setLastModified(System.currentTimeMillis());
                    JSObject o = new JSObject();
                    o.put("bytes", n);
                    call.resolve(o);
                } catch (Exception e) {
                    call.reject(msg(e));
                } finally {
                    try { s.close(); } catch (Exception ignored) { }
                }
            }
        });
    }

    // ---------- PS5 im WLAN suchen ----------
    private String myIp() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && Build.VERSION.SDK_INT >= 23) {
                Network n = cm.getActiveNetwork();
                LinkProperties lp = n != null ? cm.getLinkProperties(n) : null;
                if (lp != null) {
                    for (LinkAddress la : lp.getLinkAddresses()) {
                        InetAddress a = la.getAddress();
                        if (a instanceof Inet4Address && !a.isLoopbackAddress()) return a.getHostAddress();
                    }
                }
            }
            java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<InetAddress> ad = ni.getInetAddresses();
                while (ad.hasMoreElements()) {
                    InetAddress a = ad.nextElement();
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static boolean portOpen(String host, int port, int ms) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), ms);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    @PluginMethod
    public void scan(final PluginCall call) {
        final JSArray portsA = call.getArray("ports", new JSArray());
        misc.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final String me = myIp();
                    if (me == null) { call.reject("Keine WLAN-Adresse gefunden. Ist das Handy im WLAN?"); return; }
                    final List<Integer> ports = new ArrayList<>();
                    for (int i = 0; i < portsA.length(); i++) ports.add(portsA.getInt(i));
                    if (ports.isEmpty()) { ports.add(1337); ports.add(2121); ports.add(9021); }
                    final String pre = me.substring(0, me.lastIndexOf('.') + 1);
                    final List<JSObject> found = Collections.synchronizedList(new ArrayList<JSObject>());
                    ExecutorService pool = Executors.newFixedThreadPool(48);
                    for (int i = 1; i < 255; i++) {
                        final String h = pre + i;
                        if (h.equals(me)) continue;
                        pool.execute(new Runnable() {
                            @Override
                            public void run() {
                                JSONArray open = new JSONArray();
                                for (int p : ports) if (portOpen(h, p, 400)) open.put(p);
                                if (open.length() > 0) {
                                    JSObject o = new JSObject();
                                    o.put("host", h);
                                    o.put("ports", open);
                                    found.add(o);
                                }
                            }
                        });
                    }
                    pool.shutdown();
                    pool.awaitTermination(40, TimeUnit.SECONDS);
                    JSArray arr = new JSArray();
                    for (JSObject o : found) arr.put(o);
                    JSObject r = new JSObject();
                    r.put("me", me);
                    r.put("found", arr);
                    call.resolve(r);
                } catch (Exception e) {
                    call.reject(msg(e));
                }
            }
        });
    }

    @PluginMethod
    public void probe(final PluginCall call) {
        final String host = call.getString("host", "").trim();
        final JSArray portsA = call.getArray("ports", new JSArray());
        misc.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONArray open = new JSONArray();
                    for (int i = 0; i < portsA.length(); i++) {
                        int p = portsA.getInt(i);
                        if (portOpen(host, p, 1200)) open.put(p);
                    }
                    JSObject o = new JSObject();
                    o.put("open", open);
                    call.resolve(o);
                } catch (Exception e) {
                    call.reject(msg(e));
                }
            }
        });
    }
}
