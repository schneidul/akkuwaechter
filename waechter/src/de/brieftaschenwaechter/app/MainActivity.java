package de.brieftaschenwaechter.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

public class MainActivity extends Activity implements WatchService.Listener {
    private WebView web;
    private SharedPreferences prefs;
    private SensorManager sm;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Siren testSiren;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(0xFF000000);
        getWindow().setNavigationBarColor(0xFF000000);
        prefs = getSharedPreferences("waechter", MODE_PRIVATE);
        sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        web = new WebView(this);
        web.setBackgroundColor(0xFF000000);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient());
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
        if (Build.VERSION.SDK_INT >= 33) {
            try { requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1); } catch (Exception ignored) { }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        WatchService.listener = this;
        // Empfang nach Update oder wenn Android ihn beendet hat automatisch wieder einschalten
        if (prefs.getBoolean("receiver", false) && ReceiverService.inst == null && prefs.getString("topic", "").trim().length() > 0) {
            try {
                Intent i = new Intent(this, ReceiverService.class);
                i.putExtra("secret", prefs.getString("topic", ""));
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
            } catch (Exception ignored) { }
        }
        onWatchState();
    }

    @Override
    protected void onDestroy() {
        if (WatchService.listener == this) WatchService.listener = null;
        if (testSiren != null) testSiren.stop();
        super.onDestroy();
    }

    private boolean active() {
        WatchService w = WatchService.inst;
        return w != null && (w.pending || w.calibrating || w.armed);
    }

    private boolean batteryOk() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) {
            return true;
        }
    }

    private String stateJson() {
        JSONObject o = new JSONObject();
        try {
            WatchService w = WatchService.inst;
            boolean on = w != null;
            o.put("pending", on && w.pending);
            o.put("calibrating", on && w.calibrating);
            o.put("armed", on && w.armed);
            o.put("alarming", on && w.alarming);
            o.put("armAt", on ? w.armAt : 0);
            o.put("armedSince", on ? w.armedSince : 0);
            o.put("events", on ? w.events : 0);
            o.put("hasPin", prefs.getString("pin", "").length() > 0);
            o.put("sens", prefs.getInt("sens", 1));
            o.put("loud", prefs.getBoolean("loud", true));
            o.put("topic", prefs.getString("topic", ""));
            o.put("delay", prefs.getInt("delay", 30));
            o.put("battOk", batteryOk());
            o.put("receiver", ReceiverService.inst != null);
            if (prefs.getLong("rs_ts", 0) > 0) {
                JSONObject r = new JSONObject();
                r.put("pct", prefs.getInt("rs_pct", -1));
                r.put("chg", prefs.getBoolean("rs_chg", false));
                r.put("state", prefs.getString("rs_state", "off"));
                r.put("ev", prefs.getInt("rs_ev", 0));
                r.put("ts", prefs.getLong("rs_ts", 0));
                r.put("lost", prefs.getBoolean("rs_lost", false));
                o.put("remote", r);
            }
            JSONObject s = new JSONObject();
            s.put("acc", sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null);
            s.put("gyro", sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null);
            s.put("prox", sm.getDefaultSensor(Sensor.TYPE_PROXIMITY) != null);
            s.put("light", sm.getDefaultSensor(Sensor.TYPE_LIGHT) != null);
            o.put("sensors", s);
        } catch (Exception ignored) { }
        return o.toString();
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

    /** Während des Countdowns und beim Alarm bleibt der Bildschirm an, sonst darf er ausgehen. */
    private void applyScreen() {
        WatchService w = WatchService.inst;
        boolean countdown = w != null && (w.pending || w.calibrating);
        boolean alarm = w != null && w.alarming;
        if (countdown || alarm) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setDim(active() && !alarm);
    }

    @Override
    public void onWatchState() {
        ui.post(new Runnable() {
            public void run() {
                applyScreen();
                callJs("onState", stateJson());
            }
        });
    }

    @Override
    public void onWatchTrigger(long t, String reason) {
        try {
            JSONObject o = new JSONObject();
            o.put("t", t);
            o.put("reason", reason);
            callJs("onTrigger", o.toString());
        } catch (Exception ignored) { }
    }

    private void callJs(final String fn, final String json) {
        ui.post(new Runnable() {
            public void run() {
                if (web != null) web.evaluateJavascript("window." + fn + " && " + fn + "(" + JSONObject.quote(json) + ")", null);
            }
        });
    }

    @Override
    public void onBackPressed() {
        if (active()) {
            callJs("onBackWhileArmed", "{}");
            return;
        }
        super.onBackPressed();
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
        public boolean checkPin(String pin) { return prefs.getString("pin", "").equals(pin); }

        @JavascriptInterface
        public void arm(int s, boolean l, String tp, int delay) {
            prefs.edit().putInt("sens", s).putBoolean("loud", l).putString("topic", tp == null ? "" : tp.trim()).putInt("delay", delay).apply();
            Intent i = new Intent(MainActivity.this, WatchService.class);
            i.putExtra("sens", s);
            i.putExtra("loud", l);
            i.putExtra("topic", tp);
            i.putExtra("delay", delay);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        }

        @JavascriptInterface
        public boolean disarm(String pin) {
            if (!prefs.getString("pin", "").equals(pin)) return false;
            ui.post(new Runnable() {
                public void run() {
                    WatchService w = WatchService.inst;
                    if (w != null) w.disarm(); else onWatchState();
                }
            });
            return true;
        }

        @JavascriptInterface
        public void wake() { setDim(false); }

        @JavascriptInterface
        public void sleep() { ui.post(new Runnable() { public void run() { applyScreen(); } }); }

        @JavascriptInterface
        public String events() { return Store.read(MainActivity.this); }

        @JavascriptInterface
        public boolean clearEvents(String pin) {
            if (!prefs.getString("pin", "").equals(pin)) return false;
            Store.clear(MainActivity.this);
            return true;
        }

        @JavascriptInterface
        public void testSiren() {
            if (active()) return;
            if (testSiren == null) testSiren = new Siren(MainActivity.this);
            testSiren.start(1500);
        }

        @JavascriptInterface
        public void testPush(String tp) {
            WatchService.push(MainActivity.this, tp, "Test: Der Brieftaschenwaechter kann dich benachrichtigen.");
            Lan.send(MainActivity.this, tp, "test", "Die Verbindung klappt.");
        }

        @JavascriptInterface
        public void startReceiver(String secret) {
            prefs.edit().putString("topic", secret == null ? "" : secret.trim()).apply();
            Intent i = new Intent(MainActivity.this, ReceiverService.class);
            i.putExtra("secret", secret);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        }

        @JavascriptInterface
        public void remoteDisarm(String pin) {
            Lan.send(MainActivity.this, prefs.getString("topic", ""), "disarm", pin, Lan.CMD_PORT, prefs.getString("rs_ip", ""));
        }

        @JavascriptInterface
        public void stopReceiver() {
            ui.post(new Runnable() {
                public void run() {
                    ReceiverService r = ReceiverService.inst;
                    if (r != null) r.shutdown();
                    onWatchState();
                }
            });
        }

        @JavascriptInterface
        public void fixBattery() {
            try {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Exception ignored) { }
            }
        }
    }
}
