package de.akkuwaechter.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.app.usage.NetworkStats;
import android.app.usage.NetworkStatsManager;
import android.app.usage.StorageStats;
import android.app.usage.StorageStatsManager;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.StatFs;
import android.os.storage.StorageManager;
import android.provider.Settings;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity {
    private WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, String> iconCache = new HashMap<String, String>();
    private volatile boolean loading = false;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(0xFF5A1422);
        getWindow().setNavigationBarColor(0xFF170B0E);
        web = new WebView(this);
        web.setBackgroundColor(0xFF170B0E);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient());
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
        BatteryLogJob.schedule(this);
        BatteryLogJob.log(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.evaluateJavascript("window.onResumeApp && onResumeApp()", null);
    }

    private boolean hasUsageAccess() {
        try {
            AppOpsManager ops = (AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            int mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), getPackageName());
            if (mode == AppOpsManager.MODE_DEFAULT) {
                return checkCallingOrSelfPermission("android.permission.PACKAGE_USAGE_STATS") == PackageManager.PERMISSION_GRANTED;
            }
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    private String iconFor(PackageManager pm, ApplicationInfo ai) {
        String c = iconCache.get(ai.packageName);
        if (c != null) return c;
        try {
            Drawable d = pm.getApplicationIcon(ai);
            int px = 96;
            Bitmap b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(b);
            d.setBounds(0, 0, px, px);
            d.draw(cv);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
            b.recycle();
            c = "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            c = "";
        }
        iconCache.put(ai.packageName, c);
        return c;
    }

    private Map<Integer, Long> traffic(int type, long start, long end) {
        Map<Integer, Long> m = new HashMap<Integer, Long>();
        if (Build.VERSION.SDK_INT < 23) return m;
        try {
            NetworkStatsManager nsm = (NetworkStatsManager) getSystemService(Context.NETWORK_STATS_SERVICE);
            NetworkStats ns = nsm.querySummary(type, null, start, end);
            NetworkStats.Bucket bk = new NetworkStats.Bucket();
            while (ns.hasNextBucket()) {
                ns.getNextBucket(bk);
                int uid = bk.getUid();
                Long old = m.get(uid);
                m.put(uid, (old == null ? 0L : old) + bk.getRxBytes() + bk.getTxBytes());
            }
            ns.close();
        } catch (Throwable t) {
            // nicht verfügbar auf diesem Gerät
        }
        return m;
    }

    private String buildApps(String period, boolean withSystem) throws Exception {
        long end = System.currentTimeMillis();
        long start;
        if ("7d".equals(period)) start = end - 7L * 24 * 3600 * 1000;
        else if ("24h".equals(period)) start = end - 24L * 3600 * 1000;
        else {
            Calendar c = Calendar.getInstance();
            c.set(Calendar.HOUR_OF_DAY, 0);
            c.set(Calendar.MINUTE, 0);
            c.set(Calendar.SECOND, 0);
            c.set(Calendar.MILLISECOND, 0);
            start = c.getTimeInMillis();
        }
        boolean usage = hasUsageAccess();
        PackageManager pm = getPackageManager();
        Map<String, UsageStats> agg = new HashMap<String, UsageStats>();
        Map<Integer, Long> mobile = new HashMap<Integer, Long>();
        Map<Integer, Long> wifi = new HashMap<Integer, Long>();
        if (usage) {
            try {
                UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
                Map<String, UsageStats> a = usm.queryAndAggregateUsageStats(start, end);
                if (a != null) agg = a;
            } catch (Throwable t) { /* leer lassen */ }
            mobile = traffic(ConnectivityManager.TYPE_MOBILE, start, end);
            wifi = traffic(ConnectivityManager.TYPE_WIFI, start, end);
        }
        PowerManager pw = (PowerManager) getSystemService(Context.POWER_SERVICE);
        StorageStatsManager ssm = null;
        if (usage && Build.VERSION.SDK_INT >= 26) {
            ssm = (StorageStatsManager) getSystemService(Context.STORAGE_STATS_SERVICE);
        }
        JSONArray arr = new JSONArray();
        List<ApplicationInfo> apps = pm.getInstalledApplications(0);
        for (ApplicationInfo ai : apps) {
            boolean sys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0 && (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;
            boolean launchable = pm.getLaunchIntentForPackage(ai.packageName) != null;
            UsageStats u = agg.get(ai.packageName);
            long fg = u != null ? u.getTotalTimeInForeground() : 0;
            long fgs = 0;
            if (u != null && Build.VERSION.SDK_INT >= 29) {
                try { fgs = u.getTotalTimeForegroundServiceUsed(); } catch (Throwable t) { fgs = 0; }
            }
            Long mob = mobile.get(ai.uid);
            Long wf = wifi.get(ai.uid);
            boolean active = fg > 0 || fgs > 0 || (mob != null && mob > 0);
            if (!withSystem && (sys || !launchable)) continue;
            if (withSystem && !launchable && !active) continue;
            JSONObject o = new JSONObject();
            o.put("pkg", ai.packageName);
            o.put("name", String.valueOf(pm.getApplicationLabel(ai)));
            o.put("sys", sys || !launchable);
            o.put("self", ai.packageName.equals(getPackageName()));
            o.put("fg", fg);
            o.put("fgs", fgs);
            o.put("last", u != null ? u.getLastTimeUsed() : 0);
            o.put("mob", mob != null ? mob : 0);
            o.put("wifi", wf != null ? wf : 0);
            boolean unres = false;
            try { unres = pw.isIgnoringBatteryOptimizations(ai.packageName); } catch (Throwable t) { unres = false; }
            o.put("unres", unres);
            long size = -1, cache = -1;
            if (ssm != null) {
                try {
                    StorageStats st = ssm.queryStatsForPackage(StorageManager.UUID_DEFAULT, ai.packageName, Process.myUserHandle());
                    size = st.getAppBytes() + st.getDataBytes();
                    cache = st.getCacheBytes();
                } catch (Throwable t) { size = -1; }
            }
            o.put("size", size);
            o.put("cache", cache);
            o.put("icon", iconFor(pm, ai));
            arr.put(o);
        }
        JSONObject root = new JSONObject();
        root.put("apps", arr);
        root.put("usage", usage);
        root.put("start", start);
        root.put("end", end);
        root.put("period", period);
        return root.toString();
    }

    private void callJs(final String fn, final String json) {
        ui.post(new Runnable() {
            public void run() {
                if (web != null) web.evaluateJavascript(fn + "(" + JSONObject.quote(json) + ")", null);
            }
        });
    }

    public class Bridge {
        @JavascriptInterface
        public String battery() {
            JSONObject o = new JSONObject();
            try {
                Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                int level = b != null ? b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) : -1;
                int scale = b != null ? b.getIntExtra(BatteryManager.EXTRA_SCALE, 100) : 100;
                int status = b != null ? b.getIntExtra(BatteryManager.EXTRA_STATUS, -1) : -1;
                int plugged = b != null ? b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) : 0;
                int temp = b != null ? b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) : 0;
                int volt = b != null ? b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) : 0;
                int health = b != null ? b.getIntExtra(BatteryManager.EXTRA_HEALTH, 0) : 0;
                o.put("pct", scale > 0 && level >= 0 ? Math.round(level * 100f / scale) : -1);
                o.put("status", status);
                o.put("plugged", plugged);
                o.put("temp", temp / 10.0);
                o.put("volt", volt);
                o.put("health", health);
                BatteryManager bm = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
                int cur = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                o.put("current", cur);
                long rem = -1;
                if (Build.VERSION.SDK_INT >= 28) {
                    try { rem = bm.computeChargeTimeRemaining(); } catch (Throwable t) { rem = -1; }
                }
                o.put("chargeRemaining", rem);
                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                o.put("memTotal", mi.totalMem);
                o.put("memAvail", mi.availMem);
                o.put("memLow", mi.lowMemory);
                StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
                o.put("diskTotal", fs.getTotalBytes());
                o.put("diskFree", fs.getAvailableBytes());
                PowerManager pw = (PowerManager) getSystemService(Context.POWER_SERVICE);
                o.put("saver", pw.isPowerSaveMode());
            } catch (Exception e) {
                try { o.put("error", String.valueOf(e)); } catch (Exception ignored) { }
            }
            return o.toString();
        }

        @JavascriptInterface
        public String history() {
            return BatteryLogJob.readJson(MainActivity.this);
        }

        @JavascriptInterface
        public boolean hasUsage() {
            return hasUsageAccess();
        }

        @JavascriptInterface
        public void openUsageSettings() {
            try {
                Intent i = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
                if (Build.VERSION.SDK_INT >= 29) i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)); } catch (Exception ignored) { }
            }
        }

        @JavascriptInterface
        public void load(final String period, final boolean withSystem) {
            if (loading) return;
            loading = true;
            new Thread(new Runnable() {
                public void run() {
                    String json;
                    try {
                        json = buildApps(period, withSystem);
                    } catch (Throwable t) {
                        json = "{\"apps\":[],\"error\":" + JSONObject.quote(String.valueOf(t)) + "}";
                    }
                    loading = false;
                    callJs("onApps", json);
                }
            }).start();
        }

        @JavascriptInterface
        public void openApp(String pkg) {
            try {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void openBatteryStats() {
            try {
                startActivity(new Intent(Intent.ACTION_POWER_USAGE_SUMMARY));
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)); } catch (Exception ignored) { }
            }
        }

        @JavascriptInterface
        public void openBatterySaver() {
            try { startActivity(new Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)); } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public int cleanup() {
            int n = 0;
            try {
                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                for (ApplicationInfo ai : getPackageManager().getInstalledApplications(0)) {
                    if (ai.packageName.equals(getPackageName())) continue;
                    am.killBackgroundProcesses(ai.packageName);
                    n++;
                }
            } catch (Exception ignored) { }
            return n;
        }
    }
}
