package com.example.winremote;

import android.os.Handler;
import android.os.Looper;
import org.json.JSONObject;
import java.net.*;
import java.util.HashSet;
import java.util.Set;

/** Finds Windows Remote PCs on the Wi-Fi: broadcasts a UDP ping, each PC answers with its name. */
public class Discovery {
    public static class Pc { public String name, host; public int port; }
    public interface Cb { void onFound(Pc pc); void onDone(); }

    public static void scan(Cb cb) {
        Handler ui = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            try (DatagramSocket s = new DatagramSocket()) {
                s.setBroadcast(true);
                s.setSoTimeout(300);
                byte[] q = "WINREMOTE?".getBytes();
                Set<String> seen = new HashSet<>();
                for (int round = 0; round < 3; round++) { // resend so one lost packet doesn't hide a PC
                    s.send(new DatagramPacket(q, q.length, InetAddress.getByName("255.255.255.255"), 8766));
                    long end = System.currentTimeMillis() + 800;
                    while (System.currentTimeMillis() < end) {
                        try {
                            DatagramPacket p = new DatagramPacket(new byte[512], 512);
                            s.receive(p);
                            JSONObject o = new JSONObject(new String(p.getData(), 0, p.getLength()));
                            String host = p.getAddress().getHostAddress();
                            if (!"winremote".equals(o.optString("app")) || !seen.add(host)) continue;
                            Pc pc = new Pc();
                            pc.name = o.optString("name", host); pc.host = host; pc.port = o.optInt("port", 8765);
                            ui.post(() -> cb.onFound(pc));
                        } catch (SocketTimeoutException ignored) {
                        } catch (Exception ignored) {}
                    }
                }
            } catch (Exception ignored) {}
            ui.post(cb::onDone);
        }).start();
    }
}
