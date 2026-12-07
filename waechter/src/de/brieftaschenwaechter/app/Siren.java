package de.brieftaschenwaechter.app;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

/** Erzeugt einen lauten, auf- und abschwellenden Sirenenton über den Alarm-Kanal. */
class Siren {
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
