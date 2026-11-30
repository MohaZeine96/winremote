package com.example.winremote;

import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import java.util.List;
import java.util.Locale;

/** Live view of the data moving between the phone and the PC: latency, Wi-Fi speed, the screen stream and file transfers. */
public class ActivityActivity extends AppCompatActivity implements RemoteClient.Listener {
    private static final int DIM = 0xFF8794A8, TEXT = 0xFFE8EDF5, GREEN = 0xFF4ADE80, ORANGE = 0xFFFF9F5A, RED = 0xFFFF6B6B;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable loop = new Runnable() { @Override public void run() { refresh(); h.postDelayed(this, 700); } };
    private TextView ping, down, up, totals, res, fps, rate, idle;
    private LinearLayout tx;

    private int dp(int v) { return Ui.dp(this, v); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ScrollView sv = new ScrollView(this);
        sv.setFitsSystemWindows(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(8), dp(16), dp(24));
        sv.addView(root);
        setContentView(sv);

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        Button back = new Button(this, null, com.google.android.material.R.attr.materialIconButtonStyle);
        back.setText("‹"); back.setTextSize(30); back.setOnClickListener(v -> finish());
        TextView title = new TextView(this);
        title.setText("Data activity"); title.setTextSize(24); title.setTextColor(TEXT); title.setTypeface(null, Typeface.BOLD);
        head.addView(back); head.addView(title);
        root.addView(head);

        LinearLayout c1 = card(root, "Connection");
        ping = row(c1, "Latency"); down = row(c1, "Download"); up = row(c1, "Upload"); totals = row(c1, "This session");
        LinearLayout c2 = card(root, "Screen stream");
        res = row(c2, "Picture"); fps = row(c2, "Frame rate"); rate = row(c2, "Video data");
        idle = new TextView(this);
        idle.setText("Not streaming. Open the Screen tab to see the stream."); idle.setTextColor(DIM); idle.setTextSize(12); idle.setPadding(0, dp(6), 0, 0);
        c2.addView(idle);
        LinearLayout c3 = card(root, "File transfers");
        tx = new LinearLayout(this);
        tx.setOrientation(LinearLayout.VERTICAL);
        c3.addView(tx);
    }

    private LinearLayout card(LinearLayout parent, String title) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackgroundResource(R.drawable.bg_card);
        c.setPadding(dp(18), dp(14), dp(18), dp(14));
        TextView t = new TextView(this);
        t.setText(title); t.setTextColor(DIM); t.setTextSize(13); t.setPadding(0, 0, 0, dp(6));
        c.addView(t);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(14);
        parent.addView(c, p);
        return c;
    }

    private TextView row(LinearLayout card, String label) {
        LinearLayout r = new LinearLayout(this);
        r.setPadding(0, dp(5), 0, dp(5));
        TextView l = new TextView(this);
        l.setText(label); l.setTextColor(DIM); l.setTextSize(15);
        TextView v = new TextView(this);
        v.setTextColor(TEXT); v.setTextSize(17); v.setTypeface(null, Typeface.BOLD); v.setGravity(Gravity.END);
        r.addView(l, new LinearLayout.LayoutParams(0, -2, 1f));
        r.addView(v, new LinearLayout.LayoutParams(0, -2, 1.4f));
        card.addView(r);
        return v;
    }

    private static String rate(double mbps) { return mbps >= 1 ? String.format(Locale.US, "%.1f Mbps", mbps) : String.format(Locale.US, "%.0f kbps", mbps * 1000); }

    private void refresh() {
        StreamStats s = StreamStats.I;
        ping.setText(s.rtt < 0 ? "–" : s.rtt + " ms");
        ping.setTextColor(s.rtt < 0 ? DIM : s.rtt < 30 ? GREEN : s.rtt < 80 ? ORANGE : RED);
        down.setText(rate(s.down)); up.setText(rate(s.up));
        totals.setText(Formatter.formatShortFileSize(this, s.totalIn()) + " in · " + Formatter.formatShortFileSize(this, s.totalOut()) + " out");
        boolean st = s.streaming();
        idle.setVisibility(st ? View.GONE : View.VISIBLE);
        res.setText(st && s.w > 0 ? s.w + "×" + s.h + (s.jpeg ? " · JPEG" : " · H.264") : "–");
        fps.setText(st ? String.format(Locale.US, "%.0f fps", s.fps) : "–");
        rate.setText(st ? rate(s.video) : "–");

        tx.removeAllViews();
        List<Transfers.Tx> list = Transfers.all();
        if (list.isEmpty()) {
            TextView none = new TextView(this);
            none.setText("No file transfers yet"); none.setTextColor(DIM);
            tx.addView(none);
        }
        for (Transfers.Tx t : list) tx.addView(txRow(t));
    }

    private View txRow(Transfers.Tx t) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setPadding(0, dp(8), 0, dp(8));
        TextView name = new TextView(this);
        name.setText((t.toPc ? "⬆ " : "⬇ ") + t.name); name.setTextColor(t.active() ? TEXT : DIM); name.setTextSize(15);
        name.setSingleLine(); name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        r.addView(name);
        int pct = t.total > 0 ? (int) Math.min(100, t.done * 100 / t.total) : 0;
        LinearProgressIndicator bar = new LinearProgressIndicator(this);
        bar.setMax(100); bar.setProgress(t.active() ? pct : t.failed ? pct : 100);
        bar.setIndicatorColor(t.failed ? RED : t.active() ? 0xFF4CC2FF : GREEN);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, -2);
        bp.topMargin = dp(6);
        r.addView(bar, bp);
        TextView info = new TextView(this);
        String dir = t.toPc ? "Phone → PC" : "PC → Phone";
        String sz = Formatter.formatShortFileSize(this, t.done) + (t.total > 0 ? " of " + Formatter.formatShortFileSize(this, t.total) : "");
        info.setText(t.active() ? dir + " · " + pct + "% · " + Formatter.formatShortFileSize(this, (long) t.speed) + "/s · " + sz
            : (t.failed ? "Stopped · " : "Done · ") + dir + " · " + sz);
        info.setTextColor(t.failed && !t.active() ? RED : DIM); info.setTextSize(12);
        r.addView(info);
        return r;
    }

    @Override protected void onStart() { super.onStart(); RemoteClient.I.setListener(this); h.post(loop); }
    @Override protected void onStop() { super.onStop(); h.removeCallbacks(loop); }
    @Override public void onState(boolean ok, String error) { if (!ok) finish(); }
    @Override public void onFrame(byte[] d) {}
    @Override public void onPush(String name, long size, String path) { Api.askSave(this, name, size, path); }
}
