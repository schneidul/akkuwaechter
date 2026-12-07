package de.brieftaschenwaechter.app;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements SensorEventListener {
    private static final float[] ACC_THR = {0.5f, 0.18f, 0.07f};
    private static final float[] GYRO_THR = {0.25f, 0.08f, 0.035f};
    private static final float[] TILT_DEG = {12f, 5f, 2.5f};
    private static final float[] LIGHT_THR = {40f, 15f, 5f};

    private WebView web;
    private SensorManager sm;
    private Sensor acc, gyro, prox, light;
    private SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private volatile boolean pending = false, calibrating = false, armed = false, alarming = false;
    private long armAt = 0, armedSince = 0, lastTrigger = 0;
    private int sens = 1;
    private boolean loud = true;
    private String topic = "";

    private float[] avg = null, grav0 = null;
    private float accNoise = 0, gyroNoise = 0, prox0 = -1, light0 = -1, lastProx = -1, lastLux = -1;
    private int events = 0;
    private Siren siren;

    private final Runnable startCalibration = new Runnable() {
        public void run() {
            pending = false;
            calibrating = true;
            avg = null; grav0 = null; accNoise = 0; gyroNoise = 0; prox0 = -1; light0 = -1;
            register();
            ui.postDelayed(finishCalibration, 3000);
            pushState();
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
            log("arm", "Wache gestartet");
            pushState();
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(0xFF000000);
        getWindow().setNavigationBarColor(0xFF000000);
        prefs = getSharedPreferences("waechter", MODE_PRIVATE);
        sens = prefs.getInt("sens", 1);
        loud = prefs.getBoolean("loud", true);
        topic = prefs.getString("topic", "");
        sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        prox = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY);
        light = sm.getDefaultSensor(Sensor.TYPE_LIGHT);
        web = new WebView(this);
        web.setBackgroundColor(0xFF000000);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient());
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    private void register() {
        sm.unregisterListener(this);
        if (acc != null) sm.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME);
        if (gyro != null) sm.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME);
        if (prox != null) sm.registerListener(this, prox, SensorManager.SENSOR_DELAY_NORMAL);
        if (light != null) sm.registerListener(this, light, SensorManager.SENSOR_DELAY_NORMAL);
    }

    private void setDim(final boolean dim) {
        ui.post(new Runnable() {
            public void run() {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.screenBrightness = dim ? 0.01f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
                getWindow().setAttributes(lp);
            }
        });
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

    private static float angle(float[] a, float[] b) {
        double dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
        double la = Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
        double lb = Math.sqrt(b[0] * b[0] + b[1] * b[1] + b[2] * b[2]);
        if (la == 0 || lb == 0) return 0;
        double c = Math.max(-1, Math.min(1, dot / (la * lb)));
        return (float) Math.toDegrees(Math.acos(c));
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    private void trigger(String reason) {
        long now = System.currentTimeMillis();
        if (now - lastTrigger < 8000) return;
        lastTrigger = now;
        events++;
        if (avg != null) grav0 = avg.clone();
        if (lastProx >= 0) prox0 = lastProx;
        if (lastLux >= 0) light0 = Math.max(lastLux, light0);
        log("alarm", reason);
        if (loud && !alarming) {
            alarming = true;
            setDim(false);
            if (siren == null) siren = new Siren(this);
            siren.start(0);
        }
        String time = new SimpleDateFormat("HH:mm:ss", Locale.GERMANY).format(new Date(now));
        push(topic, "Achtung: " + reason + " um " + time + " Uhr");
        try {
            JSONObject o = new JSONObject();
            o.put("t", now);
            o.put("reason", reason);
            callJs("onTrigger", o.toString());
        } catch (Exception ignored) { }
        pushState();
    }

    private void stopAll() {
        ui.removeCallbacks(startCalibration);
        ui.removeCallbacks(finishCalibration);
        boolean wasActive = armed || calibrating;
        pending = false; calibrating = false; armed = false; alarming = false;
        sm.unregisterListener(this);
        if (siren != null) siren.stop();
        setDim(false);
        if (wasActive) log("disarm", "Wache beendet" + (events == 1 ? " – 1 Vorfall" : events > 1 ? " – " + events + " Vorfälle" : " – alles ruhig"));
        pushState();
    }

    private void push(final String tp, final String msg) {
        if (tp == null || tp.trim().isEmpty()) return;
        new Thread(new Runnable() {
            public void run() {
                try {
                    URL u = new URL("https://ntfy.sh/" + URLEncoder.encode(tp.trim(), "UTF-8"));
                    HttpURLConnection c = (HttpURLConnection) u.openConnection();
                    c.setRequestMethod("POST");
                    c.setDoOutput(true);
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(10000);
                    c.setRequestProperty("Title", "Brieftaschenwaechter");
                    c.setRequestProperty("Priority", "urgent");
                    c.setRequestProperty("Tags", "rotating_light");
                    OutputStream os = c.getOutputStream();
                    os.write(msg.getBytes("UTF-8"));
                    os.close();
                    c.getResponseCode();
                    c.disconnect();
                } catch (Exception ignored) { }
            }
        }).start();
    }

    private File logFile() { return new File(getFilesDir(), "ereignisse.csv"); }

    private synchronized void log(String type, String text) {
        try {
            FileWriter w = new FileWriter(logFile(), true);
            w.write(System.currentTimeMillis() + "|" + type + "|" + text.replace('\n', ' ') + "\n");
            w.close();
        } catch (Exception ignored) { }
    }

    private synchronized String readLog() {
        JSONArray arr = new JSONArray();
        try {
            File f = logFile();
            if (!f.exists()) return "[]";
            List<String> lines = new ArrayList<String>();
            BufferedReader r = new BufferedReader(new FileReader(f));
            String l;
            while ((l = r.readLine()) != null) lines.add(l);
            r.close();
            for (int i = Math.max(0, lines.size() - 200); i < lines.size(); i++) {
                String[] p = lines.get(i).split("\\|", 3);
                if (p.length < 3) continue;
                JSONArray e = new JSONArray();
                e.put(Long.parseLong(p[0]));
                e.put(p[1]);
                e.put(p[2]);
                arr.put(e);
            }
        } catch (Exception ignored) { }
        return arr.toString();
    }

    private String stateJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("pending", pending);
            o.put("calibrating", calibrating);
            o.put("armed", armed);
            o.put("alarming", alarming);
            o.put("armAt", armAt);
            o.put("armedSince", armedSince);
            o.put("events", events);
            o.put("hasPin", prefs.getString("pin", "").length() > 0);
            o.put("sens", sens);
            o.put("loud", loud);
            o.put("topic", topic);
            o.put("delay", prefs.getInt("delay", 20));
            JSONObject s = new JSONObject();
            s.put("acc", acc != null);
            s.put("gyro", gyro != null);
            s.put("prox", prox != null);
            s.put("light", light != null);
            o.put("sensors", s);
        } catch (Exception ignored) { }
        return o.toString();
    }

    private void pushState() { callJs("onState", stateJson()); }

    private void callJs(final String fn, final String json) {
        ui.post(new Runnable() {
            public void run() {
                if (web != null) web.evaluateJavascript("window." + fn + " && " + fn + "(" + JSONObject.quote(json) + ")", null);
            }
        });
    }

    @Override
    public void onBackPressed() {
        if (pending || calibrating || armed) {
            callJs("onBackWhileArmed", "{}");
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        sm.unregisterListener(this);
        if (siren != null) siren.stop();
        super.onDestroy();
    }

    public class Bridge {
        @JavascriptInterface
        public String state() { return stateJson(); }

        @JavascriptInterface
        public boolean setPin(String oldPin, String newPin) {
            String cur = prefs.getString("pin", "");
            if (cur.length() > 0 && !cur.equals(oldPin)) return false;
            if (newPin == null || newPin.length() < 4) return false;
            prefs.edit().putString("pin", newPin).apply();
            return true;
        }

        @JavascriptInterface
        public boolean checkPin(String pin) {
            return prefs.getString("pin", "").equals(pin);
        }

        @JavascriptInterface
        public void arm(int s, boolean l, String tp, int delay) {
            sens = Math.max(0, Math.min(2, s));
            loud = l;
            topic = tp == null ? "" : tp.trim();
            int d = Math.max(5, Math.min(300, delay));
            prefs.edit().putInt("sens", sens).putBoolean("loud", loud).putString("topic", topic).putInt("delay", d).apply();
            stopAllSilently();
            pending = true;
            armAt = System.currentTimeMillis() + d * 1000L;
            ui.postDelayed(startCalibration, d * 1000L);
            setDim(true);
            pushState();
        }

        @JavascriptInterface
        public boolean disarm(String pin) {
            if (!prefs.getString("pin", "").equals(pin)) return false;
            ui.post(new Runnable() { public void run() { stopAll(); } });
            return true;
        }

        @JavascriptInterface
        public void wake() { setDim(false); }

        @JavascriptInterface
        public void sleep() { if (pending || calibrating || (armed && !alarming)) setDim(true); }

        @JavascriptInterface
        public String events() { return readLog(); }

        @JavascriptInterface
        public boolean clearEvents(String pin) {
            if (!prefs.getString("pin", "").equals(pin)) return false;
            synchronized (MainActivity.this) { logFile().delete(); }
            return true;
        }

        @JavascriptInterface
        public void testSiren() {
            if (alarming) return;
            if (siren == null) siren = new Siren(MainActivity.this);
            siren.start(1500);
        }

        @JavascriptInterface
        public void testPush(String tp) {
            push(tp, "Test: Der Brieftaschenwaechter kann dich benachrichtigen.");
        }
    }

    private void stopAllSilently() {
        ui.removeCallbacks(startCalibration);
        ui.removeCallbacks(finishCalibration);
        pending = false; calibrating = false; armed = false; alarming = false;
        sm.unregisterListener(this);
        if (siren != null) siren.stop();
    }

    /** Erzeugt einen lauten, auf- und abschwellenden Sirenenton über den Alarm-Kanal. */
    static class Siren {
        private final Context ctx;
        private volatile boolean running = false;
        private Thread thread;

        Siren(Context c) { ctx = c; }

        synchronized void start(final long durationMs) {
            if (running) return;
            running = true;
            try {
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
            } catch (Exception ignored) { }
            thread = new Thread(new Runnable() {
                public void run() {
                    int rate = 44100;
                    int buf = Math.max(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), 4096);
                    AudioTrack tr = null;
                    try {
                        tr = new AudioTrack(AudioManager.STREAM_ALARM, rate, AudioFormat.CHANNEL_OUT_MONO,
                                AudioFormat.ENCODING_PCM_16BIT, buf, AudioTrack.MODE_STREAM);
                        tr.play();
                        short[] chunk = new short[2048];
                        double phase = 0;
                        long t0 = System.currentTimeMillis();
                        long n = 0;
                        while (running && (durationMs <= 0 || System.currentTimeMillis() - t0 < durationMs)) {
                            for (int i = 0; i < chunk.length; i++) {
                                double sec = (n++) / (double) rate;
                                double sweep = (sec % 0.8) / 0.8;
                                double f = 700 + 900 * (sweep < 0.5 ? sweep * 2 : (1 - sweep) * 2);
                                phase += 2 * Math.PI * f / rate;
                                double s = Math.sin(phase) > 0 ? 1 : -1;
                                chunk[i] = (short) (s * 30000);
                            }
                            tr.write(chunk, 0, chunk.length);
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (tr != null) { try { tr.stop(); tr.release(); } catch (Exception ignored) { } }
                        running = false;
                    }
                }
            });
            thread.start();
        }

        synchronized void stop() { running = false; }
    }
}
