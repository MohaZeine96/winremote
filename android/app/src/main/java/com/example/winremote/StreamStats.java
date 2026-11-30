package com.example.winremote;

import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.atomic.AtomicLong;

/** Live numbers about the connection: latency, Wi-Fi throughput and the screen stream. Refreshed once a second while connected. */
public final class StreamStats {
    public static final StreamStats I = new StreamStats();
    private final AtomicLong inB = new AtomicLong(), outB = new AtomicLong(), vidB = new AtomicLong(), frames = new AtomicLong();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private long pIn, pOut, pVid, pFr, pT, beat;
    private boolean running;
    public volatile long rtt = -1, lastFrame;
    public volatile double down, up, video, fps;     // Mbps / Mbps / Mbps / frames per second
    public volatile int w, h;
    public volatile boolean jpeg;

    void in(int n) { inB.addAndGet(n); }
    void out(int n) { outB.addAndGet(n); }
    void video(int n, boolean isJpeg) { vidB.addAndGet(n); frames.incrementAndGet(); jpeg = isJpeg; lastFrame = System.currentTimeMillis(); }
    public long totalIn() { return inB.get(); }
    public long totalOut() { return outB.get(); }
    public boolean streaming() { return System.currentTimeMillis() - lastFrame < 2500; }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            long t = System.nanoTime();
            double dt = Math.max(0.3, (t - pT) / 1e9);
            long i = inB.get(), o = outB.get(), v = vidB.get(), f = frames.get();
            down = (i - pIn) * 8 / dt / 1e6; up = (o - pOut) * 8 / dt / 1e6; video = (v - pVid) * 8 / dt / 1e6; fps = (f - pFr) / dt;
            pIn = i; pOut = o; pVid = v; pFr = f; pT = t;
            if (beat++ % 2 == 0) RemoteClient.I.send("ping", "ts", System.currentTimeMillis());   // the PC answers with "pong"
            ui.postDelayed(this, 1000);
        }
    };

    public synchronized void start() {
        if (running) return;
        running = true;
        inB.set(0); outB.set(0); vidB.set(0); frames.set(0);
        pIn = pOut = pVid = pFr = 0; pT = System.nanoTime(); rtt = -1; lastFrame = 0;
        ui.postDelayed(tick, 1000);
    }

    public synchronized void stop() {
        running = false;
        ui.removeCallbacks(tick);
        down = up = video = fps = 0; rtt = -1;
    }
}
