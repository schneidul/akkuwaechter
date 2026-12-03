package de.akkuwaechter.app;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.util.ArrayList;
import java.util.List;

/** Schreibt alle 15 Minuten den Akkustand mit, damit die App einen Verlauf zeigen kann. */
public class BatteryLogJob extends JobService {
    private static final int JOB_ID = 4711;
    private static final long KEEP_MS = 7L * 24 * 3600 * 1000;

    static void schedule(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            for (JobInfo j : js.getAllPendingJobs()) if (j.getId() == JOB_ID) return;
            JobInfo ji = new JobInfo.Builder(JOB_ID, new ComponentName(c, BatteryLogJob.class))
                    .setPeriodic(15L * 60 * 1000)
                    .setPersisted(true)
                    .build();
            js.schedule(ji);
        } catch (Exception ignored) { }
    }

    static synchronized void log(Context c) {
        try {
            Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b == null) return;
            int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int status = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            if (level < 0 || scale <= 0) return;
            int pct = Math.round(level * 100f / scale);
            boolean chg = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
            File f = new File(c.getFilesDir(), "verlauf.csv");
            FileWriter w = new FileWriter(f, true);
            w.write(System.currentTimeMillis() + "," + pct + "," + (chg ? 1 : 0) + "\n");
            w.close();
            if (f.length() > 60000) trim(f);
        } catch (Exception ignored) { }
    }

    private static List<String> readLines(File f) throws Exception {
        List<String> out = new ArrayList<String>();
        if (!f.exists()) return out;
        BufferedReader r = new BufferedReader(new FileReader(f));
        String l;
        while ((l = r.readLine()) != null) out.add(l);
        r.close();
        return out;
    }

    private static void trim(File f) throws Exception {
        long cut = System.currentTimeMillis() - KEEP_MS;
        StringBuilder sb = new StringBuilder();
        for (String l : readLines(f)) {
            String[] p = l.split(",");
            if (p.length == 3 && Long.parseLong(p[0]) >= cut) sb.append(l).append('\n');
        }
        FileWriter w = new FileWriter(f, false);
        w.write(sb.toString());
        w.close();
    }

    static synchronized String readJson(Context c) {
        StringBuilder sb = new StringBuilder("[");
        try {
            long cut = System.currentTimeMillis() - 48L * 3600 * 1000;
            boolean first = true;
            for (String l : readLines(new File(c.getFilesDir(), "verlauf.csv"))) {
                String[] p = l.split(",");
                if (p.length != 3) continue;
                if (Long.parseLong(p[0]) < cut) continue;
                if (!first) sb.append(',');
                sb.append('[').append(p[0]).append(',').append(p[1]).append(',').append(p[2]).append(']');
                first = false;
            }
        } catch (Exception ignored) { }
        return sb.append(']').toString();
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        log(this);
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
