package de.foxps5.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.core.app.NotificationCompat;

import java.util.LinkedHashMap;
import java.util.Map;

// Haelt Fox PS5 im Hintergrund am Leben: fuer Uebertragungen ("xfer"), den Autostart-Waechter ("watch")
// und das Systemprotokoll ("klog"). Jede Aufgabe meldet sich mit ihrem Kennwort an und ab.
public class TransferService extends Service {

    static final String CH = "fox_ps5_transfer";
    static final String CH_DONE = "fox_ps5_done";
    static final int ID = 4711;
    static final int ID_DONE = 4712;
    static final int ID_ALARM = 4713;

    private PowerManager.WakeLock wl;
    private WifiManager.WifiLock wfl;
    private static volatile boolean running;
    private static final Map<String, String[]> users = new LinkedHashMap<>();

    static void channels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (nm.getNotificationChannel(CH) == null) {
            NotificationChannel ch = new NotificationChannel(CH, "Läuft im Hintergrund", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(CH_DONE) == null) {
            nm.createNotificationChannel(new NotificationChannel(CH_DONE, "Meldungen", NotificationManager.IMPORTANCE_DEFAULT));
        }
    }

    private static PendingIntent openApp(Context c) {
        Intent i = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        if (i == null) i = new Intent();
        i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(c, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static synchronized String topTag() {
        if (users.containsKey("xfer")) return "xfer";
        for (String k : users.keySet()) return k;
        return null;
    }

    static synchronized Notification build(Context c) {
        channels(c);
        String tag = topTag();
        String[] v = tag == null ? new String[]{"Fox PS5", "", "-1"} : users.get(tag);
        int pct = Integer.parseInt(v[2]);
        NotificationCompat.Builder b = new NotificationCompat.Builder(c, CH)
                .setSmallIcon("xfer".equals(tag) ? android.R.drawable.stat_sys_download : android.R.drawable.stat_notify_sync_noanim)
                .setContentTitle(v[0])
                .setContentText(v[1])
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setContentIntent(openApp(c));
        if ("xfer".equals(tag)) {
            b.setProgress(100, Math.max(0, pct), pct < 0);
            Intent ci = new Intent(c, TransferService.class).setAction("cancel");
            b.addAction(0, "Abbrechen", PendingIntent.getService(c, 1, ci, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        }
        if (users.size() > 1) b.setSubText((users.size() - 1) + " weitere Aufgabe" + (users.size() > 2 ? "n" : ""));
        return b.build();
    }

    private static void kick(Context c) {
        Intent i = new Intent(c, TransferService.class).setAction("start");
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Exception ignored) { }
    }

    static void start(Context c, String tag, String title, String text) {
        synchronized (TransferService.class) {
            users.put(tag, new String[]{title, text == null ? "" : text, "-1"});
        }
        kick(c);
    }

    static void update(Context c, String tag, String title, String text, int pct) {
        synchronized (TransferService.class) {
            if (!users.containsKey(tag)) return;
            users.put(tag, new String[]{title, text, String.valueOf(pct)});
        }
        if (!running) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            try { nm.notify(ID, build(c)); } catch (Exception ignored) { }
        }
    }

    static void stop(Context c, String tag) {
        boolean empty;
        synchronized (TransferService.class) {
            users.remove(tag);
            empty = users.isEmpty();
        }
        if (empty) {
            try { c.stopService(new Intent(c, TransferService.class)); } catch (Exception ignored) { }
        } else if (running) {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                try { nm.notify(ID, build(c)); } catch (Exception ignored) { }
            }
        }
    }

    static boolean has(String tag) {
        synchronized (TransferService.class) { return users.containsKey(tag); }
    }

    static void note(Context c, int id, String title, String text) {
        channels(c);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        try {
            nm.notify(id, new NotificationCompat.Builder(c, CH_DONE)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                    .setAutoCancel(true)
                    .setContentIntent(openApp(c))
                    .build());
        } catch (Exception ignored) { }
    }

    static void done(Context c, String title, String text) { note(c, ID_DONE, title, text); }

    private int type() {
        if (Build.VERSION.SDK_INT >= 34 && !has("xfer")) return ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
        return Build.VERSION.SDK_INT >= 29 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC : 0;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "cancel".equals(intent.getAction())) {
            PS5Plugin.cancel = true;
            return START_NOT_STICKY;
        }
        boolean empty;
        synchronized (TransferService.class) { empty = users.isEmpty(); }
        if (empty) {
            stopSelf();
            return START_NOT_STICKY;
        }
        Notification n = build(this);
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, type());
            else startForeground(ID, n);
            running = true;
        } catch (Exception e) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            if (wl == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FoxPS5:bg");
                wl.acquire(12 * 3600 * 1000L);
            }
            if (wfl == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                wfl = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FoxPS5:wifi");
                wfl.acquire();
            }
        } catch (Exception ignored) { }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Exception ignored) { }
        try { if (wfl != null && wfl.isHeld()) wfl.release(); } catch (Exception ignored) { }
        wl = null;
        wfl = null;
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
