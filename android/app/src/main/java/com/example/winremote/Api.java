package com.example.winremote;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.widget.Toast;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import okhttp3.*;
import org.json.JSONObject;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

/** Talks to the PC's file/clipboard API (same address and PIN as the remote connection). */
public final class Api {
    private static final Handler UI = new Handler(Looper.getMainLooper());
    public interface Cb { void done(JSONObject json, String error); }   // always called on the UI thread

    public static String q(String s) { return Uri.encode(s); }

    public static Request.Builder req(String path) {
        RemoteClient rc = RemoteClient.I;
        return new Request.Builder().url("http://" + rc.host + path).header("x-pin", rc.pin);
    }

    /** Client without timeouts, for big transfers. */
    public static OkHttpClient http() {
        return RemoteClient.I.client().newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).writeTimeout(0, TimeUnit.MILLISECONDS).callTimeout(0, TimeUnit.MILLISECONDS).build();
    }

    public static void json(Request r, Cb cb) {
        RemoteClient.I.client().newCall(r).enqueue(new Callback() {
            @Override public void onFailure(Call c, IOException e) { UI.post(() -> cb.done(null, "Can't reach the PC")); }
            @Override public void onResponse(Call c, Response resp) {
                String err = null; JSONObject o = null;
                try (ResponseBody b = resp.body()) {
                    o = new JSONObject(b.string());
                    if (!resp.isSuccessful()) err = o.optString("error", "Error " + resp.code());
                } catch (Exception e) { err = "Unexpected reply from the PC"; }
                JSONObject fo = o; String fe = err;
                UI.post(() -> cb.done(fo, fe));
            }
        });
    }

    /** Downloads a PC file with Android's download manager (background, notification, resumes). */
    public static void download(Context c, String pcPath, String name) {
        RemoteClient rc = RemoteClient.I;
        String safe = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        DownloadManager.Request r = new DownloadManager.Request(Uri.parse("http://" + rc.host + "/api/download?path=" + q(pcPath)));
        r.addRequestHeader("x-pin", rc.pin);
        r.setTitle(safe);
        r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        if (Build.VERSION.SDK_INT >= 29) r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "WinRemote/" + safe);
        else r.setDestinationInExternalFilesDir(c, Environment.DIRECTORY_DOWNLOADS, "WinRemote/" + safe);
        ((DownloadManager) c.getSystemService(Context.DOWNLOAD_SERVICE)).enqueue(r);
        Toast.makeText(c, "Downloading to Downloads/WinRemote", Toast.LENGTH_LONG).show();
    }

    /** Shown when the PC sends a file to the phone. */
    public static void askSave(Activity a, String name, long size, String pcPath) {
        if (a.isFinishing()) return;
        new MaterialAlertDialogBuilder(a).setTitle("File from your PC")
            .setMessage(name + "\n" + Formatter.formatShortFileSize(a, size))
            .setNegativeButton("Ignore", null)
            .setPositiveButton("Save to phone", (d, w) -> download(a, pcPath, name)).show();
    }
}
