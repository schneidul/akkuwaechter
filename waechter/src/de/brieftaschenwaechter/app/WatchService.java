package de.brieftaschenwaechter.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.BatteryManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.net.wifi.WifiManager;
import android.app.AlarmManager;

import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Die eigentliche Wache. Läuft als Vordergrunddienst mit Wakelock weiter,
 * auch wenn der Bildschirm aus ist oder eine andere App offen ist.
 */
public class WatchService extends Service implements SensorEventListener {
    interface Listener {
        void onWatchState();
        void onWatchTrigger(long t, String reason);
    }

    static volatile WatchService inst;
    static volatile Listener listener;

    private static final float[] ACC_THR = {0.5f, 0.18f, 0.07f};
    private static final float[] GYRO_THR = {0.25f, 0.08f, 0.035f};
    private static final float[] TILT_DEG = {12f, 5f, 2.5f};
    private static final float[] LIGHT_THR = {40f, 15f, 5f};
    private static final int NOTE_ID = 7;

    private final Handler h = new Handler(Looper.getMainLooper());
    private SensorManager sm;
    private PowerManager.WakeLock lock;
    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock mcLock;
    private PendingIntent kickPi;
    private Siren siren;

    volatile boolean pending, calibrating, armed, alarming;
    volatile long armAt, armedSince, lastTrigger;
    volatile int events;
    private int sens = 1;
    private boolean loud = true;
    private String topic = "";
    private String lastReason = "";
    private volatile DatagramSocket cmdSock;
    private volatile boolean cmdRunning;
    private long lastCmdTs;
    private int lowWarned = 100;

    /** Schickt alle 10 Minuten Akkustand und Zustand ans Handy / an den Mac. */
    private final Runnable heartbeat = new Runnable() {
        public void run() {
            sendStatus();
            h.postDelayed(this, 10L * 60 * 1000);
        }
    };

    /** Weckt das Gerät auch im Tiefschlaf etwa alle 9 Minuten kurz auf (Lebenszeichen). */
    private void scheduleKick() {
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            Intent i = new Intent(this, WatchService.class).setAction("KICK");
            kickPi = PendingIntent.getService(this, 3, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, android.os.SystemClock.elapsedRealtime() + 9L * 60 * 1000, kickPi);
        } catch (Exception ignored) { }
    }

    private void cancelKick() {
        try {
            if (kickPi != null) ((AlarmManager) getSystemService(Context.ALARM_SERVICE)).cancel(kickPi);
        } catch (Exception ignored) { }
    }

    private void sendStatus() {
        sendStatus(alarming ? "alarm" : armed ? "armed" : (pending || calibrating) ? "pending" : "off");
    }

    private void sendStatus(String state) {
        int pct = -1;
        boolean chg = false;
        try {
            Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b != null) {
                int lv = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), sc = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int st = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                if (lv >= 0 && sc > 0) pct = Math.round(lv * 100f / sc);
                chg = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
                        || b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
            }
        } catch (Exception ignored) { }
        Lan.send(this, topic, "status", pct + ";" + (chg ? 1 : 0) + ";" + state + ";" + events);
        if (chg) { lowWarned = 100; return; }
        if (pct >= 0 && !"off".equals(state)) {
            int lvl = pct <= 10 ? 10 : pct <= 20 ? 20 : 100;
            if (lvl < lowWarned) {
                lowWarned = lvl;
                String msg = "Tablet-Akku nur noch " + pct + " % – bitte ans Ladekabel";
                Lan.send(this, topic, "lowbat", msg);
                push(this, topic, msg);
            }
        }
    }

    private float[] avg, grav0;
    private float accNoise, gyroNoise, prox0 = -1, light0 = -1, lastProx = -1, lastLux = -1;

    private final Runnable startCalibration = new Runnable() {
        public void run() {
            pending = false;
            calibrating = true;
            avg = null; grav0 = null; accNoise = 0; gyroNoise = 0; prox0 = -1; light0 = -1;
            register();
            h.postDelayed(finishCalibration, 3000);
            notifyState();
        }
    };

    private final Runnable finishCalibration = new Runnable() {
        public void run() {
            calibrating = false;
            armed = true;
            armedSince = System.currentTimeMillis();
            events = 0;
            if (avg != null) grav0 = avg.clone();
            if (lastProx >= 0) prox0 = lastProx;
            if (lastLux >= 0) light0 = lastLux;
            Store.log(WatchService.this, "arm", "Wache gestartet");
            sendStatus();
            updateNotification();
            notifyState();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel quiet = new NotificationChannel("wache", "Wache aktiv", NotificationManager.IMPORTANCE_LOW);
            NotificationChannel loudCh = new NotificationChannel("alarm", "Alarm", NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(quiet);
            nm.createNotificationChannel(loudCh);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if ("KICK".equals(intent.getAction())) {
            if (pending || calibrating || armed) {
                if (armed) register();
                sendStatus();
                scheduleKick();
            }
            return START_NOT_STICKY;
        }
        sens = Math.max(0, Math.min(2, intent.getIntExtra("sens", 1)));
        loud = intent.getBooleanExtra("loud", true);
        String tp = intent.getStringExtra("topic");
        topic = tp == null ? "" : tp.trim();
        int delay = Math.max(5, Math.min(300, intent.getIntExtra("delay", 20)));

        h.removeCallbacks(startCalibration);
        h.removeCallbacks(finishCalibration);
        sm.unregisterListener(this);
        if (siren != null) siren.stop();
        calibrating = false; armed = false; alarming = false;
        pending = true;
        armAt = System.currentTimeMillis() + delay * 1000L;

        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTE_ID, n);
        }
        if (lock == null) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "waechter:wache");
            lock.setReferenceCounted(false);
        }
        if (!lock.isHeld()) lock.acquire();
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifiLock == null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "waechter:wlan");
                wifiLock.setReferenceCounted(false);
            }
            if (!wifiLock.isHeld()) wifiLock.acquire();
            if (mcLock == null) {
                mcLock = wm.createMulticastLock("waechter:befehle");
                mcLock.setReferenceCounted(false);
            }
            if (!mcLock.isHeld()) mcLock.acquire();
        } catch (Exception ignored) { }
        scheduleKick();
        h.postDelayed(startCalibration, delay * 1000L);
        if (!cmdRunning) listenForCommands();
        h.removeCallbacks(heartbeat);
        h.post(heartbeat);
        notifyState();
        return START_NOT_STICKY;
    }

    private void register() {
        sm.unregisterListener(this);
        Sensor acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true);
        if (acc == null) acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        Sensor gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        Sensor prox = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY);
        Sensor light = sm.getDefaultSensor(Sensor.TYPE_LIGHT);
        if (acc != null) sm.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME, h);
        if (gyro != null) sm.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME, h);
        if (prox != null) sm.registerListener(this, prox, SensorManager.SENSOR_DELAY_NORMAL, h);
        if (light != null) sm.registerListener(this, light, SensorManager.SENSOR_DELAY_NORMAL, h);
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (!calibrating && !armed) return;
        int t = e.sensor.getType();
        float[] v = e.values;
        if (t == Sensor.TYPE_ACCELEROMETER) {
            if (avg == null) { avg = v.clone(); return; }
            float dx = v[0] - avg[0], dy = v[1] - avg[1], dz = v[2] - avg[2];
            float d = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            for (int i = 0; i < 3; i++) avg[i] = avg[i] * 0.9f + v[i] * 0.1f;
            if (calibrating) { accNoise = Math.max(accNoise, d); return; }
            if (d > ACC_THR[sens] + accNoise * 1.5f) trigger("Bewegung");
            else if (grav0 != null && angle(avg, grav0) > TILT_DEG[sens]) trigger("Gerät gekippt oder verschoben");
        } else if (t == Sensor.TYPE_GYROSCOPE) {
            float m = (float) Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
            if (calibrating) { gyroNoise = Math.max(gyroNoise, m); return; }
            if (m > GYRO_THR[sens] + gyroNoise * 1.5f) trigger("Bewegung");
        } else if (t == Sensor.TYPE_PROXIMITY) {
            lastProx = v[0];
            if (calibrating) { prox0 = v[0]; return; }
            if (prox0 >= 0 && Math.abs(v[0] - prox0) > 0.5f) {
                trigger(v[0] > prox0 ? "Brieftasche hochgehoben (Sensor frei)" : "Etwas wurde auf das Gerät gelegt");
            }
        } else if (t == Sensor.TYPE_LIGHT) {
            lastLux = v[0];
            if (calibrating) { light0 = Math.max(light0, v[0]); return; }
            if (light0 >= 0 && v[0] > light0 * 2f + LIGHT_THR[sens]) trigger("Licht ging an oder Abdeckung weg");
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    private static float angle(float[] a, float[] b) {
        double dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
        double la = Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
        double lb = Math.sqrt(b[0] * b[0] + b[1] * b[1] + b[2] * b[2]);
        if (la == 0 || lb == 0) return 0;
        double c = Math.max(-1, Math.min(1, dot / (la * lb)));
        return (float) Math.toDegrees(Math.acos(c));
    }

    private void trigger(String reason) {
        long now = System.currentTimeMillis();
        if (now - lastTrigger < 8000) return;
        lastTrigger = now;
        lastReason = reason;
        events++;
        if (avg != null) grav0 = avg.clone();
        if (lastProx >= 0) prox0 = lastProx;
        if (lastLux >= 0) light0 = Math.max(lastLux, light0);
        Store.log(this, "alarm", reason);
        if (loud && !alarming) {
            alarming = true;
            if (siren == null) siren = new Siren(this);
            siren.start(0);
        }
        String time = new SimpleDateFormat("HH:mm:ss", Locale.GERMANY).format(new Date(now));
        push(this, topic, "Achtung: " + reason + " um " + time + " Uhr");
        Lan.send(this, topic, "alarm", reason);
        updateNotification();
        sendStatus();
        Listener l = listener;
        if (l != null) l.onWatchTrigger(now, reason);
        notifyState();
    }

    /** Wartet im WLAN auf "Wache beenden" vom Handy (mit Geheimwort und PIN). */
    private void listenForCommands() {
        cmdRunning = true;
        new Thread(new Runnable() {
            public void run() {
                byte[] buf = new byte[512];
                while (cmdRunning) {
                    try {
                        if (cmdSock == null || cmdSock.isClosed()) {
                            DatagramSocket ds = new DatagramSocket(null);
                            ds.setReuseAddress(true);
                            ds.bind(new InetSocketAddress(Lan.CMD_PORT));
                            cmdSock = ds;
                        }
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        cmdSock.receive(p);
                        String[] f = new String(p.getData(), 0, p.getLength(), "UTF-8").split("\\|", 5);
                        if (f.length < 5 || !Lan.MAGIC.equals(f[0]) || !"disarm".equals(f[3])) continue;
                        String sec = Lan.clean(topic);
                        if (sec.isEmpty() || !sec.equals(f[1])) continue;
                        long ts = Long.parseLong(f[2]);
                        if (ts == lastCmdTs) continue;
                        lastCmdTs = ts;
                        String pin = getSharedPreferences("waechter", MODE_PRIVATE).getString("pin", "");
                        if (pin.length() > 0 && pin.equals(f[4])) {
                            Lan.send(WatchService.this, sec, "off", "Wache am Tablet beendet");
                            h.post(new Runnable() { public void run() { disarm(); } });
                        } else {
                            Store.log(WatchService.this, "info", "Fernabschaltung mit falscher PIN versucht");
                            Lan.send(WatchService.this, sec, "wrongpin", "Falsche PIN – Wache läuft weiter");
                        }
                    } catch (Exception e) {
                        if (!cmdRunning) break;
                        try { if (cmdSock != null) cmdSock.close(); } catch (Exception ignored) { }
                        cmdSock = null;
                        try { Thread.sleep(2000); } catch (InterruptedException ignored) { }
                    }
                }
            }
        }).start();
    }

    private void stopCommands() {
        cmdRunning = false;
        try { if (cmdSock != null) cmdSock.close(); } catch (Exception ignored) { }
        cmdSock = null;
    }

    /** Beendet die Wache (die PIN wird vorher geprüft). */
    void disarm() {
        stopCommands();
        h.removeCallbacks(heartbeat);
        sendStatus("off");
        cancelKick();
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) { }
        try { if (mcLock != null && mcLock.isHeld()) mcLock.release(); } catch (Exception ignored) { }
        h.removeCallbacks(startCalibration);
        h.removeCallbacks(finishCalibration);
        boolean wasActive = armed || calibrating;
        pending = false; calibrating = false; armed = false; alarming = false;
        sm.unregisterListener(this);
        if (siren != null) siren.stop();
        if (wasActive) {
            Store.log(this, "disarm", "Wache beendet" + (events == 1 ? " – 1 Vorfall" : events > 1 ? " – " + events + " Vorfälle" : " – alles ruhig"));
        }
        if (lock != null && lock.isHeld()) lock.release();
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE); else stopForeground(true);
        notifyState();
        stopSelf();
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String title, text;
        boolean urgent = events > 0;
        String hm = new SimpleDateFormat("HH:mm", Locale.GERMANY).format(new Date(armed ? armedSince : System.currentTimeMillis()));
        if (alarming) { title = "ALARM"; text = lastReason + " – zum Beenden öffnen und PIN eingeben"; }
        else if (events > 0) { title = events == 1 ? "1 Vorfall erkannt" : events + " Vorfälle erkannt"; text = "Zuletzt: " + lastReason; }
        else if (armed) { title = "Wache aktiv seit " + hm + " Uhr"; text = "Bildschirm darf ausgehen – der Wächter passt weiter auf."; }
        else { title = "Wache startet gleich"; text = "Brieftasche hinlegen und weggehen."; }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, urgent && loud ? "alarm" : "wache")
                : new Notification.Builder(this);
        b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(!alarming);
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTE_ID, buildNotification());
        } catch (Exception ignored) { }
    }

    private void notifyState() {
        Listener l = listener;
        if (l != null) l.onWatchState();
    }

    static void push(Context c, final String tp, final String msg) {
        if (tp == null || tp.trim().isEmpty()) return;
        new Thread(new Runnable() {
            public void run() {
                try {
                    URL u = new URL("https://ntfy.sh/" + URLEncoder.encode(tp.trim(), "UTF-8"));
                    HttpURLConnection con = (HttpURLConnection) u.openConnection();
                    con.setRequestMethod("POST");
                    con.setDoOutput(true);
                    con.setConnectTimeout(10000);
                    con.setReadTimeout(10000);
                    con.setRequestProperty("Title", "Brieftaschenwaechter");
                    con.setRequestProperty("Priority", "urgent");
                    con.setRequestProperty("Tags", "rotating_light");
                    OutputStream os = con.getOutputStream();
                    os.write(msg.getBytes("UTF-8"));
                    os.close();
                    con.getResponseCode();
                    con.disconnect();
                } catch (Exception ignored) { }
            }
        }).start();
    }

    @Override
    public void onDestroy() {
        stopCommands();
        h.removeCallbacks(heartbeat);
        sm.unregisterListener(this);
        if (siren != null) siren.stop();
        if (lock != null && lock.isHeld()) lock.release();
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) { }
        try { if (mcLock != null && mcLock.isHeld()) mcLock.release(); } catch (Exception ignored) { }
        cancelKick();
        if (inst == this) inst = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
