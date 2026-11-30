package com.example.winremote;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.util.ArrayList;
import java.util.List;

public class ConnectActivity extends AppCompatActivity implements RemoteClient.Listener {
    private final List<Discovery.Pc> pcs = new ArrayList<>();
    private ArrayAdapter<Discovery.Pc> adapter;
    private TextView status, err;
    private Button rescan;
    private View progress;
    private SharedPreferences prefs;
    private String host;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_connect);
        prefs = getSharedPreferences("remote", MODE_PRIVATE);
        status = findViewById(R.id.status); err = findViewById(R.id.err); rescan = findViewById(R.id.rescan); progress = findViewById(R.id.progress);
        adapter = new ArrayAdapter<Discovery.Pc>(this, R.layout.item_pc, R.id.name, pcs) {
            @Override public View getView(int i, View v, ViewGroup p) {
                v = super.getView(i, v, p);
                Discovery.Pc pc = getItem(i);
                ((TextView) v.findViewById(R.id.name)).setText(pc.name);
                ((TextView) v.findViewById(R.id.ip)).setText(pc.host);
                ((TextView) v.findViewById(R.id.avatar)).setText(pc.name.isEmpty() ? "PC" : pc.name.substring(0, 1).toUpperCase());
                return v;
            }
        };
        ListView list = findViewById(R.id.list);
        list.setAdapter(adapter);
        list.setEmptyView(findViewById(R.id.empty));
        list.setOnItemClickListener((a, v, i, id) -> prompt(pcs.get(i)));
        rescan.setOnClickListener(v -> scan());
        findViewById(R.id.manual).setOnClickListener(v -> prompt(null));
    }

    @Override protected void onResume() {
        super.onResume();
        RemoteClient.I.setListener(this);
        scan();
    }

    private void scan() {
        pcs.clear(); adapter.notifyDataSetChanged();
        status.setText("Searching your Wi-Fi…"); rescan.setEnabled(false); progress.setVisibility(View.VISIBLE);
        Discovery.scan(new Discovery.Cb() {
            public void onFound(Discovery.Pc pc) { pcs.add(pc); adapter.notifyDataSetChanged(); status.setText(pcs.size() + " found"); }
            public void onDone() {
                rescan.setEnabled(true); progress.setVisibility(View.GONE);
                status.setText(pcs.isEmpty() ? "No PCs found" : pcs.size() + (pcs.size() == 1 ? " PC found" : " PCs found"));
            }
        });
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    /** pc == null means "add by address". */
    private void prompt(Discovery.Pc pc) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(24), dp(8), dp(24), 0);
        EditText h = null;
        if (pc == null) { h = new EditText(this); h.setHint("PC address (192.168.1.5)"); l.addView(h); }
        EditText pin = new EditText(this);
        pin.setHint("PIN shown on the PC");
        pin.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        if (pc != null) pin.setText(prefs.getString("pin_" + pc.host, ""));
        l.addView(pin);
        final EditText hf = h;
        new MaterialAlertDialogBuilder(this).setTitle(pc == null ? "Add PC" : pc.name).setView(l)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Connect", (d, w) -> {
                String a = pc != null ? pc.host + ":" + pc.port : hf.getText().toString().trim();
                if (a.isEmpty()) return;
                if (!a.contains(":")) a += ":8765";
                host = a.split(":")[0];
                prefs.edit().putString("pin_" + host, pin.getText().toString().trim()).apply();
                err.setText("Connecting…");
                RemoteClient.I.connect(a, pin.getText().toString().trim());
            }).show();
    }

    @Override public void onState(boolean ok, String error) {
        if (ok) { err.setText(""); startActivity(new Intent(this, RemoteActivity.class)); }
        else if (error != null) err.setText(error);
    }

    @Override public void onFrame(byte[] d) {}
}
