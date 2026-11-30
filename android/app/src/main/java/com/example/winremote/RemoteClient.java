package com.example.winremote;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import okhttp3.*;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import javax.net.SocketFactory;
import okio.ByteString;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.concurrent.TimeUnit;

/** One shared WebSocket connection to the Windows app. */
public class RemoteClient {
    public interface Listener {
        void onState(boolean connected, String error);
        void onFrame(byte[] data);
        default void onPush(String name, long size, String path) {}   // the PC wants to send you a file
        default void onReconnecting(int attempt) {}                   // the connection dropped; trying again
    }
    public static final RemoteClient I = new RemoteClient();

    private final OkHttpClient http = new OkHttpClient.Builder().pingInterval(30, TimeUnit.SECONDS).socketFactory(new NoDelayFactory()).build();
    private final Handler ui = new Handler(Looper.getMainLooper());
    public String host = "", pin = "";
    private WebSocket ws;
    private Listener listener;
    private boolean want, everOpened;     // want = the user is connected and expects to stay connected
    private int attempt, generation;
    private String lastReason = "";

    /** TCP_NODELAY: send small touch/mouse messages immediately instead of waiting to batch them. */
    private static class NoDelayFactory extends SocketFactory {
        private final SocketFactory d = SocketFactory.getDefault();
        private static Socket n(Socket s) throws IOException { s.setTcpNoDelay(true); return s; }
        @Override public Socket createSocket() throws IOException { return n(d.createSocket()); }
        @Override public Socket createSocket(String h, int p) throws IOException { return n(d.createSocket(h, p)); }
        @Override public Socket createSocket(String h, int p, InetAddress la, int lp) throws IOException { return n(d.createSocket(h, p, la, lp)); }
        @Override public Socket createSocket(InetAddress h, int p) throws IOException { return n(d.createSocket(h, p)); }
        @Override public Socket createSocket(InetAddress h, int p, InetAddress la, int lp) throws IOException { return n(d.createSocket(h, p, la, lp)); }
    }

    public void setListener(Listener l) { listener = l; }

    public OkHttpClient client() { return http; }

    public void connect(String host, String pin) {
        close();
        this.host = host; this.pin = pin;
        want = true; everOpened = false; attempt = 0;
        StreamStats.I.start();
        open();
    }

    private void open() {
        final int gen = ++generation;                  // events from older sockets are ignored
        Request r = new Request.Builder().url("ws://" + host + "/?pin=" + Uri.encode(pin)).build();
        ws = http.newWebSocket(r, new WebSocketListener() {
            @Override public void onOpen(WebSocket s, Response resp) {
                if (gen != generation) return;
                everOpened = true; attempt = 0;
                post(true, null);
            }
            @Override public void onMessage(WebSocket s, ByteString b) {
                if (gen != generation) return;
                byte[] d = b.toByteArray();
                StreamStats.I.in(d.length);
                StreamStats.I.video(d.length, d.length > 1 && (d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xD8);
                ui.post(() -> { if (listener != null) listener.onFrame(d); });
            }
            @Override public void onMessage(WebSocket s, String text) {
                if (gen != generation) return;
                StreamStats.I.in(text.length());
                try {
                    JSONObject o = new JSONObject(text);
                    if ("pong".equals(o.optString("t"))) StreamStats.I.rtt = System.currentTimeMillis() - o.optLong("ts");
                    if ("push".equals(o.optString("t")))
                        ui.post(() -> { if (listener != null) listener.onPush(o.optString("name"), o.optLong("size"), o.optString("path")); });
                } catch (JSONException ignored) {}
            }
            @Override public void onFailure(WebSocket s, Throwable t, Response resp) {
                if (gen != generation) return;
                lastReason = t == null ? "" : t.getClass().getSimpleName() + ": " + t.getMessage();
                dropped(resp != null && resp.code() == 401 ? "Wrong PIN." : "Can't reach the PC. Check the address and that both devices use the same Wi-Fi.", resp != null && resp.code() == 401);
            }
            @Override public void onClosed(WebSocket s, int code, String reason) {
                if (gen != generation) return;
                lastReason = "closed " + code + (reason == null || reason.isEmpty() ? "" : " " + reason);
                dropped(null, false);
            }
        });
    }

    /** A connection that was working and drops (Wi-Fi blip, PC busy) is retried for about a minute before giving up. */
    private void dropped(String err, boolean fatal) {
        ui.post(() -> {
            if (!want) return;
            if (fatal || !everOpened || attempt >= 12) { want = false; ++generation; if (listener != null) listener.onState(false, err != null ? err : "Connection lost" + (lastReason.isEmpty() ? "" : " (" + lastReason + ")")); return; }
            attempt++;
            if (listener != null) listener.onReconnecting(attempt);
            final int g = generation;
            ui.postDelayed(() -> { if (want && g == generation) open(); }, Math.min(attempt, 5) * 1000L);
        });
    }

    private void post(boolean ok, String err) { ui.post(() -> { if (listener != null) listener.onState(ok, err); }); }

    /** send("move", "dx", 3f, "dy", 1f) */
    public void send(String type, Object... kv) {
        if (ws == null) return;
        try {
            JSONObject o = new JSONObject().put("t", type);
            for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
            String js = o.toString();
            StreamStats.I.out(js.length());
            ws.send(js);
        } catch (JSONException ignored) {}
    }

    public void close() { want = false; ++generation; if (ws != null) { ws.close(1000, null); ws = null; } StreamStats.I.stop(); }
}
