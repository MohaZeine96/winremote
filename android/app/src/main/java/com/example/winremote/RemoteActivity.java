package com.example.winremote;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.Manifest;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.util.TypedValue;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.*;
import android.widget.*;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;
import androidx.core.widget.TextViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.slider.Slider;
import okhttp3.MediaType;
import okhttp3.RequestBody;
import org.json.JSONArray;
import java.util.*;

public class RemoteActivity extends AppCompatActivity implements RemoteClient.Listener {
    private final RemoteClient rc = RemoteClient.I;
    private final View[] panels = new View[5];
    private final Set<String> mods = new LinkedHashSet<>();
    private final List<MaterialButton> modButtons = new ArrayList<>();
    private ImageView screenView;
    private FrameLayout screenFrame;
    private SurfaceView surface;
    private VideoDecoder decoder;
    private TextView statsView;
    private final Handler statsTick = new Handler(Looper.getMainLooper());
    private final Runnable statsRun = new Runnable() { @Override public void run() { updateStats(); statsTick.postDelayed(this, 1000); } };
    private View nav, overlay;
    private FrameLayout content;
    private LinearLayout qualityRow;
    private final List<MaterialButton> qualityBtns = new ArrayList<>();
    private boolean full;
    private int vidW, vidH;
    private StreamSettings ss;
    private MaterialButton qcycle;
    private int quality = 1;
    private int tab = 0;
    private String prev = "";

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_remote);
        ss = StreamSettings.load(this);
        quality = ss.presetIndex();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        content = findViewById(R.id.content);
        nav = findViewById(R.id.nav);
        nav.setBackgroundColor(0xFF0B0F15);
        panels[0] = padPanel(); panels[1] = keysPanel(); panels[2] = mediaPanel(); panels[3] = screenPanel(); panels[4] = powerPanel();
        for (View p : panels) content.addView(p, new FrameLayout.LayoutParams(-1, -1));
        ((BottomNavigationView) findViewById(R.id.nav)).setOnItemSelectedListener(i -> { select(i.getOrder()); return true; });
        select(0);
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (full) setFullscreen(false);
                else { setEnabled(false); getOnBackPressedDispatcher().onBackPressed(); }
            }
        });
    }

    // ---------- panels ----------
    private View padPanel() {
        LinearLayout v = col();
        TouchpadView tp = new TouchpadView(this, new TouchpadView.Cb() {
            public void move(float dx, float dy) { rc.send("move", "dx", dx, "dy", dy); }
            public void scroll(float dy) { rc.send("scroll", "dy", dy); }
            public void click(String b) { rc.send("click", "b", b); }
        });
        v.addView(tp, new LinearLayout.LayoutParams(-1, 0, 1f));
        v.addView(row(btn("Left", x -> rc.send("click", "b", "left")), btn("Middle", x -> rc.send("click", "b", "middle")), btn("Right", x -> rc.send("click", "b", "right"))));
        MaterialButton drag = btn("Hold to drag: off", null);
        drag.setCheckable(true);
        drag.setOnClickListener(x -> { boolean on = drag.isChecked(); rc.send(on ? "down" : "up", "b", "left"); drag.setText("Hold to drag: " + (on ? "on" : "off")); });
        v.addView(row(drag, btn("Task view", keys(false, "win", "tab"))));
        Slider s = new Slider(this);
        s.setValueFrom(0.8f); s.setValueTo(4f); s.setValue(1.6f);
        s.addOnChangeListener((sl, val, user) -> tp.sens = val);
        v.addView(s);
        return v;
    }

    private View keysPanel() {
        LinearLayout v = col();
        EditText live = new EditText(this);
        live.setHint("Type here, it appears on the PC");
        live.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        live.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable e) {
                String n = e.toString(); int i = 0;
                while (i < prev.length() && i < n.length() && prev.charAt(i) == n.charAt(i)) i++;
                if (prev.length() - i > 0) rc.send("bs", "n", prev.length() - i);
                if (n.length() > i) rc.send("text", "text", n.substring(i));
                prev = n;
            }
        });
        v.addView(live);
        v.addView(row(btn("Enter", keys(false, "enter")), btn("Backspace", keys(false, "backspace")), btn("Clear box", x -> { live.setText(""); prev = ""; })));
        TextView lab = new TextView(this); lab.setText("Tap a modifier, then a key"); lab.setTextColor(0xFF8794A8); lab.setPadding(4, dp(12), 0, dp(4));
        v.addView(lab);
        LinearLayout mr = row();
        for (String m : new String[]{"ctrl", "alt", "shift", "win"}) {
            MaterialButton mb = btn(m.substring(0, 1).toUpperCase() + m.substring(1), null);
            mb.setCheckable(true);
            mb.setOnClickListener(x -> { if (mb.isChecked()) mods.add(m); else mods.remove(m); });
            modButtons.add(mb); mr.addView(mb, cell());
        }
        v.addView(mr);
        String[][] defs = {{"Esc", "esc"}, {"Tab", "tab"}, {"Space", "space"}, {"Del", "delete"}, {"↑", "up"}, {"↓", "down"}, {"←", "left"}, {"→", "right"},
            {"Alt+Tab", "alt", "tab"}, {"Desktop", "win", "d"}, {"Close app", "alt", "f4"}, {"F5", "f5"},
            {"Copy", "ctrl", "c"}, {"Paste", "ctrl", "v"}, {"Undo", "ctrl", "z"}, {"Select all", "ctrl", "a"}};
        List<MaterialButton> bs = new ArrayList<>();
        for (String[] d : defs) bs.add(btn(d[0], keys(true, Arrays.copyOfRange(d, 1, d.length))));
        v.addView(grid(4, bs));
        ScrollView sv = new ScrollView(this); sv.addView(v);
        return sv;
    }

    private View mediaPanel() {
        String[][] defs = {{"Vol −", "volumedown"}, {"Mute", "volumemute"}, {"Vol +", "volumeup"}, {"⏮", "prevtrack"}, {"⏯", "playpause"}, {"⏭", "nexttrack"},
            {"−5s", "left"}, {"Fullscreen", "f"}, {"+5s", "right"}};
        List<MaterialButton> bs = new ArrayList<>();
        for (String[] d : defs) { MaterialButton b = btn(d[0], keys(false, d[1])); b.setMinimumHeight(dp(80)); bs.add(b); }
        return grid(3, bs);
    }

    private void startScreen() {
        if (decoder != null) { decoder.release(); decoder = null; }
        List<Object> a = new ArrayList<>(Arrays.asList("on", true, "mode", ss.jpeg ? "jpeg" : "h264", "w", ss.jw, "q", ss.jq, "fps", ss.fps, "vw", ss.vw, "kbps", ss.kbps));
        if (ss.enc != 0) { a.add("gpu"); a.add(ss.enc == 1); }
        rc.send("screen", a.toArray());
    }

    private void stopScreen() {
        rc.send("screen", "on", false);
        if (decoder != null) { decoder.release(); decoder = null; }
    }

    private View screenPanel() {
        LinearLayout v = col();
        List<MaterialButton> qb = qualityBtns;
        LinearLayout qr = row();
        for (int i = 0; i < StreamSettings.NAMES.length; i++) {
            final int k = i;
            MaterialButton b = btn(StreamSettings.NAMES[i], null);
            b.setCheckable(true); b.setChecked(i == quality);
            b.setOnClickListener(x -> {
                quality = k;
                for (int j = 0; j < qb.size(); j++) qb.get(j).setChecked(j == k);
                ss.apply(k); ss.save(this);
                startScreen();
            });
            qb.add(b); qr.addView(b, cell());
        }
        LinearLayout box = col();
        box.addView(qr);
        box.addView(row(btn("⛶ Fullscreen", x -> setFullscreen(true)), btn("⚙ Settings", x -> startActivity(new Intent(this, SettingsActivity.class)))));
        qualityRow = box;
        v.addView(box);
        screenFrame = new FrameLayout(this);
        surface = new SurfaceView(this);
        screenView = new ImageView(this);
        screenView.setAdjustViewBounds(true);
        screenView.setVisibility(View.GONE);
        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder h) {}
            public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {}
            public void surfaceDestroyed(SurfaceHolder h) { if (decoder != null) { decoder.release(); decoder = null; } }
        });
        final long[] down = {0};
        View.OnTouchListener tap = (vw, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) down[0] = System.currentTimeMillis();
            if (e.getAction() == MotionEvent.ACTION_UP) {
                rc.send("abs", "x", e.getX() / vw.getWidth(), "y", e.getY() / vw.getHeight(), "b", System.currentTimeMillis() - down[0] > 500 ? "right" : "left");
                vw.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            }
            return true;
        };
        surface.setOnTouchListener(tap); screenView.setOnTouchListener(tap);
        screenFrame.addView(surface, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        screenFrame.addView(screenView, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        LinearLayout ov = new LinearLayout(this);
        ov.setVisibility(View.GONE);
        qcycle = pill(qname(), null);
        qcycle.setOnClickListener(x -> {
            quality = (quality + 1) % StreamSettings.NAMES.length;
            ss.apply(quality); ss.save(this);
            syncQuality();
            startScreen();
        });
        ov.addView(qcycle, cell());
        ov.addView(pill("✕ Exit", x -> setFullscreen(false)), cell());
        overlay = ov;
        FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        olp.setMargins(dp(12), dp(12), dp(12), dp(12));
        screenFrame.addView(ov, olp);
        statsView = new TextView(this);
        statsView.setTextColor(0xFFE8EDF5); statsView.setTextSize(12); statsView.setPadding(dp(10), dp(5), dp(10), dp(5)); statsView.setVisibility(View.GONE);
        GradientDrawable sbg = new GradientDrawable(); sbg.setColor(0xAA0D1117); sbg.setCornerRadius(dp(12));
        statsView.setBackground(sbg);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        slp.setMargins(dp(12), dp(12), dp(12), dp(12));
        screenFrame.addView(statsView, slp);
        v.addView(screenFrame, new LinearLayout.LayoutParams(-1, 0, 1f));
        return v;
    }

    private void fitSurface(int w, int h) {
        vidW = w; vidH = h;
        StreamStats.I.w = w; StreamStats.I.h = h;
        int pw = screenFrame.getWidth(), ph = screenFrame.getHeight();
        if (pw == 0 || ph == 0) return;
        float sc = Math.min(pw / (float) w, ph / (float) h);
        surface.setLayoutParams(new FrameLayout.LayoutParams((int) (w * sc), (int) (h * sc), Gravity.CENTER));
    }

    private View powerPanel() {            // the "More" tab
        LinearLayout v = col();
        put(v, heading("Files"));
        put(v, btn("📁  Browse and transfer files", x -> startActivity(new Intent(this, FilesActivity.class))));
        put(v, heading("Activity"));
        put(v, btn("📊  Live data activity", x -> startActivity(new Intent(this, ActivityActivity.class))));
        put(v, heading("Clipboard"));
        put(v, row(btn("Phone → PC", x -> sendClipboard()), btn("PC → Phone", x -> getClipboard())));
        put(v, heading("Phone files"));
        MaterialSwitch share = new MaterialSwitch(this);
        share.setText("Let the PC browse this phone's files"); share.setTextColor(0xFFE8EDF5);
        share.setChecked(getSharedPreferences("remote", MODE_PRIVATE).getBoolean("share", false));
        share.setOnCheckedChangeListener((b, on) -> {
            getSharedPreferences("remote", MODE_PRIVATE).edit().putBoolean("share", on).apply();
            if (on && !hasStorageAccess()) requestStorageAccess();
            applyShare();
        });
        put(v, share);
        TextView sn = new TextView(this);
        sn.setText("Then open \"Browse phone files\" in the Windows app. Keep this app open while you use it."); sn.setTextColor(0xFF5E6B80); sn.setTextSize(12);
        put(v, sn);
        put(v, heading("Power"));
        put(v, power("Lock PC", "lock", false)); put(v, power("Sleep", "sleep", false));
        put(v, power("Restart", "restart", true)); put(v, power("Shut down", "shutdown", true));
        put(v, power("Cancel pending shutdown", "cancel", false));
        ScrollView sv = new ScrollView(this);
        sv.addView(v);
        return sv;
    }

    private void put(LinearLayout v, View x) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.setMargins(0, dp(4), 0, dp(4));
        v.addView(x, p);
    }

    private TextView heading(String t) {
        TextView h = new TextView(this);
        h.setText(t); h.setTextColor(0xFF8794A8); h.setTextSize(13); h.setPadding(dp(2), dp(16), 0, dp(2));
        return h;
    }

    private boolean hasStorageAccess() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            toast("Turn on \"Allow access to all files\", then come back");
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())));
        } else ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE}, 7);
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        applyShare();
    }

    /** Starts or stops the phone's file server and tells the PC whether it can browse. */
    private void applyShare() {
        boolean want = getSharedPreferences("remote", MODE_PRIVATE).getBoolean("share", false) && hasStorageAccess();
        if (want && PhoneServer.launch(this)) rc.send("phone", "port", PhoneServer.PORT, "name", PhoneServer.deviceName());
        else { PhoneServer.shutdown(); rc.send("phone", "port", 0); }
    }

    private void toast(String t) { Toast.makeText(this, t, Toast.LENGTH_SHORT).show(); }

    private void sendClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData d = cm.getPrimaryClip();
        String t = d != null && d.getItemCount() > 0 ? String.valueOf(d.getItemAt(0).coerceToText(this)) : "";
        if (t.isEmpty()) { toast("The phone's clipboard is empty"); return; }
        Api.json(Api.req("/api/clip").post(RequestBody.create(t, MediaType.parse("text/plain; charset=utf-8"))).build(),
            (o, e) -> toast(e != null ? e : "Sent to the PC's clipboard"));
    }

    private void getClipboard() {
        Api.json(Api.req("/api/clip").build(), (o, e) -> {
            if (e != null) { toast(e); return; }
            ((ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("PC", o.optString("text")));
            toast("Copied from the PC");
        });
    }

    private MaterialButton power(String label, String action, boolean confirm) {
        MaterialButton b = btn(label, null);
        b.setMinimumHeight(dp(72));
        if (confirm) { b.setBackgroundTintList(ColorStateList.valueOf(0xFF2E1B1E)); b.setTextColor(0xFFFF8A8A); }
        b.setOnClickListener(x -> {
            if (confirm && b.getTag() == null) {
                b.setTag(true); b.setText("Tap again to confirm");
                b.postDelayed(() -> { b.setTag(null); b.setText(label); }, 3000);
                return;
            }
            b.setTag(null); b.setText(label);
            rc.send("power", "a", action);
        });
        return b;
    }

    // ---------- helpers ----------
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private LinearLayout col() { LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL); return l; }

    private LinearLayout.LayoutParams cell() { LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1f); p.setMargins(dp(3), dp(3), dp(3), dp(3)); return p; }

    private LinearLayout row(View... vs) { LinearLayout r = new LinearLayout(this); for (View x : vs) r.addView(x, cell()); return r; }

    private GridLayout grid(int cols, List<MaterialButton> bs) {
        GridLayout g = new GridLayout(this); g.setColumnCount(cols);
        for (MaterialButton b : bs) {
            GridLayout.LayoutParams p = new GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f));
            p.width = 0; p.setMargins(dp(3), dp(3), dp(3), dp(3)); g.addView(b, p);
        }
        return g;
    }

    private MaterialButton btn(String label, View.OnClickListener l) {
        MaterialButton b = new MaterialButton(this);
        b.setText(label); b.setAllCaps(false); b.setTextSize(15);
        b.setMaxLines(1); b.setEllipsize(null); b.setMinWidth(0); b.setPadding(dp(4), 0, dp(4), 0);   // text shrinks to fit the button
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(b, 9, 15, 1, TypedValue.COMPLEX_UNIT_SP);
        b.setCornerRadius(dp(16)); b.setInsetTop(0); b.setInsetBottom(0); b.setMinimumHeight(dp(52));
        int[][] st = {{android.R.attr.state_checked}, {}};
        b.setBackgroundTintList(new ColorStateList(st, new int[]{0xFF4CC2FF, 0xFF1C2433}));
        b.setTextColor(new ColorStateList(st, new int[]{0xFF04202E, 0xFFE8EDF5}));
        b.setRippleColor(ColorStateList.valueOf(0x334CC2FF));
        if (l != null) b.setOnClickListener(v -> { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); l.onClick(v); });
        return b;
    }

    private MaterialButton pill(String label, View.OnClickListener l) {
        MaterialButton b = btn(label, l);
        b.setBackgroundTintList(ColorStateList.valueOf(0xAA0D1117));
        b.setTextColor(0xFFE8EDF5); b.setMinimumHeight(dp(40)); b.setCornerRadius(dp(20));
        return b;
    }

    private View.OnClickListener keys(boolean withMods, String... k) {
        return v -> {
            List<String> all = new ArrayList<>();
            if (withMods) all.addAll(mods);
            all.addAll(Arrays.asList(k));
            rc.send("key", "keys", new JSONArray(all));
            if (withMods) { mods.clear(); for (MaterialButton m : modButtons) m.setChecked(false); }
        };
    }

    private void select(int i) {
        if (tab == 3 && i != 3) stopScreen();
        tab = i;
        for (int k = 0; k < panels.length; k++) panels[k].setVisibility(k == i ? View.VISIBLE : View.GONE);
        if (i == 3) startScreen();
    }


    private void updateStats() {
        StreamStats st = StreamStats.I;
        boolean on = tab == 3 && st.streaming() && getSharedPreferences("remote", MODE_PRIVATE).getBoolean("stats", true);
        statsView.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) statsView.setText(String.format(Locale.US, "%.0f fps · %.1f Mbps%s", st.fps, st.video, st.rtt >= 0 ? " · " + st.rtt + " ms" : ""));
    }

    private String qname() { return quality < 0 ? "Custom" : StreamSettings.NAMES[quality]; }

    private void syncQuality() {
        for (int j = 0; j < qualityBtns.size(); j++) qualityBtns.get(j).setChecked(j == quality);
        if (qcycle != null) qcycle.setText(qname());
    }

    /** Immersive landscape view of the PC screen: hides the tabs, status bar and navigation bar. */
    private void setFullscreen(boolean on) {
        full = on;
        nav.setVisibility(on ? View.GONE : View.VISIBLE);
        qualityRow.setVisibility(on ? View.GONE : View.VISIBLE);
        overlay.setVisibility(on ? View.VISIBLE : View.GONE);
        int pad = on ? 0 : dp(12);
        content.setPadding(pad, pad, pad, pad);
        panels[3].setBackgroundColor(on ? 0xFF000000 : 0);
        setRequestedOrientation(on ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = on ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
            getWindow().setAttributes(lp);
        }
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        if (on) c.hide(WindowInsetsCompat.Type.systemBars()); else c.show(WindowInsetsCompat.Type.systemBars());
        syncQuality();
        screenFrame.postDelayed(() -> { if (vidW > 0) fitSurface(vidW, vidH); }, 150);
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        screenFrame.postDelayed(() -> { if (vidW > 0) fitSurface(vidW, vidH); }, 150);
    }

    // ---------- lifecycle / callbacks ----------
    @Override protected void onStart() {
        super.onStart();
        rc.setListener(this);
        ss = StreamSettings.load(this);          // may have been changed in the settings page
        quality = ss.presetIndex();
        syncQuality();
        applyShare();
        statsTick.post(statsRun);
        if (tab == 3) startScreen();
    }
    @Override protected void onStop() { super.onStop(); statsTick.removeCallbacks(statsRun); if (tab == 3) stopScreen(); }
    @Override protected void onDestroy() { super.onDestroy(); if (isFinishing()) { PhoneServer.shutdown(); rc.close(); } }

    @Override public void onReconnecting(int attempt) { if (attempt == 1) toast("Connection lost, reconnecting…"); }

    @Override public void onState(boolean ok, String error) {
        if (ok) { toast("Connected"); applyShare(); if (tab == 3) startScreen(); return; }     // back after a drop: share files and the screen again
        Toast.makeText(this, error != null ? error : "Disconnected from PC", Toast.LENGTH_LONG).show(); finish();
    }

    @Override public void onPush(String name, long size, String path) { Api.askSave(this, name, size, path); }

    @Override public void onFrame(byte[] d) {
        if (tab != 3 || d.length < 4) return;
        if ((d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xD8) {          // JPEG fallback (helper not installed)
            Bitmap b = BitmapFactory.decodeByteArray(d, 0, d.length);
            if (b == null) return;
            StreamStats.I.w = b.getWidth(); StreamStats.I.h = b.getHeight();
            surface.setVisibility(View.GONE); screenView.setVisibility(View.VISIBLE); screenView.setImageBitmap(b);
            return;
        }
        screenView.setVisibility(View.GONE); surface.setVisibility(View.VISIBLE);
        if (decoder == null) {
            if (!surface.getHolder().getSurface().isValid()) return;
            decoder = new VideoDecoder(surface.getHolder().getSurface(), (w, h) -> screenFrame.post(() -> fitSurface(w, h)));
        }
        decoder.feed(d);
    }
}
