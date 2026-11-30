package com.example.winremote;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hardware H.264 decoder drawing straight onto a Surface.
 * Runs on its own thread so the UI never waits for it, asks the codec for low latency,
 * and skips ahead to the next keyframe if it ever falls behind (instead of building up delay).
 */
public class VideoDecoder {
    public interface SizeCb { void onSize(int w, int h); }
    private final Surface surface;
    private final SizeCb cb;
    private final HandlerThread thread = new HandlerThread("video-decoder");
    private final Handler h;
    private final AtomicInteger pending = new AtomicInteger();
    private volatile boolean dead, waitKey;
    private MediaCodec codec;
    private long pts;

    public VideoDecoder(Surface s, SizeCb cb) {
        surface = s; this.cb = cb;
        thread.start();
        h = new Handler(thread.getLooper());
    }

    private static boolean hasSps(byte[] d) {
        for (int i = 0; i + 4 < Math.min(d.length, 64); i++) {
            if (d[i] == 0 && d[i + 1] == 0) {
                if (d[i + 2] == 1 && (d[i + 3] & 0x1F) == 7) return true;
                if (d[i + 2] == 0 && d[i + 3] == 1 && (d[i + 4] & 0x1F) == 7) return true;
            }
        }
        return false;
    }

    public void feed(byte[] d) {
        if (dead) return;
        if (pending.get() > 4) waitKey = true;            // too far behind: drop until the next keyframe
        if (waitKey) { if (!hasSps(d)) return; waitKey = false; }
        pending.incrementAndGet();
        h.post(() -> { try { decode(d); } finally { pending.decrementAndGet(); } });
    }

    private void decode(byte[] d) {
        try {
            if (dead) return;
            if (codec == null) {
                if (!hasSps(d)) return;
                MediaFormat f = MediaFormat.createVideoFormat("video/avc", 1280, 720);
                if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                f.setInteger(MediaFormat.KEY_PRIORITY, 0);          // real-time
                f.setInteger(MediaFormat.KEY_OPERATING_RATE, 120);  // tells the codec to run at full speed
                codec = MediaCodec.createDecoderByType("video/avc");
                codec.configure(f, surface, null, 0);
                codec.start();
            }
            int i = codec.dequeueInputBuffer(10_000);
            if (i >= 0) {
                ByteBuffer b = codec.getInputBuffer(i);
                b.clear(); b.put(d);
                codec.queueInputBuffer(i, 0, d.length, pts += 16_667, 0);
            }
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long wait = 8_000;                                      // wait briefly for the frame we just queued, then drain
            for (;;) {
                int o = codec.dequeueOutputBuffer(info, wait);
                wait = 0;
                if (o >= 0) codec.releaseOutputBuffer(o, true);     // draw immediately
                else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    int w = of.getInteger(MediaFormat.KEY_WIDTH), hh = of.getInteger(MediaFormat.KEY_HEIGHT);
                    if (of.containsKey("crop-right") && of.containsKey("crop-bottom")) {
                        w = of.getInteger("crop-right") - of.getInteger("crop-left") + 1;
                        hh = of.getInteger("crop-bottom") - of.getInteger("crop-top") + 1;
                    }
                    cb.onSize(w, hh);
                } else if (o == MediaCodec.INFO_TRY_AGAIN_LATER) break;
            }
        } catch (Exception e) { stopCodec(); }
    }

    private void stopCodec() {
        if (codec == null) return;
        try { codec.stop(); } catch (Exception ignored) {}
        try { codec.release(); } catch (Exception ignored) {}
        codec = null;
    }

    public void release() {
        dead = true;
        h.post(() -> { stopCodec(); thread.quitSafely(); });
    }
}
