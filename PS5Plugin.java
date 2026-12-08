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
import androidx.core.content.pm.ShortcutInfoCompat;
import androidx.core.content.pm.ShortcutManagerCompat;
import androidx.core.graphics.drawable.IconCompat;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

// Fox PS5: FTP zur PS5 (etaHEN / ftpsrv). Uebertragungen laufen auf eigenen Verbindungen (auch mehrere
// gleichzeitig) im Hintergrund, setzen nach WLAN-Aussetzern fort. Dazu: Kopieren auf der PS5, Suche,
// Ordnergroesse, Abgleich mit einem Handy-Ordner, Payloads, Autostart-Waechter, klog, Teilen, App-Kuerzel.
@CapacitorPlugin(name = "PS5")
public class PS5Plugin extends Plugin {

    static volatile boolean cancel;          // Uebertragungen
    private volatile boolean cancelOp;       // Suche, Groesse, Loeschen

    private final ExecutorService ftpExec = Executors.newSingleThreadExecutor();
    private final ExecutorService xferExec = Executors.newSingleThreadExecutor();
    private final ExecutorService misc = Executors.newCachedThreadPool();
    private FTPClient ftp;
    private volatile String cHost, cUser = "anonymous", cPass = "fox@ps5";
    private volatile int cPort = 1337;
    private volatile boolean visible = true;
    private JSArray pendingShared;
    private JSArray pendingLinks;
    private String pendingAction;

    private volatile Socket klogSock;
    private volatile boolean klogAlarm;
    private long lastAlarm;
    private static final Pattern BAD = Pattern.compile("(?i)error|panic|fatal|crash|exception|kernel trap|segfault");

    private volatile Thread watchThread;

    private interface Job { JSObject run() throws Exception; }
    private interface Task { void run(Conn c) throws IOException; }

    private static class Abort extends IOException { Abort() { super("Abgebrochen"); } }
    private static class NoRetry extends IOException { NoRetry(String m) { super(m); } }

    // ---------- Lebenszyklus ----------
    @Override
    public void load() {
        try {
            Intent i = getActivity().getIntent();
            String act = actionOf(i);
            JSArray links = act == null ? linksOf(i) : null;
            if (act != null) pendingAction = act;
            else if (links != null) pendingLinks = links;
            else {
                JSArray a = takeIntent(i);
                if (a != null && a.length() > 0) pendingShared = a;
            }
        } catch (Exception ignored) { }
    }

    @Override
    protected void handleOnNewIntent(Intent intent) {
        super.handleOnNewIntent(intent);
        String act = actionOf(intent);
        if (act != null) {
            JSObject o = new JSObject();
            o.put("action", act);
            notifyListeners("action", o, true);
            return;
        }
        JSArray links = linksOf(intent);
        if (links != null) {
            JSObject o = new JSObject();
            o.put("links", links);
            notifyListeners("links", o, true);
            return;
        }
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

    private static String actionOf(Intent i) {
        if (i == null || i.getData() == null) return null;
        Uri d = i.getData();
        if (!"foxps5".equals(d.getScheme())) return null;
        i.setData(null);
        i.setAction(null);
        return d.getHost();
    }

    // ---------- FTP-Grundlagen ----------
    private FTPClient open() throws IOException {
        String host = cHost;
        if (host == null) throw new NoRetry("Nicht verbunden. Gib zuerst die IP der PS5 ein.");
        FTPClient f = new FTPClient();
        f.setControlEncoding("UTF-8");
        f.setConnectTimeout(6000);
        f.setDefaultTimeout(20000);
        f.setDataTimeout(30000);
        try {
            f.connect(host, cPort);
        } catch (IOException e) {
            throw new IOException("Keine Verbindung zu " + host + ":" + cPort + ". Läuft der FTP-Server auf der PS5 und ist das Handy im selben WLAN?");
        }
        if (!FTPReply.isPositiveCompletion(f.getReplyCode())) {
            String r = f.getReplyString();
            try { f.disconnect(); } catch (IOException ignored) { }
            throw new IOException("Die PS5 lehnt ab: " + r);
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

    // Eigene Verbindung fuer Uebertragungen (getrennt vom Ordner-Blaettern)
    private class Conn {
        FTPClient f;
        FTPClient get() throws IOException {
            if (f != null && f.isConnected()) return f;
            f = open();
            return f;
        }
        void drop() {
            if (f != null) { try { f.disconnect(); } catch (Exception ignored) { } }
            f = null;
        }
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

    // Uebertragungen laufen nacheinander auf eigenem Faden, das Blaettern bleibt frei
    private void xferRun(final PluginCall call, final Job job) {
        xferExec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    call.resolve(job.run());
                } catch (Exception e) {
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

    private static String baseName(String p) {
        String b = p.replaceAll("/+$", "");
        return b.substring(b.lastIndexOf('/') + 1);
    }

    private static String reply(FTPClient f) {
        String r = f.getReplyString();
        return r == null ? "" : r.trim();
    }

    private static void sleepCancel(long ms) throws Abort {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (cancel) throw new Abort();
            try { Thread.sleep(200); } catch (InterruptedException e) { throw new Abort(); }
        }
    }

    private static String mb(long b) {
        if (b < 1048576) return Math.max(1, b / 1024) + " KB";
        if (b < 1073741824L) return String.format(java.util.Locale.GERMANY, "%.1f MB", b / 1048576.0);
        return String.format(java.util.Locale.GERMANY, "%.2f GB", b / 1073741824.0);
    }

    // ---------- Fortschritt (App + Benachrichtigung) ----------
    private class Prog {
        final String id, title;
        final long total;
        final int count;
        final AtomicLong done = new AtomicLong();
        final AtomicInteger finished = new AtomicInteger();
        volatile String cur = "";
        long lastEmit, lastNote;
        Prog(String id, String title, long total, int count) { this.id = id; this.title = title; this.total = total; this.count = count; }

        void add(long n, String name) {
            done.addAndGet(n);
            cur = name;
            emit(0, false);
        }

        synchronized void emit(int retry, boolean force) {
            long now = System.currentTimeMillis();
            if (!force && retry == 0 && now - lastEmit < 250) return;
            lastEmit = now;
            JSObject o = new JSObject();
            o.put("id", id);
            o.put("name", cur);
            o.put("done", done.get());
            o.put("total", total);
            o.put("index", Math.min(finished.get(), Math.max(0, count - 1)));
            o.put("finished", finished.get());
            o.put("count", count);
            o.put("retry", retry);
            notifyListeners("progress", o);
            if (force || retry > 0 || now - lastNote > 1000) {
                lastNote = now;
                long d = done.get();
                int pct = total > 0 ? (int) Math.min(100, d * 100 / total) : -1;
                String t = retry > 0 ? "Verbindung weg – neuer Versuch " + retry + "/6 …"
                        : mb(d) + (total > 0 ? " von " + mb(total) : "") + (count > 1 ? " · " + finished.get() + "/" + count + " fertig" : "");
                TransferService.update(getContext(), "xfer", title + (cur == null || cur.isEmpty() ? "" : ": " + cur), t, pct);
            }
        }
    }

    // Aufgaben auf bis zu 'par' Verbindungen verteilen. Einzelne Dateifehler werden gesammelt.
    private void runAll(final List<Task> tasks, int par, final List<String> failed) throws IOException {
        if (tasks.isEmpty()) return;
        int n = Math.max(1, Math.min(par, tasks.size()));
        final AtomicInteger next = new AtomicInteger();
        final IOException[] fatal = new IOException[1];
        final CountDownLatch latch = new CountDownLatch(n);
        ExecutorService pool = Executors.newFixedThreadPool(n);
        for (int w = 0; w < n; w++) {
            final int wi = w;
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    Conn c = new Conn();
                    try {
                        if (wi > 0) {
                            try { c.get(); } catch (Exception e) { return; } // PS5 erlaubt keine weitere Verbindung
                        }
                        while (true) {
                            if (cancel) return;
                            synchronized (fatal) { if (fatal[0] != null) return; }
                            int i = next.getAndIncrement();
                            if (i >= tasks.size()) return;
                            try {
                                tasks.get(i).run(c);
                            } catch (Abort a) {
                                return;
                            } catch (NoRetry nr) {
                                synchronized (failed) { failed.add(nr.getMessage()); }
                            } catch (IOException e) {
                                synchronized (fatal) { if (fatal[0] == null) fatal[0] = e; }
                                return;
                            }
                        }
                    } finally {
                        c.drop();
                        latch.countDown();
                    }
                }
            });
        }
        pool.shutdown();
        try { latch.await(); } catch (InterruptedException e) { throw new Abort(); }
        if (cancel) throw new Abort();
        if (fatal[0] != null) throw fatal[0];
    }

    private void xStart(String title) {
        TransferService.start(getContext(), "xfer", title, "Startet …");
    }

    private void xStop(String doneTitle, String doneText) {
        TransferService.stop(getContext(), "xfer");
        if (!visible && doneTitle != null) TransferService.done(getContext(), doneTitle, doneText);
    }

    private JSObject result(int count, long bytes, List<String> failed) {
        JSObject r = new JSObject();
        r.put("count", count);
        r.put("bytes", bytes);
        JSArray f = new JSArray();
        for (String s : failed) f.put(s);
        r.put("failed", f);
        return r;
    }

    @PluginMethod
    public void askNotify(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(getContext(), Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            try { ActivityCompat.requestPermissions(getActivity(), new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7711); } catch (Exception ignored) { }
        }
        call.resolve();
    }

    // Fox PS5: eine andere App oeffnen (z. B. Fox Remote), sonst ihre Download-Seite
    @PluginMethod
    public void openApp(PluginCall call) {
        String pkg = call.getString("package", "");
        String fallback = call.getString("fallbackUrl", "");
        try {
            Intent launch = pkg.isEmpty() ? null : getContext().getPackageManager().getLaunchIntentForPackage(pkg);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(launch);
                JSObject r = new JSObject();
                r.put("installed", true);
                call.resolve(r);
                return;
            }
            if (!fallback.isEmpty()) {
                Intent web = new Intent(Intent.ACTION_VIEW, Uri.parse(fallback));
                web.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(web);
            }
            JSObject r = new JSObject();
            r.put("installed", false);
            call.resolve(r);
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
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

    @PluginMethod
    public void cancelOp(PluginCall call) {
        cancelOp = true;
        call.resolve();
    }

    // ---------- Ordner und Dateien ----------
    private static boolean skipName(String n) { return n == null || n.equals(".") || n.equals(".."); }

    private JSArray listDir(FTPClient f, String path) throws IOException {
        if (!f.changeWorkingDirectory(path)) throw new NoRetry("Ordner nicht gefunden: " + path);
        FTPFile[] files = f.listFiles();
        JSArray arr = new JSArray();
        if (files == null) return arr;
        for (FTPFile x : files) {
            if (x == null || skipName(x.getName())) continue;
            arr.put(fileObj(x, path));
        }
        return arr;
    }

    private static JSObject fileObj(FTPFile x, String dir) {
        JSObject o = new JSObject();
        o.put("name", x.getName());
        o.put("dir", x.isDirectory());
        o.put("link", x.isSymbolicLink());
        o.put("size", x.getSize());
        o.put("time", x.getTimestamp() != null ? x.getTimestamp().getTimeInMillis() : 0);
        o.put("path", join(dir, x.getName()));
        return o;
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
                if (!f.rename(from, to)) throw new NoRetry("Umbenennen/Verschieben fehlgeschlagen: " + baseName(from) + " (" + reply(f) + ")");
                return new JSObject();
            }
        });
    }

    private void removeRec(FTPClient f, String path, boolean dir) throws IOException {
        if (cancelOp) throw new Abort();
        if (!dir) {
            if (!f.deleteFile(path)) throw new NoRetry("Löschen fehlgeschlagen: " + path + " (" + reply(f) + ")");
            return;
        }
        if (f.changeWorkingDirectory(path)) {
            FTPFile[] files = f.listFiles();
            if (files != null) {
                for (FTPFile x : files) {
                    if (x == null || skipName(x.getName())) continue;
                    removeRec(f, join(path, x.getName()), x.isDirectory());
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
        cancelOp = false;
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                if (path.isEmpty() || path.equals("/")) throw new NoRetry("Das Hauptverzeichnis kann nicht gelöscht werden.");
                removeRec(client(), path, dir);
                return new JSObject();
            }
        });
    }

    // Suche in allen Unterordnern
    @PluginMethod
    public void search(final PluginCall call) {
        final String root = call.getString("path", "/");
        final String q = call.getString("q", "").toLowerCase(java.util.Locale.ROOT);
        final int max = call.getInt("max", 300);
        cancelOp = false;
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                FTPClient f = client();
                JSArray hits = new JSArray();
                ArrayDeque<String> todo = new ArrayDeque<>();
                todo.add(root);
                int dirs = 0;
                long last = 0;
                boolean cut = false;
                while (!todo.isEmpty()) {
                    if (cancelOp) break;
                    String d = todo.poll();
                    dirs++;
                    if (!f.changeWorkingDirectory(d)) continue;
                    FTPFile[] files = f.listFiles();
                    if (files == null) continue;
                    for (FTPFile x : files) {
                        if (x == null || skipName(x.getName())) continue;
                        if (x.getName().toLowerCase(java.util.Locale.ROOT).contains(q)) {
                            hits.put(fileObj(x, d));
                            if (hits.length() >= max) { cut = true; break; }
                        }
                        if (x.isDirectory() && !x.isSymbolicLink()) todo.add(join(d, x.getName()));
                    }
                    if (cut) break;
                    long now = System.currentTimeMillis();
                    if (now - last > 300) {
                        last = now;
                        JSObject p = new JSObject();
                        p.put("dirs", dirs);
                        p.put("found", hits.length());
                        p.put("cur", d);
                        notifyListeners("opProgress", p);
                    }
                }
                JSObject o = new JSObject();
                o.put("items", hits);
                o.put("dirs", dirs);
                o.put("cut", cut);
                o.put("stopped", cancelOp);
                return o;
            }
        });
    }

    // Groesse eines Ordners mit allem Inhalt
    @PluginMethod
    public void du(final PluginCall call) {
        final String root = call.getString("path", "/");
        cancelOp = false;
        ftpRun(call, new Job() {
            public JSObject run() throws Exception {
                FTPClient f = client();
                long bytes = 0;
                int files = 0, dirs = 0;
                ArrayDeque<String> todo = new ArrayDeque<>();
                todo.add(root);
                long last = 0;
                while (!todo.isEmpty()) {
                    if (cancelOp) throw new Abort();
                    String d = todo.poll();
                    if (!f.changeWorkingDirectory(d)) continue;
                    FTPFile[] fs = f.listFiles();
                    if (fs == null) continue;
                    for (FTPFile x : fs) {
                        if (x == null || skipName(x.getName())) continue;
                        if (x.isDirectory()) {
                            dirs++;
                            if (!x.isSymbolicLink()) todo.add(join(d, x.getName()));
                        } else {
                            files++;
                            bytes += Math.max(0, x.getSize());
                        }
                    }
                    long now = System.currentTimeMillis();
                    if (now - last > 300) {
                        last = now;
                        JSObject p = new JSObject();
                        p.put("bytes", bytes);
                        p.put("files", files);
                        p.put("dirs", dirs);
                        notifyListeners("opProgress", p);
                    }
                }
                JSObject o = new JSObject();
                o.put("bytes", bytes);
                o.put("files", files);
                o.put("dirs", dirs);
                return o;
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

    // ---------- Ablage auf dem Handy ----------
    private static class Out {
        OutputStream os;
        Uri uri;
        File file;
        DocumentFile doc;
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
            if (u == null) throw new NoRetry("Datei konnte auf dem Handy nicht angelegt werden: " + name);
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
        if (o.doc != null) {
            if (!ok) { try { o.doc.delete(); } catch (Exception ignored) { } }
        } else if (o.uri != null) {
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

    // ---------- Herunterladen (mehrere Verbindungen, mit Fortsetzen) ----------
    private static class Entry {
        String remote, sub, name;
        long size;
        Entry(String r, String s, String n, long z) { remote = r; sub = s; name = n; size = z; }
    }

    private void walk(FTPClient f, String remote, String sub, List<Entry> out, List<String> dirsOut) throws IOException {
        if (cancel) throw new Abort();
        if (!f.changeWorkingDirectory(remote)) return;
        if (dirsOut != null) dirsOut.add(sub);
        FTPFile[] files = f.listFiles();
        if (files == null) return;
        List<String[]> dirs = new ArrayList<>();
        for (FTPFile x : files) {
            if (x == null || skipName(x.getName())) continue;
            String n = x.getName();
            if (x.isDirectory()) dirs.add(new String[]{join(remote, n), sub.isEmpty() ? n : sub + "/" + n});
            else out.add(new Entry(join(remote, n), sub, n, x.getSize()));
        }
        for (String[] d : dirs) walk(f, d[0], d[1], out, dirsOut);
    }

    private void downloadOne(Conn c, Entry e, Out o, Prog p) throws IOException {
        byte[] buf = new byte[128 * 1024];
        long got = 0;
        int tries = 0;
        while (true) {
            InputStream in = null;
            try {
                FTPClient f = c.get();
                if (got > 0) f.setRestartOffset(got);
                in = f.retrieveFileStream(e.remote);
                if (in == null) {
                    if (got > 0) throw new NoRetry(e.name + ": Die PS5 kann nicht fortsetzen (" + reply(f) + ")");
                    throw new NoRetry(e.name + ": nicht lesbar (" + reply(f) + ")");
                }
                int r;
                while ((r = in.read(buf)) != -1) {
                    if (cancel) throw new Abort();
                    o.os.write(buf, 0, r);
                    got += r;
                    p.add(r, e.name);
                }
                in.close();
                in = null;
                if (!f.completePendingCommand()) throw new IOException("Übertragung unvollständig: " + e.name);
                p.finished.incrementAndGet();
                return;
            } catch (Abort | NoRetry a) {
                throw a;
            } catch (IOException ex) {
                if (in != null) { try { in.close(); } catch (Exception ignored) { } }
                c.drop();
                if (++tries > 6) throw ex;
                p.emit(tries, true);
                sleepCancel(1500L * tries);
            }
        }
    }

    @PluginMethod
    public void download(final PluginCall call) {
        final JSArray items = call.getArray("items", new JSArray());
        final String dest = call.getString("dest", "");
        final String id = call.getString("id", "dl");
        final int par = call.getInt("par", 3);
        cancel = false;
        xferRun(call, new Job() {
            public JSObject run() throws Exception {
                xStart("Lade von der PS5");
                boolean ok = false;
                try {
                    Conn walker = new Conn();
                    List<Entry> list = new ArrayList<>();
                    String firstDir = null;
                    try {
                        FTPClient f = walker.get();
                        for (int i = 0; i < items.length(); i++) {
                            JSONObject it = items.getJSONObject(i);
                            String path = it.getString("path");
                            String name = baseName(path);
                            boolean dir = it.optBoolean("dir", false), link = it.optBoolean("link", false);
                            if (dir || link) {
                                int before = list.size();
                                String sub = dest.isEmpty() ? name : dest;
                                walk(f, path, sub, list, null);
                                if (list.size() == before && link && !dir) list.add(new Entry(path, dest, name, it.optLong("size", 0)));
                                else if (firstDir == null) firstDir = sub;
                            } else {
                                list.add(new Entry(path, dest, name, it.optLong("size", 0)));
                            }
                        }
                    } finally {
                        walker.drop();
                    }
                    if (list.isEmpty()) throw new NoRetry("Keine Dateien gefunden.");
                    long total = 0;
                    for (Entry e : list) total += Math.max(0, e.size);
                    final Prog p = new Prog(id, "Lade von der PS5", total, list.size());
                    List<Task> tasks = new ArrayList<>();
                    for (final Entry e : list) {
                        tasks.add(new Task() {
                            public void run(Conn c) throws IOException {
                                Out o = openOut(e.sub, e.name, null);
                                boolean good = false;
                                try {
                                    downloadOne(c, e, o, p);
                                    good = true;
                                } finally {
                                    finishOut(o, good);
                                }
                            }
                        });
                    }
                    List<String> failed = new ArrayList<>();
                    runAll(tasks, list.size() < 2 ? 1 : par, failed);
                    p.emit(0, true);
                    JSObject r = result(list.size() - failed.size(), p.done.get(), failed);
                    String where = "Download/Fox PS5";
                    if (!dest.isEmpty()) where += "/" + dest;
                    else if (items.length() == 1 && firstDir != null) where += "/" + firstDir;
                    r.put("where", where);
                    ok = true;
                    xStop("Fertig geladen", (list.size() - failed.size()) + " von " + list.size() + " Dateien · " + mb(p.done.get()) + " · " + where);
                    return r;
                } finally {
                    if (!ok) xStop(cancel ? null : "Laden fehlgeschlagen", "Öffne Fox PS5 für Details");
                }
            }
        });
    }

    // ---------- Hochladen (mehrere Verbindungen, mit Fortsetzen) ----------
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
        for (DocumentFile k : d.listFiles()) {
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
        if (path == null || path.equals("/") || path.isEmpty() || made.contains(path)) return;
        String p = path.replaceAll("/+$", "");
        int k = p.lastIndexOf('/');
        if (k > 0) mkdirs(f, p.substring(0, k), made);
        f.makeDirectory(p);
        made.add(path);
    }

    private void uploadOne(Conn c, Uri uri, String remote, String name, Prog p) throws IOException {
        ContentResolver cr = getContext().getContentResolver();
        byte[] buf = new byte[128 * 1024];
        long sent = 0;
        int tries = 0;
        while (true) {
            InputStream in = null;
            OutputStream out = null;
            try {
                FTPClient f = c.get();
                if (sent > 0) {
                    long srv = remoteSize(f, remote);
                    if (srv >= 0 && srv < sent) { p.done.addAndGet(-(sent - srv)); sent = srv; }
                }
                in = cr.openInputStream(uri);
                if (in == null) throw new NoRetry(name + ": auf dem Handy nicht lesbar");
                if (sent > 0) skipFully(in, sent);
                out = sent > 0 ? f.appendFileStream(remote) : f.storeFileStream(remote);
                if (out == null) throw new NoRetry(name + ": Die PS5 nimmt die Datei nicht an (" + reply(f) + ")");
                int r;
                while ((r = in.read(buf)) != -1) {
                    if (cancel) throw new Abort();
                    out.write(buf, 0, r);
                    sent += r;
                    p.add(r, name);
                }
                out.close();
                out = null;
                if (!f.completePendingCommand()) throw new IOException("Übertragung unvollständig: " + name);
                p.finished.incrementAndGet();
                return;
            } catch (Abort | NoRetry a) {
                throw a;
            } catch (IOException ex) {
                c.drop();
                if (++tries > 6) throw ex;
                p.emit(tries, true);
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
        final int par = call.getInt("par", 3);
        final JSArray files = call.getArray("files", new JSArray());
        cancel = false;
        xferRun(call, new Job() {
            public JSObject run() throws Exception {
                xStart("Lade auf die PS5");
                boolean ok = false;
                try {
                    long total = 0;
                    for (int i = 0; i < files.length(); i++) total += Math.max(0, files.getJSONObject(i).optLong("size", 0));
                    final Prog p = new Prog(id, "Lade auf die PS5", total, files.length());
                    Set<String> made = new HashSet<>();
                    List<Task> tasks = new ArrayList<>();
                    Conn mk = new Conn();
                    try {
                        for (int i = 0; i < files.length(); i++) {
                            final JSONObject fo = files.getJSONObject(i);
                            final String name = fo.optString("name", "datei");
                            String rel = fo.optString("rel", "");
                            final String target = rel.isEmpty() ? dir : join(dir, rel);
                            if (!rel.isEmpty()) mkdirs(mk.get(), target, made);
                            final Uri u = Uri.parse(fo.getString("uri"));
                            tasks.add(new Task() {
                                public void run(Conn c) throws IOException {
                                    uploadOne(c, u, join(target, name), name, p);
                                }
                            });
                        }
                    } finally {
                        mk.drop();
                    }
                    List<String> failed = new ArrayList<>();
                    runAll(tasks, files.length() < 2 ? 1 : par, failed);
                    p.emit(0, true);
                    ok = true;
                    xStop("Fertig hochgeladen", (files.length() - failed.size()) + " von " + files.length() + " Dateien · " + mb(p.done.get()));
                    return result(files.length() - failed.size(), p.done.get(), failed);
                } finally {
                    if (!ok) xStop(cancel ? null : "Hochladen fehlgeschlagen", "Öffne Fox PS5 für Details");
                }
            }
        });
    }

    // ---------- Kopieren auf der PS5 (direkt von Verbindung zu Verbindung) ----------
    private void copyOne(Conn src, Conn dst, String from, String to, String name, Prog p) throws IOException {
        byte[] buf = new byte[128 * 1024];
        int tries = 0;
        while (true) {
            InputStream in = null;
            OutputStream out = null;
            long got = 0;
            try {
                FTPClient a = src.get(), b = dst.get();
                in = a.retrieveFileStream(from);
                if (in == null) throw new NoRetry(name + ": nicht lesbar (" + reply(a) + ")");
                out = b.storeFileStream(to);
                if (out == null) throw new NoRetry(name + ": Ziel nimmt die Datei nicht an (" + reply(b) + ")");
                int r;
                while ((r = in.read(buf)) != -1) {
                    if (cancel) throw new Abort();
                    out.write(buf, 0, r);
                    got += r;
                    p.add(r, name);
                }
                out.close();
                out = null;
                in.close();
                in = null;
                boolean okB = b.completePendingCommand(), okA = a.completePendingCommand();
                if (!okA || !okB) throw new IOException("Kopieren unvollständig: " + name);
                p.finished.incrementAndGet();
                return;
            } catch (Abort | NoRetry x) {
                throw x;
            } catch (IOException ex) {
                p.done.addAndGet(-got);
                src.drop();
                dst.drop();
                if (++tries > 4) throw ex;
                p.emit(tries, true);
                sleepCancel(1500L * tries);
            } finally {
                if (in != null) { try { in.close(); } catch (Exception ignored) { } }
                if (out != null) { try { out.close(); } catch (Exception ignored) { } }
            }
        }
    }

    @PluginMethod
    public void copy(final PluginCall call) {
        final JSArray items = call.getArray("items", new JSArray());
        final String target = call.getString("target", "/");
        final String id = call.getString("id", "cp");
        cancel = false;
        xferRun(call, new Job() {
            public JSObject run() throws Exception {
                xStart("Kopiere auf der PS5");
                boolean ok = false;
                Conn src = new Conn(), dst = new Conn();
                try {
                    FTPClient f = src.get();
                    List<Entry> list = new ArrayList<>();
                    List<String> dirs = new ArrayList<>();
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.getJSONObject(i);
                        String path = it.getString("path");
                        String name = baseName(path);
                        if (target.equals(path) || target.startsWith(path.replaceAll("/+$", "") + "/")) throw new NoRetry("Ein Ordner kann nicht in sich selbst kopiert werden.");
                        if (it.optBoolean("dir", false)) walk(f, path, name, list, dirs);
                        else list.add(new Entry(path, "", name, it.optLong("size", 0)));
                    }
                    Set<String> made = new HashSet<>();
                    FTPClient d = dst.get();
                    for (String s : dirs) mkdirs(d, join(target, s), made);
                    long total = 0;
                    for (Entry e : list) total += Math.max(0, e.size);
                    Prog p = new Prog(id, "Kopiere auf der PS5", total, list.size());
                    List<String> failed = new ArrayList<>();
                    for (Entry e : list) {
                        if (cancel) throw new Abort();
                        String to = join(e.sub.isEmpty() ? target : join(target, e.sub), e.name);
                        try {
                            copyOne(src, dst, e.remote, to, e.name, p);
                        } catch (NoRetry nr) {
                            failed.add(nr.getMessage());
                        }
                    }
                    p.emit(0, true);
                    ok = true;
                    xStop("Fertig kopiert", (list.size() - failed.size()) + " Dateien · " + mb(p.done.get()));
                    return result(list.size() - failed.size(), p.done.get(), failed);
                } finally {
                    src.drop();
                    dst.drop();
                    if (!ok) xStop(cancel ? null : "Kopieren fehlgeschlagen", "Öffne Fox PS5 für Details");
                }
            }
        });
    }

    // ---------- Abgleich mit einem Ordner auf dem Handy ----------
    @PluginMethod
    public void pickTree(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(call, i, "treeResult");
    }

    @ActivityCallback
    private void treeResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        Intent data = result.getData();
        JSObject o = new JSObject();
        if (result.getResultCode() == Activity.RESULT_OK && data != null && data.getData() != null) {
            Uri u = data.getData();
            try {
                getContext().getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) { }
            DocumentFile d = DocumentFile.fromTreeUri(getContext(), u);
            o.put("uri", u.toString());
            o.put("name", d != null && d.getName() != null ? d.getName() : "Ordner");
        }
        call.resolve(o);
    }

    private void mapTree(DocumentFile d, String rel, Map<String, DocumentFile> files, Map<String, DocumentFile> dirs) {
        dirs.put(rel, d);
        for (DocumentFile k : d.listFiles()) {
            String n = k.getName();
            if (n == null) continue;
            String r = rel.isEmpty() ? n : rel + "/" + n;
            if (k.isDirectory()) mapTree(k, r, files, dirs);
            else files.put(r, k);
        }
    }

    private DocumentFile ensureDir(Map<String, DocumentFile> dirs, String rel) throws IOException {
        DocumentFile d = dirs.get(rel);
        if (d != null) return d;
        int k = rel.lastIndexOf('/');
        DocumentFile parent = ensureDir(dirs, k < 0 ? "" : rel.substring(0, k));
        String n = k < 0 ? rel : rel.substring(k + 1);
        DocumentFile ex = parent.findFile(n);
        d = ex != null && ex.isDirectory() ? ex : parent.createDirectory(n);
        if (d == null) throw new NoRetry("Ordner auf dem Handy nicht anlegbar: " + rel);
        dirs.put(rel, d);
        return d;
    }

    @PluginMethod
    public void sync(final PluginCall call) {
        final String tree = call.getString("tree", "");
        final String remote = call.getString("remote", "/");
        final boolean down = !"up".equals(call.getString("mode", "down"));
        final String id = call.getString("id", "sync");
        final int par = call.getInt("par", 3);
        cancel = false;
        xferRun(call, new Job() {
            public JSObject run() throws Exception {
                String title = down ? "Abgleich PS5 → Handy" : "Abgleich Handy → PS5";
                xStart(title);
                boolean ok = false;
                try {
                    DocumentFile root = DocumentFile.fromTreeUri(getContext(), Uri.parse(tree));
                    if (root == null || !root.canRead()) throw new NoRetry("Der Ordner auf dem Handy ist nicht mehr erreichbar. Bitte den Abgleich neu einrichten.");
                    TransferService.update(getContext(), "xfer", title, "Vergleiche …", -1);
                    final Map<String, DocumentFile> lf = new HashMap<>();
                    final Map<String, DocumentFile> ld = new HashMap<>();
                    mapTree(root, "", lf, ld);
                    List<Entry> rf = new ArrayList<>();
                    List<String> rd = new ArrayList<>();
                    Conn walker = new Conn();
                    try {
                        FTPClient f = walker.get();
                        if (!f.changeWorkingDirectory(remote)) {
                            if (down) throw new NoRetry("Ordner auf der PS5 nicht gefunden: " + remote);
                            mkdirs(f, remote, new HashSet<String>());
                        }
                        walk(f, remote, "", rf, rd);
                        if (!down) {
                            // fehlende Ordner auf der PS5 anlegen
                            Set<String> have = new HashSet<>(rd);
                            Set<String> made = new HashSet<>();
                            for (String r : ld.keySet()) if (!r.isEmpty() && !have.contains(r)) mkdirs(f, join(remote, r), made);
                        }
                    } finally {
                        walker.drop();
                    }
                    List<Task> tasks = new ArrayList<>();
                    long total = 0;
                    int skipped = 0;
                    final Prog[] pp = new Prog[1];
                    if (down) {
                        for (final Entry e : rf) {
                            final String rel = e.sub.isEmpty() ? e.name : e.sub + "/" + e.name;
                            DocumentFile have = lf.get(rel);
                            if (have != null && have.length() == e.size) { skipped++; continue; }
                            total += Math.max(0, e.size);
                            final DocumentFile parent = ensureDir(ld, e.sub);
                            final DocumentFile old = have;
                            tasks.add(new Task() {
                                public void run(Conn c) throws IOException {
                                    if (old != null) old.delete();
                                    DocumentFile nf = parent.createFile("application/octet-stream", e.name);
                                    if (nf == null) throw new NoRetry(e.name + ": auf dem Handy nicht anlegbar");
                                    Out o = new Out();
                                    o.doc = nf;
                                    o.os = getContext().getContentResolver().openOutputStream(nf.getUri(), "w");
                                    boolean good = false;
                                    try {
                                        downloadOne(c, e, o, pp[0]);
                                        good = true;
                                    } finally {
                                        finishOut(o, good);
                                    }
                                }
                            });
                        }
                    } else {
                        Map<String, Long> rs = new HashMap<>();
                        for (Entry e : rf) rs.put(e.sub.isEmpty() ? e.name : e.sub + "/" + e.name, e.size);
                        for (Map.Entry<String, DocumentFile> me : lf.entrySet()) {
                            final String rel = me.getKey();
                            final DocumentFile df = me.getValue();
                            Long rsz = rs.get(rel);
                            if (rsz != null && rsz == df.length()) { skipped++; continue; }
                            total += df.length();
                            final String to = join(remote, rel);
                            final String name = df.getName();
                            tasks.add(new Task() {
                                public void run(Conn c) throws IOException {
                                    uploadOne(c, df.getUri(), to, name, pp[0]);
                                }
                            });
                        }
                    }
                    pp[0] = new Prog(id, title, total, tasks.size());
                    List<String> failed = new ArrayList<>();
                    runAll(tasks, par, failed);
                    pp[0].emit(0, true);
                    JSObject r = result(tasks.size() - failed.size(), pp[0].done.get(), failed);
                    r.put("skipped", skipped);
                    ok = true;
                    xStop("Abgleich fertig", (tasks.size() - failed.size()) + " übertragen, " + skipped + " unverändert · " + mb(pp[0].done.get()));
                    return r;
                } finally {
                    if (!ok) xStop(cancel ? null : "Abgleich fehlgeschlagen", "Öffne Fox PS5 für Details");
                }
            }
        });
    }

    // ---------- Link aus dem Internet direkt auf die PS5 (das Handy leitet nur weiter) ----------
    private static final String UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Mobile Safari/537.36 FoxPS5";

    private static class UrlInfo {
        String url, name, type;
        long size = -1;
        boolean ranges, html;
    }

    private static java.net.HttpURLConnection openHttp(String url, String range) throws IOException {
        String u = url;
        for (int hop = 0; hop < 10; hop++) {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept", "*/*");
            c.setRequestProperty("Accept-Encoding", "identity");
            if (range != null) c.setRequestProperty("Range", "bytes=" + range);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                u = new java.net.URL(new java.net.URL(u), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            return c;
        }
        throw new NoRetry("Zu viele Weiterleitungen.");
    }

    private static String nameFrom(String disp, String url) {
        if (disp != null) {
            java.util.regex.Matcher m = Pattern.compile("(?i)filename\\*=(?:UTF-8'')?\"?([^\";]+)").matcher(disp);
            if (m.find()) { try { return java.net.URLDecoder.decode(m.group(1), "UTF-8"); } catch (Exception ignored) { } }
            m = Pattern.compile("(?i)filename=\"?([^\";]+)").matcher(disp);
            if (m.find()) return m.group(1).trim();
        }
        try {
            String p = new java.net.URL(url).getPath();
            String n = p.substring(p.lastIndexOf('/') + 1);
            n = java.net.URLDecoder.decode(n, "UTF-8");
            if (!n.isEmpty()) return n;
        } catch (Exception ignored) { }
        return "download.bin";
    }

    private static UrlInfo probeUrl(String url) throws IOException {
        if (!url.matches("(?i)^https?://.+")) throw new NoRetry("Das ist kein gültiger Link (muss mit http:// oder https:// beginnen).");
        java.net.HttpURLConnection c;
        try {
            c = openHttp(url, "0-0");
        } catch (java.net.UnknownHostException e) {
            throw new NoRetry("Adresse nicht gefunden. Ist das Handy online?");
        }
        try {
            int code = c.getResponseCode();
            UrlInfo i = new UrlInfo();
            i.url = c.getURL().toString();
            if (code == 404) throw new NoRetry("Datei nicht gefunden (404).");
            if (code == 403 || code == 401) throw new NoRetry("Zugriff verweigert (" + code + "). Der Link ist evtl. abgelaufen oder braucht eine Anmeldung.");
            if (code >= 400) throw new NoRetry("Der Server meldet Fehler " + code + ".");
            i.type = c.getContentType() == null ? "" : c.getContentType();
            i.html = i.type.toLowerCase(java.util.Locale.ROOT).startsWith("text/html");
            String cr = c.getHeaderField("Content-Range");
            if (code == 206 && cr != null && cr.contains("/")) {
                i.ranges = true;
                try { i.size = Long.parseLong(cr.substring(cr.lastIndexOf('/') + 1).trim()); } catch (Exception ignored) { }
            } else {
                i.size = c.getContentLengthLong();
                i.ranges = "bytes".equalsIgnoreCase(c.getHeaderField("Accept-Ranges"));
            }
            i.name = safe(nameFrom(c.getHeaderField("Content-Disposition"), i.url));
            return i;
        } finally {
            c.disconnect();
        }
    }

    @PluginMethod
    public void urlInfo(final PluginCall call) {
        final String url = call.getString("url", "").trim();
        misc.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    UrlInfo i = probeUrl(url);
                    JSObject o = new JSObject();
                    o.put("url", i.url);
                    o.put("name", i.name);
                    o.put("size", i.size);
                    o.put("ranges", i.ranges);
                    o.put("html", i.html);
                    o.put("type", i.type);
                    call.resolve(o);
                } catch (Exception e) {
                    call.reject(msg(e));
                }
            }
        });
    }

    // Tempo-Begrenzung (Bytes pro Sekunde, 0 = aus)
    private static class Limiter {
        final long bps;
        long t0 = System.currentTimeMillis(), n;
        Limiter(long bps) { this.bps = bps; }
        void take(int k) throws Abort {
            if (bps <= 0) return;
            n += k;
            long should = n * 1000 / bps, el = System.currentTimeMillis() - t0;
            if (should > el) sleepCancel(should - el);
        }
    }

    private static byte[] fetchRange(String url, long a, long b) throws IOException {
        int tries = 0;
        while (true) {
            java.net.HttpURLConnection c = null;
            try {
                c = openHttp(url, a + "-" + b);
                if (c.getResponseCode() != 206) throw new NoRetry("Der Server unterstützt keine Teilstücke mehr (" + c.getResponseCode() + ").");
                int len = (int) (b - a + 1);
                byte[] buf = new byte[len];
                InputStream in = c.getInputStream();
                int off = 0, r;
                while (off < len && (r = in.read(buf, off, len - off)) != -1) {
                    if (cancel) throw new Abort();
                    off += r;
                }
                in.close();
                if (off != len) throw new IOException("Teilstück unvollständig");
                return buf;
            } catch (Abort | NoRetry x) {
                throw x;
            } catch (IOException e) {
                if (++tries > 4) throw e;
                sleepCancel(1000L * tries);
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }

    // Ab 'start' laden und in den offenen FTP-Strom schreiben
    private void pump(final UrlInfo info, long start, OutputStream out, Prog p, int conns, Limiter lim) throws IOException {
        if (info.ranges && info.size > 0 && conns > 1) {
            final long chunk = conns > 8 ? 2L * 1048576 : 4L * 1048576;
            ExecutorService pool = Executors.newFixedThreadPool(conns);
            ArrayDeque<java.util.concurrent.Future<byte[]>> win = new ArrayDeque<>();
            long next = start;
            try {
                while (next < info.size || !win.isEmpty()) {
                    while (next < info.size && win.size() < conns + 2) {
                        final long a = next, b = Math.min(info.size, next + chunk) - 1;
                        win.add(pool.submit(new java.util.concurrent.Callable<byte[]>() {
                            public byte[] call() throws Exception { return fetchRange(info.url, a, b); }
                        }));
                        next = b + 1;
                    }
                    byte[] data;
                    try {
                        data = win.poll().get();
                    } catch (java.util.concurrent.ExecutionException ee) {
                        Throwable t = ee.getCause();
                        if (t instanceof IOException) throw (IOException) t;
                        throw new IOException(String.valueOf(t));
                    } catch (InterruptedException ie) {
                        throw new Abort();
                    }
                    for (int off = 0; off < data.length; off += 65536) {
                        if (cancel) throw new Abort();
                        int k = Math.min(65536, data.length - off);
                        out.write(data, off, k);
                        p.add(k, info.name);
                        lim.take(k);
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        } else {
            java.net.HttpURLConnection c = openHttp(info.url, start > 0 ? start + "-" : null);
            try {
                int code = c.getResponseCode();
                if (start > 0 && code != 206) throw new NoRetry("Der Server kann nicht fortsetzen (" + code + ").");
                if (code >= 400) throw new NoRetry("Der Server meldet Fehler " + code + ".");
                InputStream in = c.getInputStream();
                byte[] buf = new byte[65536];
                int r;
                long got = 0;
                while ((r = in.read(buf)) != -1) {
                    if (cancel) throw new Abort();
                    out.write(buf, 0, r);
                    got += r;
                    p.add(r, info.name);
                    lim.take(r);
                }
                in.close();
                if (info.size > 0 && start + got < info.size) throw new IOException("Verbindung abgerissen (" + mb(start + got) + " von " + mb(info.size) + ")");
            } finally {
                c.disconnect();
            }
        }
    }

    @PluginMethod
    public void urlToPs5(final PluginCall call) {
        final String url = call.getString("url", "").trim();
        final String dir = call.getString("dir", "/");
        final String wantName = call.getString("name", "");
        final int conns = Math.max(1, Math.min(16, call.getInt("conns", 8)));
        final long limit = (long) (call.getDouble("limit", 0.0) * 1048576);
        final String id = call.getString("id", "url");
        cancel = false;
        xferRun(call, new Job() {
            public JSObject run() throws Exception {
                xStart("Link → PS5");
                boolean ok = false;
                Conn c = new Conn();
                String[] rem = {null};
                try {
                    UrlInfo info = probeUrl(url);
                    if (info.html) throw new NoRetry("Der Link führt zu einer Webseite, nicht zu einer Datei. Füge einen direkten Download-Link ein (er endet meist auf den Dateinamen).");
                    if (wantName != null && !wantName.trim().isEmpty()) info.name = safe(wantName.trim());
                    String remote = join(dir, info.name);
                    rem[0] = remote;
                    Prog p = new Prog(id, "Link → PS5", Math.max(0, info.size), 1);
                    Limiter lim = new Limiter(limit);
                    long start = 0;
                    int tries = 0;
                    while (true) {
                        OutputStream out = null;
                        try {
                            FTPClient f = c.get();
                            if (start > 0) {
                                long s = remoteSize(f, remote);
                                if (s >= 0 && s <= start) { p.done.addAndGet(s - start); start = s; }
                                else if (s > start) { p.done.set(0); start = 0; }
                            }
                            out = start > 0 ? f.appendFileStream(remote) : f.storeFileStream(remote);
                            if (out == null) throw new NoRetry("Die PS5 nimmt die Datei nicht an (" + reply(f) + ")");
                            pump(info, start, out, p, conns, lim);
                            out.close();
                            out = null;
                            if (!f.completePendingCommand()) throw new IOException("Übertragung zur PS5 unvollständig");
                            break;
                        } catch (Abort | NoRetry x) {
                            throw x;
                        } catch (IOException e) {
                            if (out != null) { try { out.close(); } catch (Exception ignored) { } }
                            c.drop();
                            if (++tries > 8) throw e;
                            p.emit(tries, true);
                            sleepCancel(2000L * tries);
                            if (info.ranges) {
                                start = p.done.get();
                                try { UrlInfo again = probeUrl(url); info.url = again.url; } catch (Exception ignored) { }
                            } else {
                                p.done.set(0);
                                start = 0;
                            }
                        }
                    }
                    p.finished.incrementAndGet();
                    p.emit(0, true);
                    JSObject r = result(1, p.done.get(), new ArrayList<String>());
                    r.put("name", info.name);
                    r.put("path", remote);
                    ok = true;
                    xStop("Fertig auf der PS5", info.name + " · " + mb(p.done.get()));
                    return r;
                } finally {
                    c.drop();
                    if (!ok) {
                        if (cancel) {
                            // halbe Datei auf der PS5 aufraeumen
                            if (rem[0] != null) { try { Conn d = new Conn(); d.get().deleteFile(rem[0]); d.drop(); } catch (Exception ignored) { } }
                        }
                        xStop(cancel ? null : "Link-Download fehlgeschlagen", "Öffne Fox PS5 für Details");
                    }
                }
            }
        });
    }

    // Links aus "Teilen" (Text) herausziehen
    private static JSArray linksOf(Intent i) {
        if (i == null || !Intent.ACTION_SEND.equals(i.getAction())) return null;
        if (i.getParcelableExtra(Intent.EXTRA_STREAM) != null) return null;
        String t = i.getStringExtra(Intent.EXTRA_TEXT);
        if (t == null) return null;
        java.util.regex.Matcher m = Pattern.compile("https?://\\S+").matcher(t);
        JSArray a = new JSArray();
        while (m.find()) a.put(m.group());
        if (a.length() == 0) return null;
        i.setAction(null);
        return a;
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
        o.put("action", pendingAction);
        o.put("links", pendingLinks == null ? new JSArray() : pendingLinks);
        pendingLinks = null;
        pendingShared = null;
        pendingAction = null;
        call.resolve(o);
    }

    @PluginMethod
    public void sharedToPayload(PluginCall call) {
        String name = safe(call.getString("name", ""));
        File from = new File(sharedDir(), name), to = new File(payDir(), name);
        try {
            copyFile(from, to);
            call.resolve();
        } catch (Exception e) {
            call.reject("Konnte nicht übernommen werden: " + msg(e));
        }
    }

    private static void copyFile(File from, File to) throws IOException {
        InputStream in = new FileInputStream(from);
        OutputStream out = new FileOutputStream(to);
        byte[] b = new byte[65536];
        int r;
        while ((r = in.read(b)) != -1) out.write(b, 0, r);
        out.close();
        in.close();
    }

    // ---------- App-Kuerzel auf dem Startbildschirm ----------
    @PluginMethod
    public void setShortcuts(PluginCall call) {
        try {
            Context ctx = getContext();
            JSArray items = call.getArray("items", new JSArray());
            List<ShortcutInfoCompat> list = new ArrayList<>();
            IconCompat icon = IconCompat.createWithResource(ctx, ctx.getApplicationInfo().icon);
            for (int i = 0; i < items.length() && i < 4; i++) {
                JSONObject it = items.getJSONObject(i);
                Intent in = new Intent(ctx, getActivity().getClass());
                in.setAction(Intent.ACTION_VIEW);
                in.setData(Uri.parse("foxps5://" + it.getString("action")));
                in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                String label = it.getString("label");
                list.add(new ShortcutInfoCompat.Builder(ctx, it.getString("action"))
                        .setShortLabel(label.length() > 24 ? label.substring(0, 24) : label)
                        .setLongLabel(label)
                        .setIcon(icon)
                        .setIntent(in)
                        .build());
            }
            ShortcutManagerCompat.setDynamicShortcuts(ctx, list);
            call.resolve();
        } catch (Exception e) {
            call.reject(msg(e));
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

    private long sendFile(String host, int port, File f) throws IOException {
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
            return n;
        } finally {
            try { s.close(); } catch (Exception ignored) { }
        }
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
                try {
                    JSObject o = new JSObject();
                    o.put("bytes", sendFile(host, port, f));
                    call.resolve(o);
                } catch (Exception e) {
                    call.reject(msg(e));
                }
            }
        });
    }

    // ---------- Autostart: Kette senden, sobald die PS5 (Loader) auftaucht ----------
    @PluginMethod
    public void watchStart(final PluginCall call) {
        final String host = call.getString("host", "").trim();
        final int port = call.getInt("port", 9021);
        final int pause = call.getInt("pause", 5);
        final boolean bg = Boolean.TRUE.equals(call.getBoolean("bg", false));
        final JSArray names = call.getArray("names", new JSArray());
        stopWatch();
        if (host.isEmpty() || names.length() == 0) { call.reject("IP und Payload-Kette nötig."); return; }
        if (bg) TransferService.start(getContext(), "watch", "Autostart aktiv", "Wartet auf die PS5 (" + host + ")");
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                Thread me = Thread.currentThread();
                boolean was = portOpen(host, port, 1500);
                watchEvent("state", was ? "PS5 ist schon da – die Kette wird beim nächsten Start gesendet." : "Wartet auf die PS5 …", 0);
                while (watchThread == me) {
                    try { Thread.sleep(6000); } catch (InterruptedException e) { break; }
                    if (watchThread != me) break;
                    boolean now = portOpen(host, port, 1500);
                    if (now && !was) {
                        try { Thread.sleep(3000); } catch (InterruptedException e) { break; }
                        int sent = 0;
                        String err = null;
                        for (int i = 0; i < names.length(); i++) {
                            if (watchThread != me) break;
                            try {
                                File f = new File(payDir(), safe(names.getString(i)));
                                watchEvent("sending", "Sende " + f.getName() + " …", sent);
                                sendFile(host, port, f);
                                sent++;
                                if (i < names.length() - 1) Thread.sleep(pause * 1000L);
                            } catch (Exception e) {
                                err = msg(e);
                                break;
                            }
                        }
                        String text = err == null ? sent + " Payload" + (sent == 1 ? "" : "s") + " an " + host + " gesendet" : "Gestoppt nach " + sent + ": " + err;
                        watchEvent(err == null ? "sent" : "error", text, sent);
                        TransferService.note(getContext(), TransferService.ID_DONE, "Autostart", text);
                    }
                    was = now;
                }
            }
        }, "FoxPS5-watch");
        watchThread = t;
        t.start();
        call.resolve();
    }

    private void watchEvent(String type, String text, int sent) {
        JSObject o = new JSObject();
        o.put("type", type);
        o.put("text", text);
        o.put("sent", sent);
        notifyListeners("watch", o);
    }

    private void stopWatch() {
        Thread t = watchThread;
        watchThread = null;
        if (t != null) t.interrupt();
        TransferService.stop(getContext(), "watch");
    }

    @PluginMethod
    public void watchStop(PluginCall call) {
        stopWatch();
        call.resolve();
    }

    // ---------- Systemprotokoll (klog) mitlesen ----------
    @PluginMethod
    public void klogStart(final PluginCall call) {
        final String host = call.getString("host", "").trim();
        final int port = call.getInt("port", 9081);
        klogAlarm = Boolean.TRUE.equals(call.getBoolean("alarm", false));
        final boolean bg = Boolean.TRUE.equals(call.getBoolean("bg", false));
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
                    if (bg) TransferService.start(getContext(), "klog", "Systemprotokoll läuft", host + ":" + port);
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
                            if (klogAlarm && BAD.matcher(line).find()) alarm(line);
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
                    TransferService.stop(getContext(), "klog");
                    if (mine) {
                        klogSock = null;
                        if (started) {
                            JSObject o = new JSObject();
                            o.put("on", false);
                            o.put("error", err == null ? "Die PS5 hat die Verbindung beendet." : err);
                            notifyListeners("klogState", o);
                        }
                    }
                }
            }
        });
    }

    private void alarm(String line) {
        long now = System.currentTimeMillis();
        if (now - lastAlarm < 20000) return;
        lastAlarm = now;
        JSObject o = new JSObject();
        o.put("line", line);
        notifyListeners("klogAlarm", o);
        if (!visible) TransferService.note(getContext(), TransferService.ID_ALARM, "Fehler im PS5-Protokoll", line.length() > 300 ? line.substring(0, 300) : line);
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
        TransferService.stop(getContext(), "klog");
        call.resolve();
    }

    @PluginMethod
    public void klogSetAlarm(PluginCall call) {
        klogAlarm = Boolean.TRUE.equals(call.getBoolean("alarm", false));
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
