package com.example.winremote;

import android.app.usage.StorageStatsManager;
import android.content.Context;
import android.os.StatFs;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import fi.iki.elonen.NanoHTTPD;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.*;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.*;

/**
 * Small HTTP server that lets the PC browse this phone's storage: internal storage plus any SD card / USB drive.
 * Runs only while the "share phone files" switch is on and the app is connected. Same PIN as the remote connection.
 * Downloads and uploads can resume after a dropped connection.
 */
public class PhoneServer extends NanoHTTPD {
    public static final int PORT = 8769;
    private static PhoneServer inst;
    private static Context app;

    private static final class Vol { String name, path; boolean removable; }
    private List<Vol> vols;
    private long volsAt;

    public static synchronized boolean launch(Context c) {
        app = c.getApplicationContext();
        if (inst != null) return true;
        try { inst = new PhoneServer(); inst.start(60_000, false); return true; }
        catch (IOException e) { inst = null; return false; }
    }

    public static synchronized void shutdown() { if (inst != null) { inst.stop(); inst = null; } }

    /** The name you gave the phone (Settings > About phone > Device name), or "Samsung Galaxy S23"-style as a fallback. */
    public static String deviceName() {
        try {
            String n = Settings.Global.getString(app.getContentResolver(), "device_name");
            if (n != null && !n.trim().isEmpty()) return n.trim();
        } catch (Exception ignored) {}
        String m = Build.MODEL == null ? "Phone" : Build.MODEL, mf = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER;
        String s = m.toLowerCase(Locale.ROOT).startsWith(mf.toLowerCase(Locale.ROOT)) || mf.isEmpty() ? m : mf + " " + m;
        return s.isEmpty() ? "Phone" : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private PhoneServer() { super(PORT); }

    private static Response json(Response.Status st, JSONObject o) { return newFixedLengthResponse(st, "application/json", o.toString()); }

    private static Response err(Response.Status st, String msg) {
        try { return json(st, new JSONObject().put("error", msg)); } catch (JSONException e) { return newFixedLengthResponse(st, "text/plain", msg); }
    }

    /** Mounted storage volumes: internal storage first, then SD card / USB drives. */
    private synchronized List<Vol> volumes() {
        if (vols != null && System.currentTimeMillis() - volsAt < 3000) return vols;
        List<Vol> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        try {
            StorageManager sm = (StorageManager) app.getSystemService(Context.STORAGE_SERVICE);
            for (StorageVolume v : sm.getStorageVolumes()) {
                String st = v.getState();
                if (!Environment.MEDIA_MOUNTED.equals(st) && !Environment.MEDIA_MOUNTED_READ_ONLY.equals(st)) continue;
                File dir = null;
                if (Build.VERSION.SDK_INT >= 30) dir = v.getDirectory();
                else { try { dir = new File((String) StorageVolume.class.getMethod("getPath").invoke(v)); } catch (Exception ignored) {} }
                if (dir == null || !dir.isDirectory()) continue;
                String canon = dir.getCanonicalPath();
                if (!seen.add(canon)) continue;
                Vol x = new Vol();
                x.path = canon; x.removable = v.isRemovable();
                x.name = v.isPrimary() ? "Internal storage" : "External storage";      // a second one becomes "External storage 2"
                out.add(x);
            }
        } catch (Exception ignored) {}
        if (out.isEmpty()) {
            try { Vol x = new Vol(); x.path = Environment.getExternalStorageDirectory().getCanonicalPath(); x.name = "Internal storage"; out.add(x); } catch (IOException ignored) {}
        }
        Set<String> names = new HashSet<>();                 // unique names without slashes (they become folder names on the PC)
        for (Vol x : out) {
            String n = x.name.replace('/', '-').replace('\\', '-').trim();
            if (n.isEmpty()) n = "Storage";
            String b = n; int i = 2;
            while (!names.add(b)) b = n + " " + i++;
            x.name = b;
        }
        vols = out; volsAt = System.currentTimeMillis();
        return out;
    }

    /**
     * {total, free} in bytes. On Android 8+ this uses the same source as the Settings app (total = the advertised size such as 128 GB,
     * free = what Settings calls available, which counts clearable cache). File.getTotalSpace() alone under-reports (e.g. ~110 GB for a 128 GB phone).
     */
    private long[] capacity(String path) {
        File f = new File(path);
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                StorageManager sm = (StorageManager) app.getSystemService(Context.STORAGE_SERVICE);
                StorageStatsManager ssm = (StorageStatsManager) app.getSystemService(Context.STORAGE_STATS_SERVICE);
                UUID u = sm.getUuidForPath(f);
                long t = ssm.getTotalBytes(u), fr = ssm.getFreeBytes(u);
                if (t > 0) return new long[]{t, Math.max(0, Math.min(fr, t))};
            } catch (Exception ignored) {}
        }
        try { StatFs st = new StatFs(f.getPath()); return new long[]{st.getTotalBytes(), st.getAvailableBytes()}; }
        catch (Exception e) { return new long[]{f.getTotalSpace(), f.getFreeSpace()}; }
    }

    private Vol volOf(File f) {
        for (Vol v : volumes()) if (f.getPath().equals(v.path) || f.getPath().startsWith(v.path + File.separator)) return v;
        return null;
    }

    private boolean isVolRoot(File f) { for (Vol v : volumes()) if (f.getPath().equals(v.path)) return true; return false; }

    /** Resolves a path and makes sure it stays inside one of the storage volumes. Empty = internal storage. */
    private File resolve(String p) throws IOException {
        File f = new File(p == null || p.isEmpty() ? volumes().get(0).path : p).getCanonicalFile();
        if (volOf(f) == null) throw new SecurityException("Outside the shared storage");
        return f;
    }

    private static File unique(File dir, String name) {
        File f = new File(dir, name);
        int dot = name.lastIndexOf('.'), i = 1;
        String base = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : "";
        while (f.exists()) f = new File(dir, base + " (" + (i++) + ")" + ext);
        return f;
    }

    private static boolean deleteAll(File f) {
        File[] kids = f.isDirectory() ? f.listFiles() : null;
        if (kids != null) for (File k : kids) deleteAll(k);
        return f.delete();
    }

    @Override public Response serve(IHTTPSession s) {
        try {
            Map<String, String> q = s.getParms();
            String pin = s.getHeaders().get("x-pin");
            if (pin == null) pin = q.get("pin");
            if (pin == null || !MessageDigest.isEqual(pin.getBytes(), RemoteClient.I.pin.getBytes())) return err(Response.Status.UNAUTHORIZED, "Wrong PIN");
            switch (s.getUri()) {
                case "/api/list": return list(q.get("path"));
                case "/api/download": return download(q.get("path"), s.getHeaders().get("range"));
                case "/api/upload-status": return uploadStatus(q);
                case "/api/upload": return upload(s, q);
                case "/api/mkdir": {
                    File d = new File(resolve(q.get("path")), new File(q.get("name")).getName());
                    return d.mkdirs() || d.isDirectory() ? json(Response.Status.OK, new JSONObject().put("ok", true)) : err(Response.Status.FORBIDDEN, "Can't create the folder");
                }
                case "/api/move": {      // rename / move inside the shared storage
                    File src = resolve(q.get("path")), dst = resolve(q.get("to"));
                    if (isVolRoot(src)) return err(Response.Status.FORBIDDEN, "Can't move a whole drive");
                    if (dst.exists()) {
                        if (!"1".equals(q.get("overwrite"))) return err(Response.Status.CONFLICT, "Already exists");
                        deleteAll(dst);
                    }
                    File parent = dst.getParentFile();
                    if (parent != null) parent.mkdirs();
                    return src.renameTo(dst) ? json(Response.Status.OK, new JSONObject().put("ok", true)) : err(Response.Status.FORBIDDEN, "Couldn't move it");
                }
                case "/api/item": {
                    if (s.getMethod() != Method.DELETE) return err(Response.Status.METHOD_NOT_ALLOWED, "Use DELETE");
                    File f = resolve(q.get("path"));
                    if (isVolRoot(f)) return err(Response.Status.FORBIDDEN, "Can't delete a whole drive");
                    return deleteAll(f) ? json(Response.Status.OK, new JSONObject().put("ok", true)) : err(Response.Status.FORBIDDEN, "Couldn't delete it");
                }
            }
            return err(Response.Status.NOT_FOUND, "Unknown request");
        } catch (SecurityException e) { return err(Response.Status.FORBIDDEN, e.getMessage());
        } catch (Throwable e) { return err(Response.Status.INTERNAL_ERROR, String.valueOf(e.getMessage())); }   // never let a bad request take the app down
    }

    /** Empty path = the list of drives (with the phone's name and capacity); otherwise the contents of a folder. */
    private Response list(String p) throws Exception {
        if (p == null || p.isEmpty()) {
            JSONArray arr = new JSONArray();
            long tot = 0, fr = 0;
            for (Vol v : volumes()) {
                File d = new File(v.path);
                long[] cap = capacity(v.path);
                long t = cap[0], f = cap[1];
                tot += t; fr += f;
                arr.put(new JSONObject().put("name", v.name).put("dir", true).put("size", 0).put("mtime", d.lastModified())
                    .put("path", v.path).put("removable", v.removable).put("total", t).put("free", f));
            }
            return json(Response.Status.OK, new JSONObject().put("path", "").put("device", deviceName()).put("free", fr).put("total", tot).put("items", arr));
        }
        File d = resolve(p);
        File[] fs = d.listFiles();
        if (fs == null) return err(Response.Status.FORBIDDEN, "Can't read this folder");
        Arrays.sort(fs, (a, b) -> a.isDirectory() != b.isDirectory() ? (a.isDirectory() ? -1 : 1) : a.getName().compareToIgnoreCase(b.getName()));
        JSONArray arr = new JSONArray();
        for (File f : fs) arr.put(new JSONObject().put("name", f.getName()).put("dir", f.isDirectory()).put("size", f.length()).put("mtime", f.lastModified()));
        Vol v = volOf(d);
        long[] vc = capacity(v.path);
        return json(Response.Status.OK, new JSONObject().put("path", d.getPath()).put("device", deviceName()).put("root", v.path).put("volume", v.name)
            .put("free", vc[1]).put("total", vc[0]).put("items", arr));
    }

    private Response download(String p, String range) throws Exception {
        File f = resolve(p);
        if (!f.isFile()) return err(Response.Status.BAD_REQUEST, "Not a file");
        long len = f.length(), start = 0, end = len - 1;
        boolean part = false;
        if (range != null && range.startsWith("bytes=")) {
            String[] r = range.substring(6).split("-", 2);
            try {
                start = Long.parseLong(r[0]);
                if (r.length > 1 && !r[1].isEmpty()) end = Math.min(end, Long.parseLong(r[1]));
                part = true;
            } catch (NumberFormatException ignored) { start = 0; }
        }
        if (part && start >= len) return err(Response.Status.RANGE_NOT_SATISFIABLE, "Nothing left to send");
        FileInputStream in = new FileInputStream(f);
        in.getChannel().position(start);
        long n = Math.max(0, end - start + 1);
        InputStream body = in;
        if (n >= 65536) {                                   // log real transfers, not tiny reads
            Transfers.Tx tx = Transfers.begin(f.getName(), true, n);
            body = new FilterInputStream(in) {
                @Override public int read(byte[] b, int o, int l) throws IOException { int got = super.read(b, o, l); if (got > 0) tx.add(got); else if (got < 0) tx.finish(); return got; }
                @Override public void close() throws IOException { super.close(); tx.finish(); }
            };
        }
        Response r = newFixedLengthResponse(part ? Response.Status.PARTIAL_CONTENT : Response.Status.OK, "application/octet-stream", body, n);
        r.addHeader("Accept-Ranges", "bytes");
        r.addHeader("Content-Disposition", "attachment; filename*=UTF-8''" + URLEncoder.encode(f.getName(), "UTF-8").replace("+", "%20"));
        if (part) r.addHeader("Content-Range", "bytes " + start + "-" + end + "/" + len);
        return r;
    }

    private static File partFile(File dir, Map<String, String> q) {
        return new File(dir, new File(q.get("name")).getName() + "." + (q.get("total") == null ? "-1" : q.get("total")) + ".part");
    }

    private Response uploadStatus(Map<String, String> q) throws Exception {
        File part = partFile(resolve(q.get("path")), q);
        return json(Response.Status.OK, new JSONObject().put("have", part.exists() ? part.length() : 0));
    }

    /** PUT body appended to "<name>.<total>.part" starting at ?offset (must equal what we already have); renamed when complete. */
    private Response upload(IHTTPSession s, Map<String, String> q) throws Exception {
        if (s.getMethod() != Method.PUT) return err(Response.Status.METHOD_NOT_ALLOWED, "Use PUT");
        File dir = resolve(q.get("path"));
        dir.mkdirs();
        long total = Long.parseLong(q.get("total") == null ? "-1" : q.get("total"));
        long off = Long.parseLong(q.get("offset") == null ? "0" : q.get("offset"));
        File part = partFile(dir, q);
        if ("1".equals(q.get("fresh"))) part.delete();     // start over, ignoring an old partial file
        long have = part.exists() ? part.length() : 0;
        if (off != have) return json(Response.Status.CONFLICT, new JSONObject().put("error", "offset").put("have", have));
        long left = Long.parseLong(s.getHeaders().getOrDefault("content-length", "0"));
        Transfers.Tx tx = left >= 65536 ? Transfers.begin(new File(q.get("name")).getName(), false, left) : null;
        try (OutputStream out = new FileOutputStream(part, off > 0)) {
            byte[] buf = new byte[65536];
            InputStream in = s.getInputStream();
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                out.write(buf, 0, n); left -= n;
                if (tx != null) tx.add(n);
            }
        } finally { if (tx != null) tx.finish(); }
        if (total >= 0 && part.length() < total) return json(Response.Status.OK, new JSONObject().put("partial", part.length()));
        String fname = new File(q.get("name")).getName();
        boolean over = "1".equals(q.get("overwrite"));      // overwrite = replace an existing file instead of making "name (1)"
        File dest = over ? new File(dir, fname) : unique(dir, fname);
        if (over) dest.delete();
        part.renameTo(dest);
        return json(Response.Status.OK, new JSONObject().put("saved", dest.getPath()));
    }
}
