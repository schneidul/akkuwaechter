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
import android.os.Build;
import android.os.IBinder;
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
    private long lastTs = 0;
    private int alarmNo = 100;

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
        } catch (Exception ignored) { }
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (wlock == null) { wlock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "waechter:empfang"); wlock.setReferenceCounted(false); }
            if (!wlock.isHeld()) wlock.acquire();
        } catch (Exception ignored) { }
        if (!running) startListening();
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
                        handle(new String(p.getData(), 0, p.getLength(), "UTF-8"));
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

    private void handle(String msg) {
        String[] p = msg.split("\\|", 5);
        if (p.length < 5 || !Lan.MAGIC.equals(p[0]) || !p[1].equals(secret) || secret.isEmpty()) return;
        long ts;
        try { ts = Long.parseLong(p[2]); } catch (Exception e) { return; }
        if (ts == lastTs) return;
        lastTs = ts;
        String kind = p[3];
        String text = p[4];
        String hm = new SimpleDateFormat("HH:mm:ss", Locale.GERMANY).format(new Date(ts));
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

    void shutdown() {
        running = false;
        try { if (sock != null) sock.close(); } catch (Exception ignored) { }
        try { if (mlock != null && mlock.isHeld()) mlock.release(); } catch (Exception ignored) { }
        try { if (wlock != null && wlock.isHeld()) wlock.release(); } catch (Exception ignored) { }
        getSharedPreferences("waechter", MODE_PRIVATE).edit().putBoolean("receiver", false).apply();
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE); else stopForeground(true);
        stopSelf();
        WatchService.Listener l = WatchService.listener;
        if (l != null) l.onWatchState();
    }

    @Override
    public void onDestroy() {
        running = false;
        try { if (sock != null) sock.close(); } catch (Exception ignored) { }
        if (inst == this) inst = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
