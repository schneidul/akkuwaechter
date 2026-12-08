package de.brieftaschenwaechter.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Läuft auf dem Handy: wartet im WLAN auf Meldungen des Wächters und schlägt Alarm. */
public class ReceiverService extends Service {
    static volatile ReceiverService inst;
    private static final int NOTE_ID = 8;
    private static final String CH_ON = "empfang";
    private static final String CH_ALARM = "empfang_alarm2";

    private volatile boolean running;
    private volatile DatagramSocket sock;
    private String secret = "";
    private WifiManager.MulticastLock mlock;
    private PowerManager.WakeLock wlock;
    private WifiManager.WifiLock wifiLock;
    private long lastTs = 0;
    private int alarmNo = 100;
    private final Handler h = new Handler(Looper.getMainLooper());

    /** Meldet, wenn das Tablet während einer Wache nichts mehr von sich hören lässt. */
    private final Runnable watchdog = new Runnable() {
        public void run() {
            SharedPreferences p = getSharedPreferences("waechter", MODE_PRIVATE);
            long ts = p.getLong("rs_ts", 0);
            String st = p.getString("rs_state", "off");
            if (ts > 0 && !"off".equals(st) && System.currentTimeMillis() - ts > 25L * 60 * 1000 && !p.getBoolean("rs_lost", false)) {
                p.edit().putBoolean("rs_lost", true).apply();
                Store.log(ReceiverService.this, "alarm", "Tablet meldet sich nicht mehr (Akku leer oder WLAN weg?)");
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                nm.notify(alarmNo++, note(CH_ALARM, "Tablet meldet sich nicht mehr", "Akku leer oder WLAN weg? Bitte nachsehen.", true));
                WatchService.Listener l = WatchService.listener;
                if (l != null) l.onWatchState();
            }
            h.postDelayed(this, 30000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(CH_ON, "Empfang aktiv", NotificationManager.IMPORTANCE_LOW));
            NotificationChannel al = new NotificationChannel(CH_ALARM, "Meldung vom Wächter", NotificationManager.IMPORTANCE_HIGH);
            Uri snd = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
            if (snd == null) snd = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            al.setSound(snd, new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            al.enableVibration(true);
            al.setVibrationPattern(new long[]{0, 600, 300, 600, 300, 900});
            al.setBypassDnd(true);
            nm.createNotificationChannel(al);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String s = intent != null ? intent.getStringExtra("secret") : null;
        if (s == null) s = getSharedPreferences("waechter", MODE_PRIVATE).getString("topic", "");
        secret = Lan.clean(s);
        Notification n = note(CH_ON, "Empfang aktiv", "Wartet im WLAN auf Meldungen vom Wächter.", false);
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(NOTE_ID, n);
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (mlock == null) { mlock = wm.createMulticastLock("waechter:empfang"); mlock.setReferenceCounted(false); }
            if (!mlock.isHeld()) mlock.acquire();
            if (wifiLock == null) { wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "waechter:empfang-wlan"); wifiLock.setReferenceCounted(false); }
            if (!wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception ignored) { }
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (wlock == null) { wlock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "waechter:empfang"); wlock.setReferenceCounted(false); }
            if (!wlock.isHeld()) wlock.acquire();
        } catch (Exception ignored) { }
        if (!running) startListening();
        h.removeCallbacks(watchdog);
        h.postDelayed(watchdog, 30000);
        getSharedPreferences("waechter", MODE_PRIVATE).edit().putBoolean("receiver", true).apply();
        WatchService.Listener l = WatchService.listener;
        if (l != null) l.onWatchState();
        return START_STICKY;
    }

    private void startListening() {
        running = true;
        new Thread(new Runnable() {
            public void run() {
                byte[] buf = new byte[1024];
                while (running) {
                    try {
                        if (sock == null || sock.isClosed()) {
                            DatagramSocket ds = new DatagramSocket(null);
                            ds.setReuseAddress(true);
                            ds.setBroadcast(true);
                            ds.bind(new InetSocketAddress(Lan.PORT));
                            sock = ds;
                        }
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        sock.receive(p);
                        handle(new String(p.getData(), 0, p.getLength(), "UTF-8"), p.getAddress());
                    } catch (Exception e) {
                        if (!running) break;
                        try { if (sock != null) sock.close(); } catch (Exception ignored) { }
                        sock = null;
                        try { Thread.sleep(2000); } catch (InterruptedException ignored) { }
                    }
                }
            }
        }).start();
    }

    private void handle(String msg, java.net.InetAddress from) {
        String[] p = msg.split("\\|", 5);
        if (p.length < 5 || !Lan.MAGIC.equals(p[0]) || !p[1].equals(secret) || secret.isEmpty()) return;
        if (from != null) getSharedPreferences("waechter", MODE_PRIVATE).edit().putString("rs_ip", from.getHostAddress()).apply();
        long ts;
        try { ts = Long.parseLong(p[2]); } catch (Exception e) { return; }
        if (ts == lastTs) return;
        lastTs = ts;
        String kind = p[3];
        String text = p[4];
        String hm = new SimpleDateFormat("HH:mm:ss", Locale.GERMANY).format(new Date(ts));
        if ("status".equals(kind)) {
            String[] f = text.split(";");
            if (f.length >= 4) {
                SharedPreferences sp = getSharedPreferences("waechter", MODE_PRIVATE);
                boolean wasLost = sp.getBoolean("rs_lost", false);
                sp.edit().putInt("rs_pct", parseInt(f[0])).putBoolean("rs_chg", "1".equals(f[1]))
                        .putString("rs_state", f[2]).putInt("rs_ev", parseInt(f[3])).putLong("rs_ts", System.currentTimeMillis())
                        .putBoolean("rs_lost", false).apply();
                if (wasLost) Store.log(this, "info", "Tablet ist wieder da");
                String label = "armed".equals(f[2]) ? "Wache aktiv" : "pending".equals(f[2]) ? "Wache startet" : "alarm".equals(f[2]) ? "ALARM" : "Wache beendet";
                NotificationManager nm0 = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                nm0.notify(NOTE_ID, note(CH_ON, "Empfang aktiv", "Tablet: " + f[0] + " %" + ("1".equals(f[1]) ? " (lädt)" : "") + " · " + label, false));
            }
            WatchService.Listener l1 = WatchService.listener;
            if (l1 != null) l1.onWatchState();
            return;
        }
        if ("lowbat".equals(kind)) {
            Store.log(this, "info", text);
            NotificationManager nm1 = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm1.notify(alarmNo++, note(CH_ALARM, "Tablet-Akku fast leer", text, true));
            WatchService.Listener l2 = WatchService.listener;
            if (l2 != null) l2.onWatchState();
            return;
        }
        if ("off".equals(kind) || "wrongpin".equals(kind)) {
            Store.log(this, "info", text);
            NotificationManager q = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            q.notify(9, note(CH_ON, text, "um " + hm + " Uhr", true));
            WatchService.Listener l0 = WatchService.listener;
            if (l0 != null) l0.onWatchState();
            return;
        }
        boolean test = "test".equals(kind);
        Store.log(this, test ? "info" : "alarm", (test ? "Test empfangen: " : "Meldung vom Wächter: ") + text);
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(alarmNo++, note(CH_ALARM, test ? "Test vom Wächter" : "Jemand ist an der Brieftasche!", text + " (" + hm + " Uhr)", true));
        WatchService.Listener l = WatchService.listener;
        if (l != null) l.onWatchState();
    }

    @SuppressWarnings("deprecation")
    private Notification note(String ch, String title, String text, boolean alert) {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, ch) : new Notification.Builder(this);
        b.setSmallIcon(R.mipmap.ic_launcher).setContentTitle(title).setContentText(text).setContentIntent(pi);
        if (alert) {
            b.setAutoCancel(true).setCategory(Notification.CATEGORY_ALARM);
            if (Build.VERSION.SDK_INT < 26) {
                b.setPriority(Notification.PRIORITY_MAX).setDefaults(Notification.DEFAULT_ALL);
            }
        } else {
            b.setOngoing(true);
            if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return -1; }
    }

    void shutdown() {
        h.removeCallbacks(watchdog);
        running = false;
        try { if (sock != null) sock.close(); } catch (Exception ignored) { }
        try { if (mlock != null && mlock.isHeld()) mlock.release(); } catch (Exception ignored) { }
        try { if (wlock != null && wlock.isHeld()) wlock.release(); } catch (Exception ignored) { }
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) { }
        getSharedPreferences("waechter", MODE_PRIVATE).edit().putBoolean("receiver", false).apply();
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE); else stopForeground(true);
        stopSelf();
        WatchService.Listener l = WatchService.listener;
        if (l != null) l.onWatchState();
    }

    @Override
    public void onDestroy() {
        h.removeCallbacks(watchdog);
        running = false;
        try { if (sock != null) sock.close(); } catch (Exception ignored) { }
        if (inst == this) inst = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
