package com.example.winremote;

import android.content.res.ColorStateList;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.widget.TextViewCompat;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.slider.Slider;
import java.util.Locale;
import java.util.function.IntConsumer;

public class SettingsActivity extends AppCompatActivity {
    private static final int[] RES = {854, 1280, 1600, 1920};
    private static final String[] RES_N = {"480p", "720p", "900p", "1080p"};
    private static final int[] FPS = {15, 24, 30, 45, 60};

    private StreamSettings ss;
    private boolean updating;
    private MaterialButtonToggleGroup gFormat, gPreset, gRes, gFps, gEnc;
    private Slider sBit, sJq;
    private TextView tBit, tJq;
    private View boxBit, boxJq, boxEnc;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ss = StreamSettings.load(this);
        ScrollView sv = new ScrollView(this);
        sv.setFitsSystemWindows(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(12), dp(20), dp(28));
        sv.addView(root);
        setContentView(sv);

        LinearLayout head = new LinearLayout(this);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        Button back = new Button(this, null, com.google.android.material.R.attr.materialIconButtonStyle);
        back.setText("‹"); back.setTextSize(30); back.setOnClickListener(v -> finish());
        TextView title = new TextView(this);
        title.setText("Stream settings"); title.setTextSize(24); title.setTextColor(0xFFE8EDF5); title.setTypeface(null, android.graphics.Typeface.BOLD);
        head.addView(back); head.addView(title);
        root.addView(head);

        label(root, "Format");
        gFormat = group(root, new String[]{"H.264 video", "JPEG pictures"}, i -> { ss.jpeg = i == 1; });
        note(root, "Video is smoother and uses far less Wi-Fi. JPEG is the fallback if video doesn't work on your PC.");
        label(root, "Preset");
        gPreset = group(root, StreamSettings.NAMES, i -> ss.apply(i));
        label(root, "Resolution");
        gRes = group(root, RES_N, i -> { ss.vw = RES[i]; ss.jw = RES[i]; });
        label(root, "Frame rate (fps)");
        String[] fn = new String[FPS.length];
        for (int i = 0; i < FPS.length; i++) fn[i] = String.valueOf(FPS[i]);
        gFps = group(root, fn, i -> ss.fps = FPS[i]);

        boxBit = box(root); tBit = label((LinearLayout) boxBit, "");
        sBit = new Slider(this); sBit.setValueFrom(500); sBit.setValueTo(25000); sBit.setStepSize(500);
        sBit.addOnChangeListener((s, v, user) -> { if (user) { ss.kbps = (int) v; ss.save(this); softRefresh(); } });
        ((LinearLayout) boxBit).addView(sBit);
        note((LinearLayout) boxBit, "Higher bitrate = sharper picture, more Wi-Fi use.");

        boxJq = box(root); tJq = label((LinearLayout) boxJq, "");
        sJq = new Slider(this); sJq.setValueFrom(20); sJq.setValueTo(95); sJq.setStepSize(5);
        sJq.addOnChangeListener((s, v, user) -> { if (user) { ss.jq = (int) v; ss.save(this); softRefresh(); } });
        ((LinearLayout) boxJq).addView(sJq);

        boxEnc = box(root);
        label((LinearLayout) boxEnc, "Encoder (on the PC)");
        gEnc = group((LinearLayout) boxEnc, new String[]{"Auto", "GPU", "CPU"}, i -> ss.enc = i);
        note((LinearLayout) boxEnc, "Auto follows the checkbox in the Windows app. GPU falls back to CPU if the graphics card can't encode.");

        MaterialSwitch stats = new MaterialSwitch(this);
        stats.setText("Show live stats on the screen view"); stats.setTextColor(0xFFE8EDF5);
        stats.setChecked(getSharedPreferences("remote", MODE_PRIVATE).getBoolean("stats", true));
        stats.setOnCheckedChangeListener((b2, on) -> getSharedPreferences("remote", MODE_PRIVATE).edit().putBoolean("stats", on).apply());
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
        sp.topMargin = dp(20);
        root.addView(stats, sp);

        MaterialButton reset = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        reset.setText("Reset to Medium"); reset.setAllCaps(false);
        reset.setOnClickListener(v -> { ss = new StreamSettings(); ss.save(this); refresh(); });
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, dp(52)); rp.topMargin = dp(24);
        root.addView(reset, rp);
        note(root, "Changes apply when you go back to the Screen tab.");
        refresh();
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView label(LinearLayout p, String t) {
        TextView v = new TextView(this);
        v.setText(t); v.setTextColor(0xFF8794A8); v.setTextSize(13);
        v.setPadding(dp(2), dp(20), 0, dp(8));
        p.addView(v); return v;
    }

    private void note(LinearLayout p, String t) {
        TextView v = new TextView(this);
        v.setText(t); v.setTextColor(0xFF5E6B80); v.setTextSize(12); v.setPadding(dp(2), dp(6), 0, 0);
        p.addView(v);
    }

    private LinearLayout box(LinearLayout p) {
        LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL);
        p.addView(l); return l;
    }

    private MaterialButtonToggleGroup group(LinearLayout parent, String[] labels, IntConsumer pick) {
        MaterialButtonToggleGroup g = new MaterialButtonToggleGroup(this);
        g.setSingleSelection(true);
        int[][] st = {{android.R.attr.state_checked}, {}};
        for (String l : labels) {
            MaterialButton b = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
            b.setId(View.generateViewId()); b.setText(l); b.setAllCaps(false); b.setTextSize(13); b.setInsetTop(0); b.setInsetBottom(0);
            b.setMaxLines(1); b.setMinWidth(0); b.setPadding(dp(2), 0, dp(2), 0);
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(b, 8, 13, 1, TypedValue.COMPLEX_UNIT_SP);
            b.setBackgroundTintList(new ColorStateList(st, new int[]{0xFF4CC2FF, 0xFF1C2433}));
            b.setTextColor(new ColorStateList(st, new int[]{0xFF04202E, 0xFFE8EDF5}));
            g.addView(b, new LinearLayout.LayoutParams(0, dp(48), 1f));
        }
        g.addOnButtonCheckedListener((grp, id, checked) -> {
            if (!checked || updating) return;
            pick.accept(grp.indexOfChild(grp.findViewById(id)));
            ss.save(this);
            refresh();
        });
        parent.addView(g, new LinearLayout.LayoutParams(-1, -2));
        return g;
    }

    private void select(MaterialButtonToggleGroup g, int i) {
        if (i < 0) g.clearChecked(); else g.check(g.getChildAt(i).getId());
    }

    private void softRefresh() {          // while dragging a slider: update labels and preset highlight only
        updating = true;
        select(gPreset, ss.presetIndex());
        updating = false;
        tBit.setText(String.format(Locale.US, "Bitrate: %.1f Mbps", ss.kbps / 1000f));
        tJq.setText("JPEG quality: " + ss.jq);
    }

    private void refresh() {
        updating = true;
        select(gFormat, ss.jpeg ? 1 : 0);
        select(gPreset, ss.presetIndex());
        int r = -1, f = -1;
        for (int i = 0; i < RES.length; i++) if (RES[i] == ss.vw) r = i;
        for (int i = 0; i < FPS.length; i++) if (FPS[i] == ss.fps) f = i;
        select(gRes, r); select(gFps, f); select(gEnc, ss.enc);
        sBit.setValue(Math.max(500, Math.min(25000, Math.round(ss.kbps / 500f) * 500)));
        sJq.setValue(Math.max(20, Math.min(95, Math.round(ss.jq / 5f) * 5)));
        boxBit.setVisibility(ss.jpeg ? View.GONE : View.VISIBLE);
        boxEnc.setVisibility(ss.jpeg ? View.GONE : View.VISIBLE);
        boxJq.setVisibility(ss.jpeg ? View.VISIBLE : View.GONE);
        updating = false;
        softRefresh();
    }
}
