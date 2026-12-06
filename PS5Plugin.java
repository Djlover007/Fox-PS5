package de.foxps5.app;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Parcelable;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;

import androidx.activity.result.ActivityResult;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.documentfile.provider.DocumentFile;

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

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

// Fox PS5: FTP zur PS5 (etaHEN / ftpsrv), Uebertragung im Hintergrund mit Fortsetzen,
// Payloads senden, PS5 im WLAN suchen, Systemprotokoll (klog) mitlesen, Dateien per "Teilen" annehmen.
@CapacitorPlugin(name = "PS5")
public class PS5Plugin extends Plugin {

    static volatile boolean cancel;

    private final ExecutorService ftpExec = Executors.newSingleThreadExecutor();
    private final ExecutorService misc = Executors.newCachedThreadPool();
    private FTPClient ftp;
    private String cHost, cUser = "anonymous", cPass = "fox@ps5";
    private int cPort = 1337;
    private volatile boolean visible = true;
    private JSArray pendingShared;

    private volatile Socket klogSock;

    private interface Job { JSObject run() throws Exception; }

    private static class Abort extends IOException { Abort() { super("Abgebrochen"); } }
    private static class NoRetry extends IOException { NoRetry(String m) { super(m); } }

    // ---------- Lebenszyklus ----------
    @Override
    public void load() {
        try {
            Intent i = getActivity().getIntent();
            JSArray a = takeIntent(i);
            if (a != null && a.length() > 0) pendingShared = a;
        } catch (Exception ignored) { }
    }

    @Override
    protected void handleOnNewIntent(Intent intent) {
        super.handleOnNewIntent(intent);
        JSArray a = takeIntent(intent);
        if (a != null && a.length() > 0) {
            JSObject o = new JSObject();
            o.put("files", a);
            notifyListeners("shared", o, true);
        }
    }

    @Override
    protected void handleOnPause() { super.handleOnPause(); visible = false; }

    @Override
    protected void handleOnResume() { super.handleOnResume(); visible = true; }

    // ---------- FTP-Grundlagen ----------
    private FTPClient open() throws IOException {
        if (cHost == null) throw new NoRetry("Nicht verbunden. Gib zuerst die IP der PS5 ein.");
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
            throw new NoRetry("Die PS5 lehnt ab: " + r);
        }
        if (!f.login(cUser, cPass)) {
            String r = f.getReplyString();
            try { f.disconnect(); } catch (IOException ignored) { }
            throw new NoRetry("Anmeldung abgelehnt: " + r);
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

    private static boolean netError(Exception e) {
        return e instanceof java.net.SocketException || e instanceof java.net.SocketTimeoutException
                || e instanceof org.apache.commons.net.ftp.FTPConnectionClosedException
                || e instanceof java.io.EOFException;
    }

    private void ftpRun(final PluginCall call, final Job job) {
        ftpExec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    call.resolve(job.run());
                } catch (Exception e) {
                    drop();
                    if (!(e instanceof Abort) && netError(e)) {
                        try {
                            call.resolve(job.run());
                            return;
                        } catch (Exception e2) {
                            e = e2;
                            drop();
                        }
                    }
                    call.reject(msg(e));
                }
            }
        });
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

    private static String reply(FTPClient f) {
        String r = f.getReplyString();
        return r == null ? "" : r.trim();
    }

    private void sleepCancel(long ms) throws Abort {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (cancel) throw new Abort();
            try { Thread.sleep(200); } catch (InterruptedException e) { throw new Abort(); }
        }
    }

    // ---------- Fortschritt (App + Benachrichtigung) ----------
    private long lastNote;
    private String noteTitle = "";

    private void progress(String id, String name, long done, long total, int index, int count, int retry) {
        JSObject o = new JSObject();
        o.put("id", id);
        o.put("name", name);
        o.put("done", done);
        o.put("total", total);
        o.put("index", index);
        o.put("count", count);
        o.put("retry", retry);
        notifyListeners("progress", o);
        long now = System.currentTimeMillis();
        if (now - lastNote > 1000 || retry > 0) {
            lastNote = now;
            int pct = total > 0 ? (int) Math.min(100, done * 100 / total) : -1;
            String t = retry > 0 ? "Verbindung weg – neuer Versuch " + retry + "/6 …"
                    : mb(done) + (total > 0 ? " von " + mb(total) : "") + (count > 1 ? " · Datei " + Math.min(index + 1, count) + "/" + count : "");
            TransferService.update(getContext(), noteTitle + (name == null || name.isEmpty() ? "" : ": " + name), t, pct);
        }
    }

    private static String mb(long b) {
        if (b < 1048576) return Math.max(1, b / 1024) + " KB";
        if (b < 1073741824L) return String.format(java.util.Locale.GERMANY, "%.1f MB", b / 1048576.0);
        return String.format(java.util.Locale.GERMANY, "%.2f GB", b / 1073741824.0);
    }

    private void fgStart(String title) {
        noteTitle = title;
        lastNote = 0;
        TransferService.start(getContext(), title);
    }

    private void fgStop(String doneTitle, String doneText) {
        TransferService.stop(getContext());
        if (!visible && doneTitle != null) TransferService.done(getContext(), doneTitle, doneText);
    }

    @PluginMethod
    public void askNotify(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(getContext(), Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            try { ActivityCompat.requestPermissions(getActivity(), new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7711); } catch (Exception ignored) { }
        }
        call.resolve();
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

    // ---------- Ordner und Dateien ----------
    private JSArray listDir(FTPClient f, String path) throws IOException {
        if (!f.changeWorkingDirectory(path)) throw new NoRetry("Ordner nicht gefunden: " + path);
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
                if (!f.makeDirectory(path)) throw new NoRetry("Ordner konnte nicht angelegt werden: " + reply(f));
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
                if (!f.rename(from, to)) throw new NoRetry("Umbenennen fehlgeschlagen: " + reply(f));
                return new JSObject();
            }
        });
    }

    private void removeRec(FTPClient f, String path, boolean dir) throws IOException {
        if (cancel) throw new Abort();
        if (!dir) {
            if (!f.deleteFile(path)) throw new NoRetry("Löschen fehlgeschlagen: " + path + " (" + reply(f) + ")");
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
        if (!f.removeDirectory(path)) throw new NoRetry("Ordner nicht löschbar: " + path + " (" + reply(f) + ")");
    }

    @PluginMethod
    public void remove(final PluginCall call) {
        final String path = call.getString("path", "");
        final boolean dir = Boolean.TRUE.equals(call.getBoolean("dir", false));
        cancel = false;
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                if (path.isEmpty() || path.equals("/")) throw new NoRetry("Das Hauptverzeichnis kann nicht gelöscht werden.");
                removeRec(client(), path, dir);
                return new JSObject();
            }
        });
    }

    // Kleine Datei ganz lesen (Text-Editor, Bildvorschau)
    @PluginMethod
    public void readFile(final PluginCall call) {
        final String path = call.getString("path", "");
        final int max = call.getInt("max", 8 * 1024 * 1024);
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                FTPClient f = client();
                InputStream in = f.retrieveFileStream(path);
                if (in == null) throw new NoRetry("Datei nicht lesbar (" + reply(f) + ")");
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[65536];
                int r;
                while ((r = in.read(b)) != -1) {
                    bo.write(b, 0, r);
                    if (bo.size() > max) {
                        drop();
                        throw new NoRetry("Datei ist zu groß für die Vorschau.");
                    }
                }
                in.close();
                if (!f.completePendingCommand()) throw new IOException("Lesen unvollständig");
                JSObject o = new JSObject();
                o.put("data", Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
                o.put("size", bo.size());
                return o;
            }
        });
    }

    @PluginMethod
    public void writeFile(final PluginCall call) {
        final String path = call.getString("path", "");
        final String data = call.getString("data", "");
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                FTPClient f = client();
                byte[] bytes = Base64.decode(data, Base64.DEFAULT);
                if (!f.storeFile(path, new ByteArrayInputStream(bytes))) throw new NoRetry("Speichern auf der PS5 fehlgeschlagen (" + reply(f) + ")");
                JSObject o = new JSObject();
                o.put("size", bytes.length);
                return o;
            }
        });
    }

    // ---------- Ablage auf dem Handy (Download/Fox PS5) ----------
    private static class Out {
        OutputStream os;
        Uri uri;
        File file;
        String where;
    }

    private Out openOut(String sub, String name, String mime) throws IOException {
        Context ctx = getContext();
        Out o = new Out();
        String rel = "Fox PS5" + (sub == null || sub.isEmpty() ? "" : "/" + sub);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime == null ? "application/octet-stream" : mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + rel);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri u = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (u == null) throw new NoRetry("Datei konnte auf dem Handy nicht angelegt werden.");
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

    @PluginMethod
    public void saveLocal(PluginCall call) {
        String name = safe(call.getString("name", "datei.txt"));
        String sub = call.getString("sub", "");
        try {
            Out o = openOut(sub, name, call.getString("mime", "text/plain"));
            o.os.write(Base64.decode(call.getString("data", ""), Base64.DEFAULT));
            finishOut(o, true);
            JSObject r = new JSObject();
            r.put("where", o.where + "/" + name);
            call.resolve(r);
        } catch (Exception e) {
            call.reject(msg(e));
        }
    }

    // ---------- Herunterladen mit Fortsetzen ----------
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
        List<String[]> dirs = new ArrayList<>();
        for (FTPFile x : files) {
            if (x == null) continue;
            String n = x.getName();
            if (n == null || n.equals(".") || n.equals("..")) continue;
            if (x.isDirectory()) dirs.add(new String[]{join(remote, n), sub + "/" + n});
            else out.add(new Entry(join(remote, n), sub, n, x.getSize()));
        }
        for (String[] d : dirs) walk(f, d[0], d[1], out);
    }

    private long downloadOne(Entry e, Out o, long[] done, long total, String id, int idx, int cnt, byte[] buf) throws IOException {
        long got = 0;
        int tries = 0;
        while (true) {
            InputStream in = null;
            try {
                FTPClient f = client();
                if (got > 0) f.setRestartOffset(got);
                in = f.retrieveFileStream(e.remote);
                if (in == null) {
                    if (got > 0) throw new NoRetry("Die PS5 kann die Übertragung nicht fortsetzen: " + e.name + " (" + reply(f) + ")");
                    throw new NoRetry("Datei nicht lesbar: " + e.name + " (" + reply(f) + ")");
                }
                long last = 0;
                int r;
                while ((r = in.read(buf)) != -1) {
                    if (cancel) throw new Abort();
                    o.os.write(buf, 0, r);
                    got += r;
                    done[0] += r;
                    long now = System.currentTimeMillis();
                    if (now - last > 250) {
                        last = now;
                        progress(id, e.name, done[0], total, idx, cnt, 0);
                    }
                }
                in.close();
                in = null;
                if (!f.completePendingCommand()) throw new IOException("Übertragung unvollständig: " + e.name);
                return got;
            } catch (Abort | NoRetry a) {
                throw a;
            } catch (IOException ex) {
                if (in != null) { try { in.close(); } catch (Exception ignored) { } }
                drop();
                if (++tries > 6) throw ex;
                progress(id, e.name, done[0], total, idx, cnt, tries);
                sleepCancel(1500L * tries);
            }
        }
    }

    @PluginMethod
    public void download(final PluginCall call) {
        final JSArray items = call.getArray("items", new JSArray());
        final String dest = call.getString("dest", "");
        final String id = call.getString("id", "dl");
        cancel = false;
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                fgStart("Lade von der PS5");
                boolean ok = false;
                try {
                    FTPClient f = client();
                    List<Entry> list = new ArrayList<>();
                    String firstDir = null;
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.getJSONObject(i);
                        String path = it.getString("path");
                        String base = path.replaceAll("/+$", "");
                        String name = base.substring(base.lastIndexOf('/') + 1);
                        boolean dir = it.optBoolean("dir", false), link = it.optBoolean("link", false);
                        if (dir || link) {
                            int before = list.size();
                            String sub = dest.isEmpty() ? name : dest;
                            walk(f, path, sub, list);
                            if (list.size() == before && link && !dir) list.add(new Entry(path, dest, name, it.optLong("size", 0)));
                            else if (firstDir == null) firstDir = sub;
                        } else {
                            list.add(new Entry(path, dest, name, it.optLong("size", 0)));
                        }
                    }
                    if (list.isEmpty()) throw new NoRetry("Keine Dateien gefunden.");
                    long total = 0;
                    for (Entry e : list) total += Math.max(0, e.size);
                    long[] done = {0};
                    byte[] buf = new byte[256 * 1024];
                    for (int i = 0; i < list.size(); i++) {
                        Entry e = list.get(i);
                        Out o = openOut(e.sub, e.name, null);
                        boolean good = false;
                        try {
                            downloadOne(e, o, done, total, id, i, list.size(), buf);
                            good = true;
                        } finally {
                            finishOut(o, good);
                        }
                    }
                    progress(id, "", done[0], total, list.size(), list.size(), 0);
                    JSObject r = new JSObject();
                    r.put("count", list.size());
                    r.put("bytes", done[0]);
                    String where = "Download/Fox PS5";
                    if (!dest.isEmpty()) where += "/" + dest;
                    else if (items.length() == 1 && firstDir != null) where += "/" + firstDir;
                    r.put("where", where);
                    ok = true;
                    fgStop("Fertig geladen", list.size() + (list.size() == 1 ? " Datei" : " Dateien") + " · " + mb(done[0]) + " · " + where);
                    return r;
                } finally {
                    if (!ok) fgStop(cancel ? null : "Laden fehlgeschlagen", "Öffne Fox PS5 für Details");
                }
            }
        });
    }

    // ---------- Hochladen mit Fortsetzen ----------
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
        if ("file".equals(u.getScheme()) && u.getPath() != null) {
            File f = new File(u.getPath());
            o.put("name", f.getName());
            o.put("size", f.length());
            return o;
        }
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
    public void pickFolder(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        startActivityForResult(call, i, "folderResult");
    }

    private void walkTree(DocumentFile d, String rel, JSArray out) {
        DocumentFile[] kids = d.listFiles();
        for (DocumentFile k : kids) {
            String n = k.getName();
            if (n == null) continue;
            if (k.isDirectory()) {
                walkTree(k, rel + "/" + n, out);
            } else {
                JSObject o = new JSObject();
                o.put("uri", k.getUri().toString());
                o.put("name", n);
                o.put("size", k.length());
                o.put("rel", rel);
                out.put(o);
            }
        }
    }

    @ActivityCallback
    private void folderResult(final PluginCall call, ActivityResult result) {
        if (call == null) return;
        final Intent data = result.getData();
        if (result.getResultCode() != Activity.RESULT_OK || data == null || data.getData() == null) {
            JSObject o = new JSObject();
            o.put("files", new JSArray());
            call.resolve(o);
            return;
        }
        misc.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    DocumentFile root = DocumentFile.fromTreeUri(getContext(), data.getData());
                    if (root == null) throw new IOException("Ordner nicht lesbar");
                    String rn = root.getName() == null ? "Ordner" : root.getName();
                    JSArray arr = new JSArray();
                    walkTree(root, rn, arr);
                    JSObject o = new JSObject();
                    o.put("name", rn);
                    o.put("files", arr);
                    call.resolve(o);
                } catch (Exception e) {
                    call.reject("Ordner konnte nicht gelesen werden: " + msg(e));
                }
            }
        });
    }

    private static long remoteSize(FTPClient f, String path) {
        try {
            int c = f.sendCommand("SIZE", path);
            if (c == 213) {
                String s = reply(f).substring(3).trim();
                return Long.parseLong(s.split("\\s+")[0]);
            }
        } catch (Exception ignored) { }
        return -1;
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        byte[] b = new byte[65536];
        while (n > 0) {
            long s = in.skip(n);
            if (s <= 0) {
                int r = in.read(b, 0, (int) Math.min(b.length, n));
                if (r < 0) throw new IOException("Datei auf dem Handy ist kürzer als erwartet");
                s = r;
            }
            n -= s;
        }
    }

    private void mkdirs(FTPClient f, String path, Set<String> made) throws IOException {
        if (path == null || path.equals("/") || made.contains(path)) return;
        String p = path.replaceAll("/+$", "");
        int k = p.lastIndexOf('/');
        if (k > 0) mkdirs(f, p.substring(0, k), made);
        f.makeDirectory(p);
        made.add(path);
    }

    private void uploadOne(Uri uri, String remote, String name, long[] done, long total, String id, int idx, int cnt, byte[] buf) throws IOException {
        ContentResolver cr = getContext().getContentResolver();
        long sent = 0;
        int tries = 0;
        while (true) {
            InputStream in = null;
            OutputStream out = null;
            try {
                FTPClient f = client();
                if (sent > 0) {
                    long srv = remoteSize(f, remote);
                    if (srv >= 0 && srv < sent) { done[0] -= (sent - srv); sent = srv; }
                }
                in = cr.openInputStream(uri);
                if (in == null) throw new NoRetry("Datei auf dem Handy nicht lesbar: " + name);
                if (sent > 0) skipFully(in, sent);
                out = sent > 0 ? f.appendFileStream(remote) : f.storeFileStream(remote);
                if (out == null) throw new NoRetry("Die PS5 nimmt die Datei nicht an: " + name + " (" + reply(f) + ")");
                long last = 0;
                int r;
                while ((r = in.read(buf)) != -1) {
                    if (cancel) throw new Abort();
                    out.write(buf, 0, r);
                    sent += r;
                    done[0] += r;
                    long now = System.currentTimeMillis();
                    if (now - last > 250) {
                        last = now;
                        progress(id, name, done[0], total, idx, cnt, 0);
                    }
                }
                out.close();
                out = null;
                if (!f.completePendingCommand()) throw new IOException("Übertragung unvollständig: " + name);
                return;
            } catch (Abort | NoRetry a) {
                throw a;
            } catch (IOException ex) {
                drop();
                if (++tries > 6) throw ex;
                progress(id, name, done[0], total, idx, cnt, tries);
                sleepCancel(1500L * tries);
            } finally {
                if (in != null) { try { in.close(); } catch (Exception ignored) { } }
                if (out != null) { try { out.close(); } catch (Exception ignored) { } }
            }
        }
    }

    @PluginMethod
    public void upload(final PluginCall call) {
        final String dir = call.getString("dir", "/");
        final String id = call.getString("id", "up");
        final JSArray files = call.getArray("files", new JSArray());
        cancel = false;
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                fgStart("Lade auf die PS5");
                boolean ok = false;
                try {
                    long total = 0;
                    long[] done = {0};
                    for (int i = 0; i < files.length(); i++) total += Math.max(0, files.getJSONObject(i).optLong("size", 0));
                    byte[] buf = new byte[256 * 1024];
                    Set<String> made = new HashSet<>();
                    for (int i = 0; i < files.length(); i++) {
                        JSONObject fo = files.getJSONObject(i);
                        String name = fo.optString("name", "datei");
                        String rel = fo.optString("rel", "");
                        String target = rel.isEmpty() ? dir : join(dir, rel);
                        if (!rel.isEmpty()) mkdirs(client(), target, made);
                        uploadOne(Uri.parse(fo.getString("uri")), join(target, name), name, done, total, id, i, files.length(), buf);
                    }
                    progress(id, "", done[0], total, files.length(), files.length(), 0);
                    JSObject o = new JSObject();
                    o.put("count", files.length());
                    o.put("bytes", done[0]);
                    ok = true;
                    fgStop("Fertig hochgeladen", files.length() + (files.length() == 1 ? " Datei" : " Dateien") + " · " + mb(done[0]));
                    return o;
                } finally {
                    if (!ok) fgStop(cancel ? null : "Hochladen fehlgeschlagen", "Öffne Fox PS5 für Details");
                }
            }
        });
    }

    // ---------- Geteilte Dateien ("Teilen an Fox PS5") ----------
    private File sharedDir() {
        File d = new File(getContext().getCacheDir(), "shared");
        d.mkdirs();
        return d;
    }

    private JSArray takeIntent(Intent i) {
        if (i == null) return null;
        String a = i.getAction();
        List<Uri> uris = new ArrayList<>();
        try {
            if (Intent.ACTION_SEND.equals(a)) {
                Parcelable p = i.getParcelableExtra(Intent.EXTRA_STREAM);
                if (p instanceof Uri) uris.add((Uri) p);
            } else if (Intent.ACTION_SEND_MULTIPLE.equals(a)) {
                ArrayList<Parcelable> l = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (l != null) for (Parcelable p : l) if (p instanceof Uri) uris.add((Uri) p);
            } else if (Intent.ACTION_VIEW.equals(a) && i.getData() != null) {
                uris.add(i.getData());
            }
        } catch (Exception ignored) { }
        if (uris.isEmpty()) return null;
        i.setAction(null);
        JSArray arr = new JSArray();
        for (Uri u : uris) {
            try {
                JSObject d = describe(u);
                String name = safe(d.getString("name"));
                File to = new File(sharedDir(), name);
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
                o.put("uri", Uri.fromFile(to).toString());
                arr.put(o);
            } catch (Exception ignored) { }
        }
        return arr;
    }

    @PluginMethod
    public void getShared(PluginCall call) {
        JSObject o = new JSObject();
        o.put("files", pendingShared == null ? new JSArray() : pendingShared);
        pendingShared = null;
        call.resolve(o);
    }

    @PluginMethod
    public void sharedToPayload(PluginCall call) {
        String name = safe(call.getString("name", ""));
        File from = new File(sharedDir(), name), to = new File(payDir(), name);
        try {
            InputStream in = new FileInputStream(from);
            OutputStream out = new FileOutputStream(to);
            byte[] b = new byte[65536];
            int r;
            while ((r = in.read(b)) != -1) out.write(b, 0, r);
            out.close();
            in.close();
            call.resolve();
        } catch (Exception e) {
            call.reject("Konnte nicht übernommen werden: " + msg(e));
        }
    }

    // ---------- Payloads ----------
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

    // ---------- Systemprotokoll (klog) mitlesen ----------
    @PluginMethod
    public void klogStart(final PluginCall call) {
        final String host = call.getString("host", "").trim();
        final int port = call.getInt("port", 9081);
        klogClose();
        if (host.isEmpty()) { call.reject("Bitte die IP der PS5 eingeben."); return; }
        final Socket s = new Socket();
        klogSock = s;
        misc.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                boolean started = false;
                try {
                    try {
                        s.connect(new InetSocketAddress(host, port), 5000);
                    } catch (IOException e) {
                        throw new IOException("Port " + port + " ist zu. Läuft etaHEN mit Klog-Server?");
                    }
                    started = true;
                    call.resolve();
                    BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                    final List<String> buf = new ArrayList<>();
                    long last = 0;
                    s.setSoTimeout(400);
                    while (klogSock == s) {
                        try {
                            String line = br.readLine();
                            if (line == null) break;
                            buf.add(line);
                        } catch (java.net.SocketTimeoutException te) {
                            // nichts Neues
                        }
                        long now = System.currentTimeMillis();
                        if (!buf.isEmpty() && (now - last > 300 || buf.size() > 200)) {
                            last = now;
                            sendLines(buf);
                        }
                    }
                    if (!buf.isEmpty()) sendLines(buf);
                } catch (Exception e) {
                    err = msg(e);
                    if (!started) call.reject(err);
                } finally {
                    boolean mine = klogSock == s;
                    try { s.close(); } catch (Exception ignored) { }
                    if (mine && started) {
                        klogSock = null;
                        JSObject o = new JSObject();
                        o.put("on", false);
                        o.put("error", err == null ? "Die PS5 hat die Verbindung beendet." : err);
                        notifyListeners("klogState", o);
                    } else if (mine) {
                        klogSock = null;
                    }
                }
            }
        });
    }

    private void sendLines(List<String> buf) {
        JSArray a = new JSArray();
        for (String l : buf) a.put(l);
        buf.clear();
        JSObject o = new JSObject();
        o.put("lines", a);
        notifyListeners("klog", o);
    }

    private void klogClose() {
        Socket s = klogSock;
        klogSock = null;
        if (s != null) { try { s.close(); } catch (Exception ignored) { } }
    }

    @PluginMethod
    public void klogStop(PluginCall call) {
        klogClose();
        call.resolve();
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
