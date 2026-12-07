package de.brieftaschenwaechter.app;

import android.content.Context;

import org.json.JSONArray;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.util.ArrayList;
import java.util.List;

/** Das Protokoll: jede Wache und jeder Vorfall mit Uhrzeit. */
final class Store {
    private Store() { }

    private static File file(Context c) { return new File(c.getFilesDir(), "ereignisse.csv"); }

    static synchronized void log(Context c, String type, String text) {
        try {
            FileWriter w = new FileWriter(file(c), true);
            w.write(System.currentTimeMillis() + "|" + type + "|" + text.replace('\n', ' ') + "\n");
            w.close();
        } catch (Exception ignored) { }
    }

    static synchronized String read(Context c) {
        JSONArray arr = new JSONArray();
        try {
            File f = file(c);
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

    static synchronized void clear(Context c) {
        file(c).delete();
    }
}
