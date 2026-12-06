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

// Haelt die App waehrend einer Uebertragung am Leben (auch bei ausgeschaltetem Display) und zeigt den Fortschritt.
public class TransferService extends Service {

    static final String CH = "fox_ps5_transfer";
    static final String CH_DONE = "fox_ps5_done";
    static final int ID = 4711;
    static final int ID_DONE = 4712;

    private PowerManager.WakeLock wl;
    private WifiManager.WifiLock wfl;
    private static volatile boolean running;
    private static String lastTitle = "Übertragung", lastText = "";
    private static int lastPct = -1;

    static void channels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (nm.getNotificationChannel(CH) == null) {
            NotificationChannel ch = new NotificationChannel(CH, "Übertragungen", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(CH_DONE) == null) {
            nm.createNotificationChannel(new NotificationChannel(CH_DONE, "Übertragung fertig", NotificationManager.IMPORTANCE_DEFAULT));
        }
    }

    private static PendingIntent openApp(Context c) {
        Intent i = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        if (i == null) i = new Intent();
        i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(c, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static Notification build(Context c, String title, String text, int pct) {
        channels(c);
        Intent ci = new Intent(c, TransferService.class).setAction("cancel");
        PendingIntent cancel = PendingIntent.getService(c, 1, ci, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new NotificationCompat.Builder(c, CH)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setProgress(100, Math.max(0, pct), pct < 0)
                .setContentIntent(openApp(c))
                .addAction(0, "Abbrechen", cancel)
                .build();
    }

    static void start(Context c, String title) {
        lastTitle = title;
        lastText = "Startet …";
        lastPct = -1;
        Intent i = new Intent(c, TransferService.class).setAction("start");
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Exception ignored) { }
    }

    static void update(Context c, String title, String text, int pct) {
        lastTitle = title;
        lastText = text;
        lastPct = pct;
        if (!running) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            try { nm.notify(ID, build(c, title, text, pct)); } catch (Exception ignored) { }
        }
    }

    static void stop(Context c) {
        try { c.stopService(new Intent(c, TransferService.class)); } catch (Exception ignored) { }
    }

    static void done(Context c, String title, String text) {
        channels(c);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        try {
            nm.notify(ID_DONE, new NotificationCompat.Builder(c, CH_DONE)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setAutoCancel(true)
                    .setContentIntent(openApp(c))
                    .build());
        } catch (Exception ignored) { }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "cancel".equals(intent.getAction())) {
            PS5Plugin.cancel = true;
            return START_NOT_STICKY;
        }
        Notification n = build(this, lastTitle, lastText, lastPct);
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else startForeground(ID, n);
            running = true;
        } catch (Exception e) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            if (wl == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FoxPS5:transfer");
                wl.acquire(6 * 3600 * 1000L);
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
