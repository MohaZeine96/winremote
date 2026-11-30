package com.example.winremote;

import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import okhttp3.*;
import okio.BufferedSink;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/** Browse the PC's files, download them to the phone, upload from the phone, delete, open on the PC. */
public class FilesActivity extends AppCompatActivity implements RemoteClient.Listener {
    private static class Item { String name, path, sub, icon; boolean dir, up; int pct = -1; }

    private final List<Item> items = new ArrayList<>();
    private ArrayAdapter<Item> adapter;
    private String cur;                       // null = start page (folders + drives)
    private TextView pathView, status;
    private LinearProgressIndicator bar;
    private final Handler tick = new Handler(Looper.getMainLooper());
    private final Runnable tickRun = new Runnable() {          // keeps drive capacity live on the start page
        @Override public void run() { if (cur == null) load(null, true); tick.postDelayed(this, 5000); }
    };
    private final ActivityResultLauncher<String[]> picker = registerForActivityResult(
        new ActivityResultContracts.OpenMultipleDocuments(), uris -> { if (uris != null && !uris.isEmpty()) upload(uris); });

    private int dp(int v) { return Ui.dp(this, v); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        root.setPadding(dp(16), dp(8), dp(16), dp(8));
        setContentView(root);

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        Button back = new Button(this, null, com.google.android.material.R.attr.materialIconButtonStyle);
        back.setText("‹"); back.setTextSize(30); back.setOnClickListener(v -> goBack());
        pathView = new TextView(this);
        pathView.setSingleLine(); pathView.setEllipsize(TextUtils.TruncateAt.START); pathView.setTextSize(16); pathView.setTextColor(0xFFE8EDF5);
        head.addView(back);
        head.addView(pathView, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(head);

        LinearLayout acts = new LinearLayout(this);
        acts.addView(cell(Ui.btn(this, "⬆ Upload here", v -> picker.launch(new String[]{"*/*"}))));
        acts.addView(cell(Ui.btn(this, "＋ Folder", v -> newFolder())));
        acts.addView(cell(Ui.btn(this, "⟳ Refresh", v -> load(cur))));
        root.addView(acts);

        bar = new LinearProgressIndicator(this);
        bar.setIndeterminate(true); bar.setVisibility(View.GONE);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, -2); bp.setMargins(0, dp(8), 0, 0);
        root.addView(bar, bp);
        status = new TextView(this);
        status.setTextColor(0xFF8794A8); status.setTextSize(13); status.setPadding(dp(2), dp(6), 0, dp(6));
        root.addView(status);

        adapter = new ArrayAdapter<Item>(this, R.layout.item_pc, R.id.name, items) {
            @Override public View getView(int i, View v, ViewGroup p) {
                v = super.getView(i, v, p);
                Item it = getItem(i);
                ((TextView) v.findViewById(R.id.name)).setText(it.name);
                ((TextView) v.findViewById(R.id.ip)).setText(it.sub);
                ((TextView) v.findViewById(R.id.avatar)).setText(it.icon);
                LinearProgressIndicator u = v.findViewById(R.id.usage);
                u.setVisibility(it.pct >= 0 ? View.VISIBLE : View.GONE);
                if (it.pct >= 0) {
                    u.setIndicatorColor(it.pct >= 90 ? 0xFFFF6B6B : it.pct >= 75 ? 0xFFFF9F5A : 0xFF4CC2FF);
                    u.setProgressCompat(it.pct, true);
                }
                return v;
            }
        };
        ListView list = new ListView(this);
        list.setDivider(null); list.setDividerHeight(dp(10)); list.setVerticalScrollBarEnabled(false);
        list.setAdapter(adapter);
        list.setOnItemClickListener((a, v, i, id) -> {
            Item it = items.get(i);
            if (it.dir) load(it.path); else Api.download(this, it.path, it.name);
        });
        list.setOnItemLongClickListener((a, v, i, id) -> { menu(items.get(i)); return true; });
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1f));

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { goBack(); }
        });
        load(null);
    }

    private View cell(View v) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1f);
        p.setMargins(dp(3), dp(8), dp(3), dp(0));
        v.setLayoutParams(p);
        return v;
    }

    private void goBack() { if (cur == null) finish(); else load(parent(cur)); }

    /** Parent folder of a Windows path, or null for a drive root (= back to the start page). */
    private static String parent(String p) {
        String t = p.endsWith("\\") ? p.substring(0, p.length() - 1) : p;
        int i = t.lastIndexOf('\\');
        if (i < 0) return null;
        if (i == 2 && t.charAt(1) == ':') return t.substring(0, 3);
        return t.substring(0, i);
    }

    private void busy(String msg) { bar.setIndeterminate(true); bar.setVisibility(View.VISIBLE); status.setText(msg); }
    private void idle() { bar.setVisibility(View.GONE); }

    private void load(String path) { load(path, false); }

    /** quiet = background refresh: no spinner, no error text, ignored if you have already left the start page. */
    private void load(String path, boolean quiet) {
        cur = path;
        pathView.setText(path == null ? "This PC" : path);
        if (!quiet) busy("Loading…");
        Api.Cb cb = (o, err) -> {
            idle();
            if (quiet && cur != null) return;
            if (err != null) { if (!quiet) status.setText(err); return; }
            items.clear();
            try {
                if (path == null) {
                    add(o.getJSONArray("places"), "📁");
                    add(o.getJSONArray("drives"), "💾");
                    Item in = new Item(); in.name = "Received from phone"; in.sub = o.getString("inbox"); in.path = o.getString("inbox"); in.icon = "📥"; in.dir = true;
                    items.add(in);
                    status.setText("");
                } else {
                    Item up = new Item(); up.name = ".."; up.sub = "Up one level"; up.icon = "↩"; up.dir = true; up.path = parent(path);
                    items.add(up);
                    org.json.JSONArray a = o.getJSONArray("items");
                    for (int i = 0; i < a.length(); i++) {
                        org.json.JSONObject j = a.getJSONObject(i);
                        Item it = new Item();
                        it.name = j.getString("name"); it.dir = j.getBoolean("dir");
                        it.path = (path.endsWith("\\") ? path : path + "\\") + it.name;
                        it.icon = it.dir ? "📁" : "📄";
                        it.sub = it.dir ? "Folder" : Formatter.formatShortFileSize(this, j.getLong("size")) + " · " + DateFormat.getMediumDateFormat(this).format(new Date((long) j.getDouble("mtime")));
                        items.add(it);
                    }
                    status.setText(a.length() + " items");
                }
            } catch (Exception e) { status.setText("Couldn't read the folder"); }
            adapter.notifyDataSetChanged();
        };
        if (path == null) Api.json(Api.req("/api/roots").build(), cb);
        else Api.json(Api.req("/api/list?path=" + Api.q(path)).build(), cb);
    }

    private void add(org.json.JSONArray a, String icon) throws org.json.JSONException {
        for (int i = 0; i < a.length(); i++) {
            org.json.JSONObject j = a.getJSONObject(i);
            Item it = new Item(); it.name = j.getString("name"); it.path = j.getString("path"); it.sub = it.path; it.icon = icon; it.dir = true;
            if (j.has("total") && j.getLong("total") > 0) {     // drives: show free space and a usage bar
                long t = j.getLong("total"), f = j.getLong("free");
                it.sub = Formatter.formatShortFileSize(this, f) + " free of " + Formatter.formatShortFileSize(this, t);
                it.pct = (int) ((t - f) * 100 / t);
            }
            items.add(it);
        }
    }

    private void menu(Item it) {
        String[] opts = it.dir ? new String[]{"Open on PC", "Delete"} : new String[]{"Download", "Open on PC", "Delete"};
        new MaterialAlertDialogBuilder(this).setTitle(it.name).setItems(opts, (d, w) -> {
            String o = opts[w];
            if (o.equals("Download")) Api.download(this, it.path, it.name);
            else if (o.equals("Open on PC")) Api.json(Api.req("/api/open?path=" + Api.q(it.path)).post(RequestBody.create(new byte[0])).build(),
                (j, e) -> Toast.makeText(this, e != null ? e : "Opened on the PC", Toast.LENGTH_SHORT).show());
            else new MaterialAlertDialogBuilder(this).setTitle("Delete?").setMessage("Move \"" + it.name + "\" to the PC's Recycle Bin?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (d2, w2) -> Api.json(Api.req("/api/item?path=" + Api.q(it.path)).delete().build(),
                    (j, e) -> { if (e != null) Toast.makeText(this, e, Toast.LENGTH_SHORT).show(); load(cur); })).show();
        }).show();
    }

    private void newFolder() {
        if (cur == null) { Toast.makeText(this, "Open a folder first", Toast.LENGTH_SHORT).show(); return; }
        EditText in = new EditText(this);
        in.setHint("Folder name"); in.setInputType(InputType.TYPE_CLASS_TEXT);
        FrameLayout f = new FrameLayout(this); f.setPadding(dp(24), dp(8), dp(24), 0); f.addView(in);
        new MaterialAlertDialogBuilder(this).setTitle("New folder").setView(f).setNegativeButton("Cancel", null)
            .setPositiveButton("Create", (d, w) -> {
                String n = in.getText().toString().trim();
                if (n.isEmpty()) return;
                Api.json(Api.req("/api/mkdir?path=" + Api.q(cur) + "&name=" + Api.q(n)).post(RequestBody.create(new byte[0])).build(),
                    (j, e) -> { if (e != null) Toast.makeText(this, e, Toast.LENGTH_SHORT).show(); load(cur); });
            }).show();
    }

    private String[] meta(Uri u) {
        try (Cursor c = getContentResolver().query(u, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME), s = c.getColumnIndex(OpenableColumns.SIZE);
                return new String[]{n >= 0 ? c.getString(n) : "file", s >= 0 && !c.isNull(s) ? String.valueOf(c.getLong(s)) : "-1"};
            }
        }
        return new String[]{"file", "-1"};
    }

    /** How many bytes of this file the PC already has from an interrupted attempt. */
    private long uploadStatus(String name, long size, String target) {
        String url = "/api/upload-status?name=" + Api.q(name) + "&total=" + size + (target != null ? "&path=" + Api.q(target) : "");
        try (Response r = Api.http().newCall(Api.req(url).build()).execute()) {
            long have = new org.json.JSONObject(r.body().string()).optLong("have", 0);
            return have <= size ? have : 0;
        } catch (Exception e) { return 0; }
    }

    /** Streams each picked file to the current PC folder; if the connection drops it picks up where it stopped. */
    private void upload(List<Uri> uris) {
        busy("");
        final String target = cur;
        new Thread(() -> {
            String err = null; int idx = 0;
            for (Uri u : uris) {
                idx++;
                String[] m = meta(u); String name = m[0]; long size = Long.parseLong(m[1]); int fi = idx;
                runOnUiThread(() -> { status.setText("Uploading " + name + " (" + fi + "/" + uris.size() + ")"); bar.setIndeterminate(false); bar.setProgress(0); });
                boolean ok = false;
                final Transfers.Tx tx = Transfers.begin(name, true, Math.max(size, 0));
                for (int attempt = 0; attempt < 6 && !ok; attempt++) {
                    final long start = size >= 0 ? uploadStatus(name, size, target) : 0;
                    RequestBody body = new RequestBody() {
                        @Override public MediaType contentType() { return MediaType.parse("application/octet-stream"); }
                        @Override public long contentLength() { return size >= 0 ? size - start : -1; }
                        @Override public void writeTo(BufferedSink sink) throws IOException {
                            try (InputStream in = getContentResolver().openInputStream(u)) {
                                long skipped = 0;
                                while (skipped < start) { long k = in.skip(start - skipped); if (k <= 0) break; skipped += k; }
                                byte[] buf = new byte[65536]; long done = start; int n, last = -1;
                                while ((n = in.read(buf)) > 0) {
                                    sink.write(buf, 0, n); done += n; tx.set(done);
                                    int pct = size > 0 ? (int) (done * 100 / size) : 0;
                                    if (pct != last) { last = pct; runOnUiThread(() -> bar.setProgress(pct)); }
                                }
                            }
                        }
                    };
                    String url = "/api/upload?name=" + Api.q(name) + "&total=" + size + "&offset=" + start + (target != null ? "&path=" + Api.q(target) : "");
                    try (Response r = Api.http().newCall(Api.req(url).put(body).build()).execute()) {
                        if (r.isSuccessful()) ok = true;
                        else if (r.code() != 409) { err = "Upload failed (" + r.code() + ")"; break; }   // 409 = offset changed, ask again
                    } catch (IOException e) {
                        try { Thread.sleep(1500); } catch (InterruptedException ie) { break; }
                    }
                }
                if (!ok && err == null) err = "Upload failed (connection lost)";
                if (ok) tx.finish(); else tx.fail();
                if (err != null) break;
            }
            String fe = err;
            runOnUiThread(() -> {
                idle();
                Toast.makeText(this, fe != null ? fe : "Uploaded " + uris.size() + (uris.size() == 1 ? " file" : " files"), Toast.LENGTH_SHORT).show();
                load(cur);
            });
        }).start();
    }

    @Override protected void onStart() { super.onStart(); RemoteClient.I.setListener(this); tick.postDelayed(tickRun, 5000); }
    @Override protected void onStop() { super.onStop(); tick.removeCallbacks(tickRun); }
    @Override public void onState(boolean ok, String error) { if (!ok) finish(); }
    @Override public void onFrame(byte[] d) {}
    @Override public void onPush(String name, long size, String path) { Api.askSave(this, name, size, path); }
}
