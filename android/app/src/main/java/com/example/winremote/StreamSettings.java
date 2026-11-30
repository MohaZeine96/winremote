package com.example.winremote;

import android.content.Context;
import android.content.SharedPreferences;

/** Screen-stream options, saved on the phone and sent to the PC every time streaming starts. */
public class StreamSettings {
    // jpegWidth, jpegQuality, fps, videoWidth, kbps
    public static final int[][] PRESETS = {{640, 40, 15, 854, 1500}, {1000, 55, 30, 1280, 4000}, {1400, 70, 30, 1600, 7000}, {1920, 85, 30, 1920, 12000}};
    public static final String[] NAMES = {"Low", "Medium", "High", "Ultra"};

    public int jw = 1000, jq = 55, fps = 30, vw = 1280, kbps = 4000;
    public boolean jpeg = false;   // false = H.264 video, true = JPEG pictures
    public int enc = 0;            // 0 = PC decides, 1 = GPU, 2 = CPU

    public static StreamSettings load(Context c) {
        SharedPreferences p = c.getSharedPreferences("remote", Context.MODE_PRIVATE);
        StreamSettings s = new StreamSettings();
        if (!p.contains("vw")) s.apply(p.getInt("quality", 1));   // settings from the older preset-only version
        else {
            s.jw = p.getInt("jw", s.jw); s.jq = p.getInt("jq", s.jq); s.fps = p.getInt("fps", s.fps);
            s.vw = p.getInt("vw", s.vw); s.kbps = p.getInt("kbps", s.kbps);
        }
        s.jpeg = p.getBoolean("jpeg", false); s.enc = p.getInt("enc", 0);
        return s;
    }

    public void save(Context c) {
        c.getSharedPreferences("remote", Context.MODE_PRIVATE).edit().putInt("jw", jw).putInt("jq", jq).putInt("fps", fps)
            .putInt("vw", vw).putInt("kbps", kbps).putBoolean("jpeg", jpeg).putInt("enc", enc).apply();
    }

    public void apply(int preset) {
        int[] q = PRESETS[preset];
        jw = q[0]; jq = q[1]; fps = q[2]; vw = q[3]; kbps = q[4];
    }

    /** Index of the matching preset, or -1 when the values are custom. */
    public int presetIndex() {
        for (int i = 0; i < PRESETS.length; i++) {
            int[] q = PRESETS[i];
            if (jw == q[0] && jq == q[1] && fps == q[2] && vw == q[3] && kbps == q[4]) return i;
        }
        return -1;
    }
}
