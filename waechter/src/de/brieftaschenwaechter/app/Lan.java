package de.brieftaschenwaechter.app;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.util.ArrayList;
import java.util.List;

/** Schickt Meldungen vom Wächter-Gerät per WLAN-Rundruf an das Handy im selben Netz. */
final class Lan {
    static final int PORT = 47011;
    static final int CMD_PORT = 47012;
    static final String MAGIC = "BTWAECHTER1";

    private Lan() { }

    static String clean(String secret) {
        return secret == null ? "" : secret.trim().replace("|", "");
    }

    /** kind: "alarm" oder "test" */
    static void send(Context c, String secret, String kind, String text) {
        send(c, secret, kind, text, PORT);
    }

    static void send(Context c, String secret, String kind, String text, int port) {
        send(c, secret, kind, text, port, null);
    }

    /** extraIp: zusätzlich direkt an diese Adresse schicken (z. B. das Tablet), falls bekannt. */
    static void send(final Context c, final String secret, final String kind, final String text, final int port, final String extraIp) {
        final String s = clean(secret);
        if (s.isEmpty()) return;
        new Thread(new Runnable() {
            public void run() {
                DatagramSocket sock = null;
                try {
                    String msg = MAGIC + "|" + s + "|" + System.currentTimeMillis() + "|" + kind + "|" + text;
                    byte[] data = msg.getBytes("UTF-8");
                    sock = new DatagramSocket();
                    sock.setBroadcast(true);
                    List<InetAddress> targets = new ArrayList<InetAddress>();
                    if (extraIp != null && extraIp.length() > 0) {
                        try { targets.add(InetAddress.getByName(extraIp)); } catch (Exception ignored) { }
                    }
                    targets.add(InetAddress.getByName("255.255.255.255"));
                    InetAddress sub = subnetBroadcast(c);
                    if (sub != null) targets.add(sub);
                    // alle Netze des Geräts, auch der eigene Handy-Hotspot
                    try {
                        Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
                        while (ifs != null && ifs.hasMoreElements()) {
                            NetworkInterface ni = ifs.nextElement();
                            if (!ni.isUp() || ni.isLoopback()) continue;
                            for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                                InetAddress b = ia.getBroadcast();
                                if (b != null && !targets.contains(b)) targets.add(b);
                            }
                        }
                    } catch (Exception ignored) { }
                    for (int round = 0; round < 3; round++) {
                        for (InetAddress a : targets) {
                            try { sock.send(new DatagramPacket(data, data.length, a, port)); } catch (Exception ignored) { }
                        }
                        Thread.sleep(400);
                    }
                } catch (Exception ignored) {
                } finally {
                    if (sock != null) sock.close();
                }
            }
        }).start();
    }

    @SuppressWarnings("deprecation")
    private static InetAddress subnetBroadcast(Context c) {
        try {
            WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            DhcpInfo d = wm.getDhcpInfo();
            if (d == null || d.ipAddress == 0) return null;
            int mask = d.netmask != 0 ? d.netmask : 0x00FFFFFF; // little-endian /24
            int bc = (d.ipAddress & mask) | ~mask;
            byte[] q = new byte[4];
            for (int k = 0; k < 4; k++) q[k] = (byte) ((bc >> (k * 8)) & 0xFF);
            return InetAddress.getByAddress(q);
        } catch (Exception e) {
            return null;
        }
    }
}
