const {
  app,
  BrowserWindow,
  ipcMain,
  desktopCapturer,
  screen,
  clipboard,
  shell,
  dialog,
  Notification,
} = require("electron");
const http = require("http");
const { WebSocketServer } = require("ws");
const {
  mouse,
  keyboard,
  Key,
  Button,
  Point,
} = require("@nut-tree-fork/nut-js");
const fs = require("fs"),
  path = require("path"),
  os = require("os"),
  crypto = require("crypto");
const { exec, execSync, spawn } = require("child_process");
const dgram = require("dgram");

// A problem in one request must never close the app or drop the phone: log it (see log.txt in the app's data folder) and carry on.
const logFile = () => path.join(app.getPath("userData"), "log.txt");
function log(...a) {
  try {
    fs.appendFileSync(
      logFile(),
      new Date().toISOString() +
        " " +
        a.map((x) => (x && x.stack) || String(x)).join(" ") +
        "\n",
    );
  } catch {}
}
process.on("uncaughtException", (e) => log("uncaughtException", e));
process.on("unhandledRejection", (e) => log("unhandledRejection", e));

const PORT = 8765;
mouse.config.autoDelayMs = 0;
keyboard.config.autoDelayMs = 0;

// ---- PIN (kept between launches so the phone only pairs once) ----
let PIN;
const pinFile = () => path.join(app.getPath("userData"), "pin.txt");
function newPin() {
  PIN = String(crypto.randomInt(0, 1e6)).padStart(6, "0");
  fs.writeFileSync(pinFile(), PIN);
  return PIN;
}
function loadPin() {
  try {
    PIN = fs.readFileSync(pinFile(), "utf8").trim();
  } catch {}
  if (!/^\d{6}$/.test(PIN || "")) newPin();
}
const lanIps = () =>
  Object.values(os.networkInterfaces())
    .flat()
    .filter((i) => i.family === "IPv4" && !i.internal)
    .map((i) => i.address);

// ---- input injection ----
const BTN = { left: Button.LEFT, right: Button.RIGHT, middle: Button.MIDDLE };
const KEYS = {
  enter: Key.Enter,
  backspace: Key.Backspace,
  esc: Key.Escape,
  tab: Key.Tab,
  space: Key.Space,
  delete: Key.Delete,
  up: Key.Up,
  down: Key.Down,
  left: Key.Left,
  right: Key.Right,
  ctrl: Key.LeftControl,
  alt: Key.LeftAlt,
  shift: Key.LeftShift,
  win: Key.LeftSuper,
  volumeup: Key.AudioVolUp,
  volumedown: Key.AudioVolDown,
  volumemute: Key.AudioMute,
  playpause: Key.AudioPlay,
  nexttrack: Key.AudioNext,
  prevtrack: Key.AudioPrev,
};
const key = (n) => KEYS[n] ?? Key[n.toUpperCase()];
const POWER = {
  lock: "rundll32.exe user32.dll,LockWorkStation",
  sleep: "rundll32.exe powrprof.dll,SetSuspendState 0,1,0",
  restart: "shutdown /r /t 5",
  shutdown: "shutdown /s /t 5",
  cancel: "shutdown /a",
};

let cur = null,
  curT = 0; // cached cursor position: avoids asking Windows for it on every move
let q = Promise.resolve(),
  mx = 0,
  my = 0,
  moveQueued = false,
  rx = 0,
  ry = 0,
  sc = 0;
async function flushMove() {
  moveQueued = false;
  rx += mx;
  ry += my;
  mx = my = 0;
  const ix = Math.trunc(rx),
    iy = Math.trunc(ry);
  rx -= ix;
  ry -= iy;
  if (ix || iy) {
    if (!cur || Date.now() - curT > 300) cur = await mouse.getPosition(); // re-sync if idle (you may have used the real mouse)
    cur = new Point(cur.x + ix, cur.y + iy);
    await mouse.setPosition(cur);
    curT = Date.now();
  }
}
async function act(m) {
  switch (m.t) {
    case "click":
      await mouse.click(BTN[m.b] || Button.LEFT);
      break;
    case "down":
      await mouse.pressButton(BTN[m.b] || Button.LEFT);
      break;
    case "up":
      await mouse.releaseButton(BTN[m.b] || Button.LEFT);
      break;
    case "scroll": {
      sc += m.dy;
      const n = Math.trunc(sc / 15);
      sc -= n * 15;
      if (n > 0) await mouse.scrollUp(n);
      else if (n < 0) await mouse.scrollDown(-n);
      break;
    }
    case "abs": {
      cur = null;
      const d = screen.getPrimaryDisplay(),
        f = d.scaleFactor;
      await mouse.setPosition(
        new Point(
          Math.round(m.x * d.size.width * f),
          Math.round(m.y * d.size.height * f),
        ),
      );
      await mouse.click(BTN[m.b] || Button.LEFT);
      break;
    }
    case "text":
      if (/^[\x20-\x7e]+$/.test(m.text)) await keyboard.type(m.text);
      else {
        // non-ASCII (Arabic, etc.): paste through the clipboard
        const old = clipboard.readText();
        clipboard.writeText(m.text);
        await keyboard.pressKey(Key.LeftControl, Key.V);
        await keyboard.releaseKey(Key.LeftControl, Key.V);
        setTimeout(() => clipboard.writeText(old), 400);
      }
      break;
    case "bs":
      for (let i = 0; i < m.n; i++) await keyboard.type(Key.Backspace);
      break;
    case "key": {
      const ks = m.keys.map(key);
      await keyboard.pressKey(...ks);
      await keyboard.releaseKey(...ks.reverse());
      break;
    }
    case "power":
      if (POWER[m.a]) exec(POWER[m.a]);
      break;
  }
}

// ---- screen streaming (JPEG frames over the same socket) ----
function screenCtl(ws, m) {
  clearTimeout(ws.timer);
  ws.streaming = false;
  ws.video = false;
  if (!m.on) {
    if (!videoClients().length) stopHelper();
    return;
  }
  if (
    m.mode === "h264" &&
    startHelper({
      w: Math.min(m.vw || 1280, 1920),
      fps: Math.min(m.fps || 30, 60),
      kbps: m.kbps || 4000,
      gpu: m.gpu,
    })
  ) {
    ws.video = true;
    ws.waitKey = true;
    return;
  }
  ws.streaming = true;
  const delay = 1000 / Math.min(m.fps || 8, 30),
    w = Math.min(m.w || 1000, 1920),
    jq = Math.min(Math.max(m.q || 55, 20), 95);
  const loop = async () => {
    if (!ws.streaming || ws.readyState !== 1) return;
    const t0 = Date.now();
    try {
      if (ws.bufferedAmount < 2e6) {
        const d = screen.getPrimaryDisplay(),
          h = Math.round((w * d.size.height) / d.size.width);
        const src = await desktopCapturer.getSources({
          types: ["screen"],
          thumbnailSize: { width: w, height: h },
        });
        const s = src.find((x) => x.display_id === String(d.id)) || src[0];
        ws.send(s.thumbnail.toJPEG(jq));
      }
    } catch (e) {
      console.error(e);
    }
    ws.timer = setTimeout(loop, Math.max(0, delay - (Date.now() - t0)));
  };
  loop();
}

// ---- settings (GPU encoding on/off), kept between launches ----
const settingsFile = () => path.join(app.getPath("userData"), "settings.json");
let settings = { gpu: true, files: true, dataCable: false };
function loadSettings() {
  try {
    settings = {
      ...settings,
      ...JSON.parse(fs.readFileSync(settingsFile(), "utf8")),
    };
  } catch {}
  if (!settings.davToken) {
    settings.davToken = crypto.randomBytes(8).toString("hex");
    saveSettings();
  } // secret part of the drive's address
}
function saveSettings() {
  try {
    fs.writeFileSync(settingsFile(), JSON.stringify(settings));
  } catch {}
}

// ---- H.264 capture helper (wr-capture.exe), shared by all streaming phones ----
const HELPER = app.isPackaged
  ? path.join(process.resourcesPath, "bin", "wr-capture.exe")
  : path.join(__dirname, "bin", "wr-capture.exe");
let helper = null,
  helperKey = "",
  lastCfg = null,
  hbuf = Buffer.alloc(0);
const videoClients = () =>
  wss ? [...wss.clients].filter((c) => c.video && c.readyState === 1) : [];
function stopHelper() {
  if (helper) {
    const p = helper;
    helper = null;
    p.kill();
  }
}
function startHelper(cfg) {
  lastCfg = cfg;
  const gpu = cfg.gpu ?? settings.gpu; // the phone's choice wins; otherwise the checkbox in this app
  const key = `${cfg.w} ${cfg.fps} ${cfg.kbps} ${gpu}`;
  if (helper && helperKey === key) {
    helper.stdin.write("K\n");
    return true;
  } // same settings: just ask for a keyframe
  stopHelper();
  if (!fs.existsSync(HELPER)) return false; // not built: caller falls back to JPEG
  helperKey = key;
  hbuf = Buffer.alloc(0);
  const p = spawn(
    HELPER,
    [cfg.w, cfg.fps, cfg.kbps, gpu ? "gpu" : "cpu"].map(String),
    { stdio: ["pipe", "pipe", "inherit"], windowsHide: true },
  );
  helper = p;
  p.stdin.on("error", () => {});
  p.stdout.on("data", (d) => {
    hbuf = Buffer.concat([hbuf, d]);
    while (hbuf.length >= 5) {
      const n = hbuf.readUInt32LE(0);
      if (hbuf.length < 4 + n) break;
      const isKey = hbuf[4] & 1,
        data = hbuf.subarray(5, 4 + n);
      hbuf = hbuf.subarray(4 + n);
      for (const c of videoClients()) {
        if (c.bufferedAmount > 1e6) {
          c.waitKey = true;
          helper && helper.stdin.write("K\n");
          continue;
        } // phone too slow: resync on next keyframe
        if (c.waitKey && !isKey) continue;
        c.waitKey = false;
        c.send(data);
      }
    }
  });
  p.on("exit", () => {
    if (helper === p) {
      helper = null;
      if (videoClients().length) setTimeout(() => startHelper(cfg), 1000);
    }
  });
  return true;
}

// ---- file transfer + clipboard API (HTTP, same port, same PIN) ----
const pinOk = (p) => {
  const a = Buffer.from(p),
    b = Buffer.from(PIN);
  return a.length === b.length && crypto.timingSafeEqual(a, b);
};
const json = (res, code, obj) => {
  res.writeHead(code, { "Content-Type": "application/json" });
  res.end(JSON.stringify(obj));
};
const inboxDir = () => path.join(app.getPath("downloads"), "WinRemote");
function uniquePath(dir, name) {
  const ext = path.extname(name),
    base = path.basename(name, ext);
  let p = path.join(dir, name),
    i = 1;
  while (fs.existsSync(p)) p = path.join(dir, `${base} (${i++})${ext}`);
  return p;
}
// Capacity of every drive (C:, D:, E: ...). Empty card readers / CD drives are skipped.
async function diskInfo() {
  const out = await Promise.all(
    [..."CDEFGHIJKLMNOPQRSTUVWXYZ"].map(async (L) => {
      const p = L + ":\\";
      try {
        const s = await fs.promises.statfs(p),
          total = s.blocks * s.bsize;
        return total
          ? { name: L + ":", path: p, total, free: s.bavail * s.bsize }
          : null;
      } catch {
        return null;
      }
    }),
  );
  return out.filter(Boolean);
}
function places() {
  return ["desktop", "documents", "downloads", "pictures", "music", "videos"]
    .map((k) => {
      try {
        return { name: k[0].toUpperCase() + k.slice(1), path: app.getPath(k) };
      } catch {
        return null;
      }
    })
    .filter(Boolean);
}
async function readBody(req, max = 1 << 20) {
  let b = "";
  for await (const c of req) {
    b += c;
    if (b.length > max) throw new Error("too large");
  }
  return b;
}
async function api(req, res, u) {
  if (!pinOk(req.headers["x-pin"] || u.searchParams.get("pin") || ""))
    return json(res, 401, { error: "Wrong PIN" });
  if (u.pathname === "/api/disks")
    return json(res, 200, { disks: await diskInfo() }); // capacity only: allowed even if file access is off
  if (!settings.files)
    return json(res, 403, {
      error: "File access is turned off in the Windows app",
    });
  const p = u.searchParams.get("path") || "";
  switch (u.pathname) {
    case "/api/roots":
      return json(res, 200, {
        places: places(),
        drives: await diskInfo(),
        inbox: inboxDir(),
      });
    case "/api/list": {
      const out = [];
      for (const e of await fs.promises.readdir(p, { withFileTypes: true })) {
        try {
          const st = await fs.promises.stat(path.join(p, e.name));
          out.push({
            name: e.name,
            dir: st.isDirectory(),
            size: st.size,
            mtime: st.mtimeMs,
          });
        } catch {}
      }
      out.sort(
        (a, b) =>
          b.dir - a.dir ||
          a.name.localeCompare(b.name, undefined, {
            numeric: true,
            sensitivity: "base",
          }),
      );
      return json(res, 200, { path: p, items: out });
    }
    case "/api/download": {
      const st = await fs.promises.stat(p);
      if (!st.isFile()) return json(res, 400, { error: "Not a file" });
      let start = 0,
        end = st.size - 1,
        code = 200;
      const m = /^bytes=(\d*)-(\d*)$/.exec(req.headers.range || "");
      if (m && m[1] !== "") {
        start = +m[1];
        code = 206;
        if (m[2] !== "") end = Math.min(end, +m[2]);
        if (start >= st.size) {
          res.writeHead(416, { "Content-Range": `bytes */${st.size}` });
          return res.end();
        }
      }
      const h = {
        "Content-Type": "application/octet-stream",
        "Content-Length": Math.max(0, end - start + 1),
        "Accept-Ranges": "bytes",
        ETag: `"${st.size}-${Math.floor(st.mtimeMs)}"`,
        "Content-Disposition": `attachment; filename*=UTF-8''${encodeURIComponent(path.basename(p))}`,
      };
      if (code === 206) h["Content-Range"] = `bytes ${start}-${end}/${st.size}`;
      res.writeHead(code, h);
      if (st.size === 0) return res.end();
      fs.createReadStream(p, { start, end })
        .on("error", () => res.destroy())
        .pipe(res);
      return;
    }
    case "/api/upload-status": {
      const dir = p || inboxDir(),
        name = path.basename(u.searchParams.get("name") || ""),
        total = u.searchParams.get("total") || "-1";
      try {
        return json(res, 200, {
          have: (
            await fs.promises.stat(path.join(dir, `${name}.${total}.part`))
          ).size,
        });
      } catch {
        return json(res, 200, { have: 0 });
      }
    }
    case "/api/upload": {
      // resumable: body is appended to "<name>.<total>.part" from ?offset, renamed when complete
      if (req.method !== "PUT") return json(res, 405, { error: "Use PUT" });
      const dir = p || inboxDir();
      await fs.promises.mkdir(dir, { recursive: true });
      const name = path.basename(u.searchParams.get("name") || "upload.bin"),
        totalS = u.searchParams.get("total") || "-1";
      const total = +totalS,
        offset = +(u.searchParams.get("offset") || 0);
      const part = path.join(dir, `${name}.${totalS}.part`);
      const have = fs.existsSync(part) ? fs.statSync(part).size : 0;
      if (offset !== have) {
        req.resume();
        return json(res, 409, { error: "offset", have });
      }
      await new Promise((ok, bad) =>
        require("stream").pipeline(
          req,
          fs.createWriteStream(part, { flags: offset ? "a" : "w" }),
          (e) => (e ? bad(e) : ok()),
        ),
      );
      const size = fs.statSync(part).size;
      if (total >= 0 && size < total) return json(res, 200, { partial: size });
      const dest = uniquePath(dir, name);
      await fs.promises.rename(part, dest);
      if (win && !win.isDestroyed())
        win.webContents.send("received", path.basename(dest));
      return json(res, 200, { saved: dest });
    }
    case "/api/mkdir":
      await fs.promises.mkdir(
        path.join(p, path.basename(u.searchParams.get("name") || "")),
        { recursive: true },
      );
      return json(res, 200, { ok: true });
    case "/api/item":
      if (req.method !== "DELETE")
        return json(res, 405, { error: "Use DELETE" });
      await shell.trashItem(p);
      return json(res, 200, { ok: true });
    case "/api/open": {
      const err = await shell.openPath(p);
      return json(res, err ? 400 : 200, err ? { error: err } : { ok: true });
    }
    case "/api/clip":
      if (req.method === "POST") {
        clipboard.writeText(await readBody(req));
        return json(res, 200, { ok: true });
      }
      return json(res, 200, { text: clipboard.readText() });
  }
  return json(res, 404, { error: "Unknown request" });
}

// ---- browse the phone's files (the phone runs a small server while "share" is switched on) ----
let fwin = null;
const enc = encodeURIComponent,
  sleep = (ms) => new Promise((r) => setTimeout(r, ms));
function phone() {
  if (!wss) return null;
  for (const c of wss.clients)
    if (c.phonePort > 0 && c.readyState === 1)
      return { ip: c.phoneIp, port: c.phonePort, name: c.phoneName || "Phone" };
  return null;
}
function notifyPhone() {
  dirCache.clear();
  const ph = phone(),
    on = ph ? ph.name : "";
  [win, fwin].forEach(
    (w) => w && !w.isDestroyed() && w.webContents.send("phone", on),
  );
  if (!on) {
    clearTimeout(goneTimer);
    goneTimer = setTimeout(() => {
      if (!phone()) unmountAll();
    }, 10000);
  } // phone gone for 10 s: disconnect its drives
  if (on && !phoneWasOn && settings.dataCable) setTimeout(autoCable, 1500); // phone plugged in: connect its drives
  phoneWasOn = !!on;
}
function phoneReq(pathQs, { method = "GET", headers = {}, body } = {}) {
  const ph = phone();
  if (!ph)
    return Promise.reject(
      new Error(
        "The phone is not sharing its files. Turn it on in the phone app (More tab).",
      ),
    );
  return new Promise((ok, bad) => {
    const r = http.request(
      {
        host: ph.ip,
        port: ph.port,
        path: pathQs,
        method,
        headers: { "x-pin": PIN, ...headers },
      },
      ok,
    );
    r.on("error", bad);
    r.setTimeout(30000, () => r.destroy(new Error("The phone did not answer"))); // a stuck request must not pile up
    if (body && body.pipe) body.pipe(r);
    else r.end(body);
  });
}
async function phoneJson(pathQs, opts) {
  const res = await phoneReq(pathQs, opts);
  let b = "";
  for await (const c of res) b += c;
  const o = JSON.parse(b || "{}");
  if (res.statusCode >= 400)
    throw new Error(o.error || "Phone replied " + res.statusCode);
  return o;
}
const piped = (a, b) =>
  new Promise((ok, bad) =>
    require("stream").pipeline(a, b, (e) => (e ? bad(e) : ok())),
  );

async function pfDownload(remote, dest, onPct) {
  // resumes from the .part file if the connection drops
  const part = dest + ".part";
  for (let attempt = 0; ; attempt++) {
    try {
      let have = fs.existsSync(part) ? fs.statSync(part).size : 0;
      const res = await phoneReq("/api/download?path=" + enc(remote), {
        headers: have ? { Range: `bytes=${have}-` } : {},
      });
      if (res.statusCode === 416) {
        res.resume();
        break;
      } // already complete
      if (res.statusCode >= 400) {
        res.resume();
        throw new Error("Phone replied " + res.statusCode);
      }
      const resumed = res.statusCode === 206;
      if (!resumed) have = 0;
      const total = have + (+res.headers["content-length"] || 0);
      let got = have;
      res.on("data", (c) => {
        got += c.length;
        if (total) onPct(Math.floor((got * 100) / total));
      });
      await piped(
        res,
        fs.createWriteStream(part, { flags: resumed ? "a" : "w" }),
      );
      break;
    } catch (e) {
      if (attempt >= 5) throw e;
      await sleep(1500);
    }
  }
  fs.renameSync(part, dest);
}

async function pfUpload(dir, file, onPct) {
  // asks the phone how much it already has, sends the rest
  const total = fs.statSync(file).size,
    q = `path=${enc(dir)}&name=${enc(path.basename(file))}&total=${total}`;
  for (let attempt = 0; ; attempt++) {
    try {
      let have = 0;
      try {
        have = (await phoneJson(`/api/upload-status?${q}`)).have || 0;
      } catch {}
      if (have > total) have = 0;
      const rs = fs.createReadStream(file, { start: have });
      let sent = have;
      rs.on("data", (c) => {
        sent += c.length;
        if (total) onPct(Math.floor((sent * 100) / total));
      });
      const res = await phoneReq(`/api/upload?${q}&offset=${have}`, {
        method: "PUT",
        headers: { "Content-Length": total - have },
        body: rs,
      });
      res.resume();
      if (res.statusCode === 409) continue; // offset changed: ask again
      if (res.statusCode >= 400)
        throw new Error("Phone replied " + res.statusCode);
      return;
    } catch (e) {
      if (attempt >= 5) throw e;
      await sleep(1500);
    }
  }
}

const pfProg = (name, pct) =>
  fwin &&
  !fwin.isDestroyed() &&
  fwin.webContents.send("pf:progress", { name, pct });
const fail = (e) => ({ error: e.message });
function openPhoneWindow() {
  if (fwin && !fwin.isDestroyed()) {
    if (fwin.isMinimized()) fwin.restore();
    fwin.focus();
    return;
  }
  fwin = new BrowserWindow({
    width: 980,
    height: 680,
    minWidth: 660,
    autoHideMenuBar: true,
    backgroundColor: "#0d1117",
    title: "Phone files",
    icon: path.join(__dirname, "icon.png"),
    titleBarStyle: "hidden",
    titleBarOverlay: { color: "#0d1117", symbolColor: "#e8edf5", height: 38 },
    webPreferences: {
      preload: path.join(__dirname, "preload-files.js"),
      contextIsolation: true,
    },
  });
  fwin.loadFile("files.html");
}
ipcMain.handle("pf:open", () => openPhoneWindow());
ipcMain.handle("pf:phone", () => (phone() ? phone().name : ""));
ipcMain.handle("pf:volumes", () =>
  phoneJson("/api/list?path=").catch(() => null),
);
ipcMain.handle("pf:list", (_, p) =>
  phoneJson("/api/list?path=" + enc(p || "")).catch(fail),
);
ipcMain.handle("pf:mkdir", (_, dir, name) =>
  phoneJson(`/api/mkdir?path=${enc(dir)}&name=${enc(name)}`, {
    method: "POST",
  }).catch(fail),
);
ipcMain.handle("pf:delete", (_, p) =>
  phoneJson("/api/item?path=" + enc(p), { method: "DELETE" }).catch(fail),
);
ipcMain.handle("pf:download", async (_, remote, name) => {
  const r = await dialog.showSaveDialog(fwin, {
    defaultPath: path.join(app.getPath("downloads"), name),
  });
  if (r.canceled) return {};
  try {
    await pfDownload(remote, r.filePath, (pct) => pfProg(name, pct));
    pfProg(name, 100);
    return { saved: r.filePath };
  } catch (e) {
    return fail(e);
  }
});
ipcMain.handle("pf:upload", async (_, dir, paths) => {
  if (!paths || !paths.length) {
    const r = await dialog.showOpenDialog(fwin, {
      properties: ["openFile", "multiSelections"],
    });
    if (r.canceled) return {};
    paths = r.filePaths;
  }
  try {
    for (const f of paths) {
      if (!fs.statSync(f).isFile()) continue;
      await pfUpload(dir, f, (pct) => pfProg(path.basename(f), pct));
      pfProg(path.basename(f), 100);
    }
    return { ok: paths.length };
  } catch (e) {
    return fail(e);
  }
});

// ---- WebDAV bridge: shows the phone's files as a drive in File Explorer ("This PC") ----
// Windows maps http://127.0.0.1:8770/<secret>/ as a network drive. Only this PC can reach it (loopback) and every request is
// translated into calls to the phone's file server, so it works only while the phone is connected and sharing.
const DAV_PORT = 8770;
const dirCache = new Map();
const xesc = (s) =>
  String(s).replace(
    /[<>&"']/g,
    (c) =>
      ({
        "<": "&lt;",
        ">": "&gt;",
        "&": "&amp;",
        '"': "&quot;",
        "'": "&apos;",
      })[c],
  );
const inflight = new Map();
async function dirList(pp) {
  const c = dirCache.get(pp);
  if (c && Date.now() - c.t < 4000) return c.r; // Explorer asks for the same folder many times
  if (inflight.has(pp)) return inflight.get(pp); // ...often at the same moment: ask the phone once
  const pr = phoneJson("/api/list?path=" + enc(pp))
    .then((r) => {
      dirCache.set(pp, { t: Date.now(), r });
      return r;
    })
    .finally(() => inflight.delete(pp));
  inflight.set(pp, pr);
  return pr;
}
function davPathOf(u) {
  // path inside the share, or null if it isn't ours / is unsafe
  const parts = u.pathname
    .split("/")
    .filter(Boolean)
    .map((x) => {
      try {
        return decodeURIComponent(x);
      } catch {
        return null;
      }
    });
  if (
    parts[0] !== settings.davToken ||
    parts
      .slice(1)
      .some((x) => x === null || x === "." || x === ".." || /[\\/]/.test(x))
  )
    return null;
  const rest = parts.slice(1);
  return rest.length ? "/" + rest.join("/") : "/";
}
// The phone is ONE drive in This PC. Its top level has one folder per storage (Internal storage, SD card, ...); the drive's capacity bar
// is the total of all of them. Per-storage free/total space is shown in the app's Phone storage card and the Phone files window.
async function vols() {
  const t = await dirList("");
  return t.items.map((v) => ({ ...v, slug: v.name })); // the folder name inside the drive is the storage's own name
}
async function volIni(v) {
  // desktop.ini that makes a storage folder look like a drive: icon + "X free of Y" tooltip
  const x = (await dirList("")).items.find((i) => i.name === v.name) || v;
  const text = `[.ShellClassInfo]\r\nIconResource=${iconFile(x.removable ? "sdcard.ico" : "phone.ico")},0\r\nInfoTip=${x.name}: ${fmtB(x.free)} free of ${fmtB(x.total)}\r\n`;
  return Buffer.concat([
    Buffer.from([0xff, 0xfe]),
    Buffer.from(text, "utf16le"),
  ]);
}
async function volBySeg(seg) {
  // a name is "<storage> - X free of Y" and Y/X change as you copy, so match on the storage's own name at the start
  const vs = (await vols()).sort((a, b) => b.name.length - a.name.length);
  return vs.find((v) => seg === v.name || seg.startsWith(v.name + " \u2014 "));
}
async function davStat(dp) {
  if (dp === "/")
    return { name: "", dir: true, size: 0, mtime: Date.now(), top: true };
  const segs = dp.split("/").filter(Boolean);
  const v = await volBySeg(segs[0]);
  if (!v) return null;
  if (segs.length === 1)
    return { ...v, name: segs[0], pp: v.path, volume: true, attrs: "00000011" }; // read-only folder: Explorer then honours its desktop.ini
  if (
    segs.length === 2 &&
    segs[1].toLowerCase() === "desktop.ini" &&
    !(await dirList(v.path)).items.some(
      (x) => x.name.toLowerCase() === "desktop.ini",
    )
  ) {
    const buf = await volIni(v);
    return {
      name: "desktop.ini",
      dir: false,
      size: buf.length,
      mtime: Date.now(),
      virtual: buf,
      attrs: "00000006",
    }; // hidden + system
  }
  const name = segs[segs.length - 1],
    parent =
      v.path + (segs.length > 2 ? "/" + segs.slice(1, -1).join("/") : "");
  const e = (await dirList(parent)).items.find((x) => x.name === name);
  return e && { ...e, pp: v.path + "/" + segs.slice(1).join("/") };
}
async function davPhonePath(dp) {
  // dav path -> real path on the phone (null for the top level)
  const segs = dp.split("/").filter(Boolean);
  if (!segs.length) return null;
  const v = await volBySeg(segs[0]);
  return v
    ? v.path + (segs.length > 1 ? "/" + segs.slice(1).join("/") : "")
    : null;
}
const davHref = (d) =>
  "/" + settings.davToken + d.split("/").map(encodeURIComponent).join("/");
function davEntry(href, e, q) {
  const d = new Date(e.mtime);
  return (
    `<D:response><D:href>${href}</D:href><D:propstat><D:prop><D:displayname>${xesc(e.name)}</D:displayname>` +
    `<D:resourcetype>${e.dir ? "<D:collection/>" : ""}</D:resourcetype>` +
    (e.dir
      ? ""
      : `<D:getcontentlength>${e.size}</D:getcontentlength><D:getcontenttype>application/octet-stream</D:getcontenttype>`) +
    `<D:getlastmodified>${d.toUTCString()}</D:getlastmodified><D:creationdate>${d.toISOString()}</D:creationdate>` +
    (e.attrs
      ? `<Z:Win32FileAttributes>${e.attrs}</Z:Win32FileAttributes>`
      : "") +
    // Explorer binds each storage folder to this real WebDAV folder to draw the tile. It reads the capacity bar from
    // these WebDAV quota properties, NOT from the shell extension's IShellFolder2 columns. Omitting them makes Explorer
    // treat the folder as 100% full, so the bar is red all the way across even when the text columns show the right numbers.
    (q
      ? `<D:quota-available-bytes>${q.free}</D:quota-available-bytes><D:quota-used-bytes>${q.total - q.free}</D:quota-used-bytes>`
      : "") +
    "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
  );
}
function davXml(res, code, xml, extra = {}) {
  const buf = Buffer.from(xml, "utf8");
  res.writeHead(code, {
    "Content-Type": "application/xml; charset=utf-8",
    "Content-Length": buf.length,
    ...extra,
  });
  res.end(buf);
}
async function davPropfind(req, res, dp) {
  try {
    await readBody(req);
  } catch {}
  const st = await davStat(dp);
  if (!st) {
    res.writeHead(404);
    return res.end();
  }
  const href = (d, dir) => davHref(d) + (dir && d !== "/" ? "/" : "");
  let body,
    kids = [];
  if (st.top) {
    const top = await dirList(""); // total/free of all drives: Explorer's capacity bar
    body = davEntry(
      href("/", true),
      { ...st, name: top.device || "Phone" },
      null,
    ); // no capacity on the drive itself (so Explorer draws no bar there)
    kids = (await vols()).map((v) => ({
      e: { ...v, name: v.name, attrs: "00000011" }, // the folder is the storage's real name, nothing added
      d: "/" + v.name,
    }));
  } else {
    const l = st.dir ? await dirList(st.pp) : null;
    body = davEntry(
      href(dp, st.dir),
      st,
      l ? { free: l.free, total: l.total } : null,
    );
    if (l) kids = l.items.map((e) => ({ e, d: dp + "/" + e.name }));
    if (
      st.volume &&
      !l.items.some((x) => x.name.toLowerCase() === "desktop.ini")
    ) {
      const buf = await volIni(st);
      kids.push({
        e: {
          name: "desktop.ini",
          dir: false,
          size: buf.length,
          mtime: Date.now(),
          attrs: "00000006",
        },
        d: dp + "/desktop.ini",
      });
    }
  }
  if (req.headers.depth !== "0")
    for (const k of kids)
      body += davEntry(
        href(k.d, k.e.dir),
        k.e,
        k.e.total ? { free: k.e.free, total: k.e.total } : null,
      );
  davXml(
    res,
    207,
    `<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:" xmlns:Z="urn:schemas-microsoft-com:">${body}</D:multistatus>`,
  );
}
const fmtB = (n) =>
  n >= 1e12
    ? (n / 1e12).toFixed(2) + " TB"
    : n >= 1e9
      ? (n / 1e9).toFixed(1) + " GB"
      : n >= 1e6
        ? (n / 1e6).toFixed(1) + " MB"
        : n >= 1e3
          ? Math.round(n / 1e3) + " KB"
          : n + " B";
const WEB_CSS =
  ':root{color-scheme:dark}*{box-sizing:border-box}body{margin:0;padding:28px;background:#0d1117;color:#e8edf5;font:15px "Segoe UI",system-ui,sans-serif}' +
  "h1{margin:0 0 4px}.path{color:#8794a8;margin-bottom:18px;word-break:break-all}a{color:#4cc2ff;text-decoration:none}a:hover{text-decoration:underline}" +
  ".tiles{display:grid;grid-template-columns:repeat(auto-fill,minmax(280px,1fr));gap:12px}.tile{display:block;background:#161c26;border:1px solid #252e3d;border-radius:16px;padding:16px;color:#e8edf5}.tile:hover{border-color:#4cc2ff;text-decoration:none}" +
  ".tile b{font-size:17px}.tile span{color:#8794a8;font-size:13px}.bar{height:9px;border-radius:5px;background:#222b3a;margin:10px 0 8px;overflow:hidden}.bar i{display:block;height:100%;background:#4cc2ff}.bar i.w{background:#ff9f5a}.bar i.f{background:#ff6b6b}" +
  "table{width:100%;border-collapse:collapse;background:#161c26;border:1px solid #252e3d;border-radius:14px;overflow:hidden}td{padding:9px 12px;border-bottom:1px solid #1f2735}td:nth-child(3),td:nth-child(4){color:#8794a8;white-space:nowrap}" +
  "button,.btn{font:inherit;color:#e8edf5;background:#1c2433;border:1px solid #252e3d;border-radius:10px;padding:7px 13px;cursor:pointer}button:hover,.btn:hover{border-color:#4cc2ff}.tools{display:flex;gap:10px;align-items:center;margin-bottom:14px;flex-wrap:wrap}#st{color:#8794a8}";
const WEB_JS = `const base=location.pathname.endsWith('/')?location.pathname:location.pathname+'/';const st=document.getElementById('st');
async function up(files){for(const f of files){st.textContent='Uploading '+f.name+'…';const r=await fetch(base+encodeURIComponent(f.name),{method:'PUT',body:f});if(!r.ok){st.textContent='Failed: '+f.name;return}}location.reload()}
const fi=document.getElementById('file');if(fi)fi.addEventListener('change',e=>up([...e.target.files]));
const mk=document.getElementById('mk');if(mk)mk.addEventListener('click',async()=>{const n=prompt('Folder name');if(!n)return;const r=await fetch(base+encodeURIComponent(n),{method:'MKCOL'});r.ok?location.reload():alert('Could not create the folder')});
document.querySelectorAll('[data-del]').forEach(b=>b.onclick=async()=>{if(!confirm('Delete this from the phone? This cannot be undone.'))return;const r=await fetch(b.dataset.del,{method:'DELETE'});r.ok?location.reload():alert('Could not delete')});`;
async function davHtml(res, dp, st, head) {
  // what a web browser sees at the share's address: drives, folders, download / upload
  const top = !!st.top,
    l = await dirList(top ? "" : st.pp),
    name = l.device || "Phone";
  let body;
  if (top) {
    body =
      '<div class="tiles">' +
      l.items
        .map((v) => {
          const pct = v.total
            ? Math.round(((v.total - v.free) * 100) / v.total)
            : 0;
          return `<a class="tile" href="${xesc(davHref("/" + v.name))}/"><b>${xesc(v.name)}</b><div class="bar"><i class="${pct >= 95 ? "f" : pct >= 85 ? "w" : ""}" style="width:${pct}%"></i></div><span>${fmtB(v.free)} free of ${fmtB(v.total)}</span></a>`;
        })
        .join("") +
      "</div>";
  } else {
    const up = dp.slice(0, dp.lastIndexOf("/")) || "/";
    body =
      `<div class="tools"><a class="btn" href="${xesc(davHref(up))}${up === "/" ? "" : "/"}">↑ Up</a><label class="btn">⬆ Upload files<input id="file" type="file" multiple hidden></label><button id="mk">＋ New folder</button><span id="st"></span></div><table>` +
      l.items
        .map((e) => {
          const href = davHref(dp + "/" + e.name) + (e.dir ? "/" : "");
          return `<tr><td>${e.dir ? "📁" : "📄"}</td><td><a href="${xesc(href)}">${xesc(e.name)}</a></td><td>${e.dir ? "" : fmtB(e.size)}</td><td>${new Date(e.mtime).toLocaleDateString()}</td><td><button data-del="${xesc(href)}">Delete</button></td></tr>`;
        })
        .join("") +
      "</table>";
  }
  const page = `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${xesc(name)}</title><style>${WEB_CSS}</style></head><body><h1>${xesc(name)}</h1><div class="path">${xesc(top ? "Storage on this phone" : (l.volume ? l.volume + " › " : "") + st.pp)}</div>${body}<script>${WEB_JS}</script></body></html>`;
  const buf = Buffer.from(page, "utf8");
  res.writeHead(200, {
    "Content-Type": "text/html; charset=utf-8",
    "Content-Length": buf.length,
    "Cache-Control": "no-store",
  });
  res.end(head ? undefined : buf);
}
async function davGet(req, res, dp, head) {
  const st = await davStat(dp);
  if (!st) {
    res.writeHead(404);
    return res.end();
  }
  if (st.dir) {
    if ((req.headers.accept || "").includes("text/html"))
      return davHtml(res, dp, st, head); // a web browser
    res.writeHead(200, { "Content-Type": "text/plain", "Content-Length": 0 });
    return res.end();
  }
  const base = {
    "Content-Type": "application/octet-stream",
    "Accept-Ranges": "bytes",
    "Last-Modified": new Date(st.mtime).toUTCString(),
  };
  if (st.virtual) {
    res.writeHead(200, { ...base, "Content-Length": st.virtual.length });
    return res.end(head ? undefined : st.virtual);
  }
  if (head) {
    res.writeHead(200, { ...base, "Content-Length": st.size });
    return res.end();
  }
  const pr = await phoneReq("/api/download?path=" + enc(st.pp), {
    headers: req.headers.range ? { Range: req.headers.range } : {},
  });
  for (const k of ["content-length", "content-range"])
    if (pr.headers[k]) base[k] = pr.headers[k];
  res.writeHead(pr.statusCode, base);
  pr.pipe(res);
  res.on("close", () => pr.destroy());
}
async function davPut(req, res, dp) {
  const i = dp.lastIndexOf("/"),
    name = dp.slice(i + 1),
    dir = await davPhonePath(dp.slice(0, i) || "/");
  if (!dir) {
    req.resume();
    res.writeHead(403);
    return res.end();
  } // files can't go at the very top, only inside a drive
  let len = req.headers["content-length"],
    src = req,
    tmp = null;
  if (len === undefined) {
    // chunked upload: save to disk first so the phone gets a length
    tmp = path.join(os.tmpdir(), "wr-" + crypto.randomBytes(6).toString("hex"));
    await piped(req, fs.createWriteStream(tmp));
    len = fs.statSync(tmp).size;
    src = fs.createReadStream(tmp);
  }
  try {
    const existed = !!(await davStat(dp));
    const r = await phoneReq(
      `/api/upload?path=${enc(dir)}&name=${enc(name)}&total=${len}&offset=0&fresh=1&overwrite=1`,
      { method: "PUT", headers: { "Content-Length": len }, body: src },
    );
    let b = "";
    for await (const c of r) b += c;
    if (r.statusCode >= 400)
      throw new Error(b || "Phone replied " + r.statusCode);
    dirCache.clear();
    res.writeHead(existed ? 204 : 201);
    res.end();
  } finally {
    if (tmp) fs.unlink(tmp, () => {});
  }
}
const LOCK_XML =
  '<?xml version="1.0" encoding="utf-8"?><D:prop xmlns:D="DAV:"><D:lockdiscovery><D:activelock><D:locktype><D:write/></D:locktype><D:lockscope><D:exclusive/></D:lockscope><D:depth>infinity</D:depth><D:owner><D:href>winremote</D:href></D:owner><D:timeout>Second-3600</D:timeout><D:locktoken><D:href>opaquelocktoken:winremote</D:href></D:locktoken></D:activelock></D:lockdiscovery></D:prop>';
async function davHandler(req, res) {
  try {
    const host = (req.headers.host || "").replace(/:\d+$/, "");
    if (host !== "127.0.0.1" && host !== "localhost" && host !== "[::1]") {
      res.writeHead(403);
      return res.end();
    } // blocks DNS-rebinding from web pages
    const u = new URL(req.url, "http://x"),
      m = req.method;
    if (m === "OPTIONS") {
      res.writeHead(200, {
        DAV: "1, 2",
        "MS-Author-Via": "DAV",
        "Content-Length": 0,
        Allow:
          "OPTIONS, GET, HEAD, PUT, DELETE, MKCOL, MOVE, PROPFIND, PROPPATCH, LOCK, UNLOCK",
      });
      return res.end();
    }
    if (u.pathname === "/") {
      // Windows looks at the server root before the share: show one folder, the share
      if (m !== "PROPFIND") {
        res.writeHead(405, { Allow: "OPTIONS, PROPFIND", "Content-Length": 0 });
        return res.end();
      }
      try {
        await readBody(req);
      } catch {}
      const top = { name: "", dir: true, size: 0, mtime: Date.now() };
      let body = davEntry("/", top, null);
      if (req.headers.depth !== "0")
        body += davEntry(
          `/${settings.davToken}/`,
          { ...top, name: settings.davToken },
          null,
        );
      return davXml(
        res,
        207,
        `<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:" xmlns:Z="urn:schemas-microsoft-com:">${body}</D:multistatus>`,
      );
    }
    const dp = davPathOf(u);
    if (dp === null) {
      res.writeHead(404);
      return res.end();
    }
    if (!phone()) {
      res.writeHead(503, { "Content-Type": "text/plain" });
      return res.end("The phone is not connected or is not sharing its files");
    }
    if (m === "PROPFIND") return await davPropfind(req, res, dp);
    if (m === "GET" || m === "HEAD")
      return await davGet(req, res, dp, m === "HEAD");
    if (m === "PUT") return await davPut(req, res, dp);
    if (m === "LOCK") {
      try {
        await readBody(req);
      } catch {}
      return davXml(res, 200, LOCK_XML, {
        "Lock-Token": "<opaquelocktoken:winremote>",
      });
    }
    if (m === "UNLOCK") {
      res.writeHead(204);
      return res.end();
    }
    if (m === "PROPPATCH") {
      // Explorer sets file times after a copy; accept and ignore
      try {
        await readBody(req);
      } catch {}
      return davXml(
        res,
        207,
        `<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:" xmlns:Z="urn:schemas-microsoft-com:"><D:response><D:href>${davHref(dp)}</D:href><D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>`,
      );
    }
    if (m === "DELETE") {
      const st = await davStat(dp);
      if (!st || st.top) {
        res.writeHead(404);
        return res.end();
      }
      if (st.volume) {
        res.writeHead(403);
        return res.end();
      } // drives themselves can't be deleted
      await phoneJson("/api/item?path=" + enc(st.pp), { method: "DELETE" });
      dirCache.clear();
      res.writeHead(204);
      return res.end();
    }
    if (m === "MKCOL") {
      const i = dp.lastIndexOf("/"),
        parent = await davPhonePath(dp.slice(0, i) || "/");
      if (!parent) {
        res.writeHead(403);
        return res.end();
      }
      await phoneJson(
        `/api/mkdir?path=${enc(parent)}&name=${enc(dp.slice(i + 1))}`,
        { method: "POST" },
      );
      dirCache.clear();
      res.writeHead(201);
      return res.end();
    }
    if (m === "MOVE") {
      const dd = davPathOf(new URL(req.headers.destination || "", "http://x"));
      const st = await davStat(dp),
        to = dd && (await davPhonePath(dd));
      if (!st || dd === null) {
        res.writeHead(404);
        return res.end();
      }
      if (st.top || st.volume || !to) {
        res.writeHead(403);
        return res.end();
      }
      await phoneJson(
        `/api/move?path=${enc(st.pp)}&to=${enc(to)}&overwrite=${req.headers.overwrite === "F" ? 0 : 1}`,
        { method: "POST" },
      );
      dirCache.clear();
      res.writeHead(201);
      return res.end();
    }
    res.writeHead(501);
    res.end();
  } catch (e) {
    if (!res.headersSent) res.writeHead(502, { "Content-Type": "text/plain" });
    res.end(String(e.message));
  }
}
function startDav() {
  for (const addr of ["127.0.0.1", "::1"]) {
    const srv = http.createServer(davHandler);
    srv.requestTimeout = 0;
    srv.timeout = 0;
    srv.on("error", (e) =>
      console.error("drive bridge (" + addr + "):", e.message),
    );
    srv.listen(DAV_PORT, addr);
  }
}

// Adding / removing the drive in Windows ("net use" does the mapping; File Explorer then lists it under This PC)
const sh = (cmd) =>
  new Promise((r) =>
    exec(cmd, { windowsHide: true }, (e, out, err) =>
      r({ ok: !e, out: (out || "") + (err || "") }),
    ),
  );
// Drive letters pointing at the phone's storages: { 'Internal storage': 'Z:', 'SD card': 'Y:' } ('' = whole share, made by older versions)
async function davMounts() {
  const out = {},
    re = new RegExp(settings.davToken + "[\\\\/]*(.*)$", "i");
  const r = await sh(
    'powershell -NoProfile -Command "Get-CimInstance Win32_NetworkConnection | Select-Object LocalName,RemoteName | ConvertTo-Json -Compress"',
  );
  let rows = [];
  try {
    const j = JSON.parse(r.out.trim() || "[]");
    rows = Array.isArray(j) ? j : [j];
  } catch {}
  for (const x of rows) {
    const m = x && x.RemoteName && x.LocalName && re.exec(x.RemoteName);
    if (m) out[m[1].trim()] = x.LocalName;
  }
  if (!Object.keys(out).length) {
    // fallback: read the plain "net use" list
    for (const l of (await sh("net use")).out.split("\n")) {
      const m = new RegExp(
        "([A-Z]:)\\s+\\\\\\\\\\S*?" +
          settings.davToken +
          "[\\\\\\\\/]*([^\\r\\n]*)",
        "i",
      ).exec(l);
      if (m) out[m[2].split(/\s{2,}/)[0].trim()] = m[1];
    }
  }
  return out;
}
const davLetters = async () => Object.values(await davMounts());
const davLetter = async () => (await davLetters())[0] || null;

// Error 67 ("network name cannot be found") almost always means Windows' WebClient service is not running.
async function webClientState() {
  const r = await sh("sc query WebClient");
  if (/1060/.test(r.out)) return "missing";
  return /RUNNING/.test(r.out) ? "running" : "stopped";
}
async function ensureWebClient() {
  let st = await webClientState();
  if (st !== "stopped") return st;
  await sh("sc start WebClient"); // works when the account is allowed to
  for (let i = 0; i < 6 && st !== "running"; i++) {
    await sleep(500);
    st = await webClientState();
  }
  if (st === "running") return st;
  // needs administrator rights: one Windows (UAC) prompt, which also sets the service to start on demand
  await sh(
    `powershell -NoProfile -Command "Start-Process cmd -ArgumentList '/c sc config WebClient start= demand & sc start WebClient' -Verb RunAs -Wait"`,
  );
  for (let i = 0; i < 10 && st !== "running"; i++) {
    await sleep(500);
    st = await webClientState();
  }
  return st;
}
function davSelfTest() {
  // asks our own drive bridge the way Windows will
  return new Promise((ok) => {
    const r = http.request(
      {
        host: "127.0.0.1",
        port: DAV_PORT,
        path: `/${settings.davToken}/`,
        method: "PROPFIND",
        headers: { Depth: "0" },
      },
      (res) => {
        res.resume();
        ok(res.statusCode);
      },
    );
    r.on("error", () => ok(0));
    r.end();
  });
}
const DRIVE_KEY = (L) =>
  `HKEY_CURRENT_USER\\Software\\Classes\\Applications\\Explorer.exe\\Drives\\${L}`; // only used to clean up drives made by older versions
function iconFile(name) {
  // Explorer can't read inside the app package, so copy the icon to a normal folder
  const dir = path.join(app.getPath("userData"), "icons"),
    dest = path.join(dir, name);
  try {
    fs.mkdirSync(dir, { recursive: true });
    fs.copyFileSync(path.join(__dirname, "assets", name), dest);
  } catch {}
  return dest;
}
ipcMain.handle("pf:browser", async () => {
  if (!phone()) return { error: "The phone is not sharing its files." };
  await shell.openExternal(
    `http://127.0.0.1:${DAV_PORT}/${settings.davToken}/`,
  );
  return { ok: true };
});
// ---- "Open in File Explorer" = connect the storage as a real Windows drive (letter, icon, capacity bar), then open it like any drive ----
let goneTimer = null,
  mountedLetters = [],
  phoneWasOn = false,
  autoBusy = false,
  autoDeclined = false;
// ---- "Data cable": This PC gets three entries, like a phone plugged in by cable ----
//   1. the phone drive (phone icon, phone's name) - open it to see the storages as folders
//   2. "Internal storage" and 3. "SD card" (or USB drive): one real drive each, with its own icon and a real capacity bar like C: and D:
const badName = (n) => /["%&|<>^\\/\r\n]/.test(n); // names we can't safely pass to "net use"
async function cableLetter() {
  return (await davMounts())[""] || null;
} // letter of the drive that points at the whole share
async function brandDrives(items) {
  // icon + name for each drive (a .reg file keeps any language intact)
  if (!items.length) return;
  const q = (x) => String(x).replace(/\\/g, "\\\\").replace(/"/g, '\\"');
  let reg = "Windows Registry Editor Version 5.00\r\n";
  for (const it of items) {
    const L = it.letter[0].toUpperCase(),
      icon = iconFile(it.icon);
    reg += `\r\n[${DRIVE_KEY(L)}\\DefaultIcon]\r\n@="${q(icon)}"\r\n`;
    reg += `\r\n[${DRIVE_KEY(L)}\\DefaultLabel]\r\n@="${q(it.label)}"\r\n`;
    for (const host of ["127.0.0.1", "localhost"])
      reg += `\r\n[HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\MountPoints2\\##${host}@${DAV_PORT}#DavWWWRoot#${settings.davToken}${it.sub ? "#" + it.sub : ""}]\r\n"_LabelFromReg"="${q(it.label)}"\r\n`;
  }
  const f = path.join(os.tmpdir(), "wr-drive.reg");
  fs.writeFileSync(
    f,
    Buffer.concat([Buffer.from([0xff, 0xfe]), Buffer.from(reg, "utf16le")]),
  );
  await sh(`reg import "${f}"`);
  fs.unlink(f, () => {});
}
async function unmountAll() {
  // removes the phone drive and every storage drive (also ones made by older versions)
  for (const L of await davLetters()) {
    await sh(`net use ${L} /delete /y`);
    await sh(`reg delete "${DRIVE_KEY(L[0].toUpperCase())}" /f`);
  }
  mountedLetters = [];
  await nativeHide();
}
async function connectDrives() {
  if (!phone())
    return {
      error:
        'The phone is not sharing its files.\nIn the phone app open the More tab and turn on "Let the PC browse this phone\'s files".',
    };
  const code = await davSelfTest();
  if (code !== 207)
    return {
      error: `The file bridge is not answering (code ${code}). Restart the Windows app.`,
    };
  const t = settings.davToken,
    unc = `\\\\127.0.0.1@${DAV_PORT}\\DavWWWRoot\\${t}`,
    phoneName = phone() ? phone().name : "Phone";
  let mounts = await davMounts(),
    last = "",
    fresh = false;
  const added = []; // drives made in this call: they get their icon and name
  const mountOne = async (sub) => {
    // sub '' = the whole phone, otherwise one storage's folder name
    const targets = sub
      ? [
          `${unc}\\${sub}`,
          `http://127.0.0.1:${DAV_PORT}/${t}/${encodeURIComponent(sub)}/`,
        ]
      : [
          unc,
          `http://127.0.0.1:${DAV_PORT}/${t}/`,
          `http://localhost:${DAV_PORT}/${t}/`,
        ];
    for (const target of targets) {
      last = (await sh(`net use * "${target}" /persistent:no`)).out.trim();
      mounts = await davMounts();
      if (mounts[sub]) return true;
    }
    return false;
  };
  if (!mounts[""]) {
    // 1. the phone drive
    if (!(await mountOne(""))) {
      // Windows normally starts its WebClient service by itself
      const wc = await ensureWebClient(); // not working: make sure the service is available, then try again
      if (wc === "missing")
        return {
          error:
            'This Windows has no "WebClient" service, which the data cable drive needs. You can still use the phone window and the web browser view.',
        };
      if (wc !== "running")
        return {
          error:
            'The "WebClient" service could not be started.\nOpen Services (services.msc), find "WebClient", set it to Manual and click Start, then try again.',
        };
      await mountOne("");
    }
    if (!mounts[""])
      return {
        error:
          "Windows could not connect the drive.\n" +
          last +
          "\n\nIf you use a proxy or VPN, try turning it off and try again.",
      };
    added.push({
      letter: mounts[""],
      label: phoneName,
      icon: "phone.ico",
      sub: "",
    });
    fresh = true;
  }
  for (const v of (await vols().catch(() => [])).filter(
    (v) => !badName(v.name),
  )) {
    // 2. and 3. one real drive per storage (real capacity bar)
    if (mounts[v.name]) continue;
    if (await mountOne(v.name))
      added.push({
        letter: mounts[v.name],
        label: `${phoneName} - ${v.name}`,
        icon: v.removable ? "sdcard.ico" : "phone.ico",
        sub: v.name,
      });
    else log('data cable: could not connect "' + v.name + '": ' + last);
  }
  await brandDrives(added);
  if (added.length) fresh = true;
  mountedLetters = Object.values(mounts);
  return { ok: true, letter: mounts[""], letters: mounts, fresh };
}
// ---- Native phone in This PC: the shell extension wrphone.dll (built from ../shellext) -------------------------------------------
// With it, This PC gets ONE phone item (phone icon, phone name); inside it Internal storage and SD card look like drives with real
// capacity bars (exactly like a phone plugged in by USB). Without the DLL the app falls back to the 3-drive layout above.
const NATIVE_CLSID = "{6D3A1E52-7B1C-4F2A-9E0D-4C5A8B7F1D23}";
const NS_KEY = `HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\MyComputer\\NameSpace\\${NATIVE_CLSID}`;
let nativeOn = false,
  nativeLast = "",
  nativeTimer = null,
  nativeDll = null;
const nativePrimed = new Set();
const nativeDir = () => path.join(app.getPath("userData"), "shellext");
const nativeSrc = () => {
  const p = app.isPackaged
    ? path.join(process.resourcesPath, "bin", "wrphone.dll")
    : path.join(__dirname, "bin", "wrphone.dll");
  return fs.existsSync(p) ? p : null;
};
async function nativePrepare() {
  // copy the DLL to a private folder (Explorer locks the file it loads) and register it for this user
  const src = nativeSrc();
  if (!src) return null;
  const dir = nativeDir();
  fs.mkdirSync(dir, { recursive: true });
  // Name by content, not by timestamp: rebuilding the same source must not make Explorer reload the DLL.
  const hash = crypto
    .createHash("sha256")
    .update(fs.readFileSync(src))
    .digest("hex")
    .slice(0, 12);
  const dll = path.join(dir, `wrphone-${hash}.dll`);
  for (const n of ["phonedev.ico"]) {
    try {
      fs.copyFileSync(path.join(__dirname, "assets", n), path.join(dir, n));
    } catch {}
  }
  if (!fs.existsSync(dll)) fs.copyFileSync(src, dll);
  const cur = (
    await sh(
      `reg query "HKCU\\Software\\Classes\\CLSID\\${NATIVE_CLSID}\\InprocServer32" /ve`,
    )
  ).out.toLowerCase();
  if (!cur.includes(dll.toLowerCase())) {
    const switched = cur.includes("wrphone-"); // a different DLL was registered before
    const r = await sh(`regsvr32 /s "${dll}"`);
    if (!r.ok) {
      log("wrphone: regsvr32 failed: " + r.out);
      return null;
    }
    // Explorer keeps an in-process COM server loaded until it restarts. We never kill/restart Explorer here:
    // toggling Data cable must be silent. A genuinely new build takes effect after the next normal Explorer restart.
    if (switched)
      log("wrphone: new build registered; it will load after the next Explorer restart");
  }
  for (const f of fs.readdirSync(dir))
    if (/^wrphone-.*\.dll$/.test(f) && path.join(dir, f) !== dll) {
      try {
        fs.unlinkSync(path.join(dir, f));
      } catch {}
    } // old copies (skipped while Explorer still holds them)
  nativeDll = dll;
  return dll;
}
const nativeNotify = () =>
  nativeDll ? sh(`rundll32.exe "${nativeDll}",WrNotify`) : Promise.resolve();
async function nativeWriteState() {
  // names + live free/total space + the address of each storage, read by the DLL
  const ph = phone();
  if (!ph) return;
  const vs = await vols().catch(() => null);
  // the phone has not answered with real numbers yet (connecting, asleep, a failed read):
  // keep the last good phone-state.txt so the DLL keeps its last correct values
  if (!vs || !vs.length || vs.some((v) => !(v.total > 0) || !(v.free >= 0)))
    return;
  const unc = `\\\\127.0.0.1@${DAV_PORT}\\DavWWWRoot\\${settings.davToken}`,
    clean = (s) => String(s).replace(/[\t\r\n]+/g, " ");
  const lines = ["v1", "phone\t" + clean(ph.name)];
  for (const v of vs)
    if (!badName(v.name))
      lines.push(
        [
          "vol",
          clean(v.name),
          Math.max(0, v.total || 0),
          Math.max(0, v.free || 0),
          v.removable ? 1 : 0,
          unc + "\\" + v.name,
        ].join("\t"),
      );
  for (const v of vs)
    if (!badName(v.name) && !nativePrimed.has(v.name)) {
      // connect each storage once (no drive letter) so Explorer opens it at once
      nativePrimed.add(v.name);
      sh(`net use "${unc}\\${v.name}" /persistent:no`).then((r) =>
        log("net use " + v.name + ": " + r.out.trim().split("\n")[0]),
      );
    }
  const txt = lines.join("\n") + "\n";
  if (txt === nativeLast) return;
  const f = path.join(nativeDir(), "phone-state.txt"),
    tmp = f + ".tmp";
  fs.writeFileSync(tmp, txt, "utf8");
  fs.renameSync(tmp, f);
  nativeLast = txt;
}
async function nativeShow(name) {
  // the phone's entry in This PC (a .reg file keeps any language intact)
  const q = (x) => String(x).replace(/\\/g, "\\\\").replace(/"/g, '\\"');
  let reg = "Windows Registry Editor Version 5.00\r\n";
  reg += `\r\n[HKEY_CURRENT_USER\\Software\\Classes\\CLSID\\${NATIVE_CLSID}]\r\n@="${q(name)}"\r\n`;
  reg += `\r\n[${NS_KEY}]\r\n@="${q(name)}"\r\n`;
  const f = path.join(os.tmpdir(), "wr-phone.reg");
  fs.writeFileSync(
    f,
    Buffer.concat([Buffer.from([0xff, 0xfe]), Buffer.from(reg, "utf16le")]),
  );
  await sh(`reg import "${f}"`);
  fs.unlink(f, () => {});
  await nativeNotify();
}
async function nativeHide() {
  // the phone left (or Data cable was switched off): remove its entry
  clearInterval(nativeTimer);
  nativeTimer = null;
  const had = nativeOn || nativeLast;
  nativeOn = false;
  nativeLast = "";
  for (const n of nativePrimed)
    sh(
      `net use "\\\\127.0.0.1@${DAV_PORT}\\DavWWWRoot\\${settings.davToken}\\${n}" /delete /y`,
    );
  nativePrimed.clear();
  try {
    fs.unlinkSync(path.join(nativeDir(), "phone-state.txt"));
  } catch {}
  if (had) {
    await sh(`reg delete "${NS_KEY}" /f`);
    await nativeNotify();
  }
}
async function connectNative() {
  if (!phone())
    return {
      error:
        'The phone is not sharing its files.\nIn the phone app open the More tab and turn on "Let the PC browse this phone\'s files".',
    };
  const code = await davSelfTest();
  if (code !== 207)
    return {
      error: `The file bridge is not answering (code ${code}). Restart the Windows app.`,
    };
  if ((await ensureWebClient()) !== "running")
    return {
      error:
        'The "WebClient" service could not be started.\nOpen Services (services.msc), find "WebClient", set it to Manual and click Start, then try again.',
    };
  const dll = await nativePrepare().catch((e) => {
    log("wrphone prepare", e);
    return null;
  });
  if (!dll)
    return {
      fallback: true,
      error: "The phone extension (wrphone.dll) could not be installed.",
    };
  const fresh = !nativeOn;
  await nativeWriteState();
  if (fresh) await nativeShow(phone().name);
  nativeOn = true;
  if (!nativeTimer)
    nativeTimer = setInterval(() => {
      if (phone()) nativeWriteState().catch((e) => log("wrphone state", e));
    }, 5000); // write phone-state.txt every 5 seconds
  return { ok: true, native: true, fresh };
}
const nativeOpenRoot = () => sh(`explorer.exe shell:::${NATIVE_CLSID}`);

async function connectCable() {
  // native shell extension first; the 3-drive layout when it is not available
  if (nativeSrc()) {
    const r = await connectNative();
    if (!r.fallback) return r;
    log("data cable: " + r.error + " - using drive letters instead");
  }
  return connectDrives();
}
ipcMain.handle("cable:status", async () => ({
  on: !!settings.dataCable,
  letter: nativeOn ? null : await cableLetter(),
  native: nativeOn,
  phone: phone() ? phone().name : "",
}));
ipcMain.handle("cable:set", async (_, on) => {
  settings.dataCable = !!on;
  saveSettings();
  autoDeclined = false;
  if (!on) {
    await unmountAll();
    return { on: false };
  }
  if (!phone()) return { on: true, waiting: true }; // stays on: the drive appears as soon as the phone connects
  const r = await connectCable();
  if (r.error) {
    settings.dataCable = false;
    saveSettings();
    return { error: r.error };
  }
  if (r.native) nativeOpenRoot();
  else shell.openPath(r.letter + "\\");
  return { on: true, letter: r.letter, native: !!r.native };
});
// Like plugging in a cable: when the phone connects (and the switch is on) the drives appear; they go away when the phone leaves.
async function autoCable() {
  if (autoBusy || autoDeclined || !settings.dataCable || !phone()) return;
  autoBusy = true;
  try {
    const r = await connectCable();
    if (r.error) {
      autoDeclined = true;
      log("data cable: " + r.error);
    } else if (r.fresh && Notification.isSupported()) {
      const names = r.native
        ? "Open it to see Internal storage and SD card."
        : Object.entries(r.letters)
            .map(
              ([k, L]) => `${k || (phone() ? phone().name : "Phone")} (${L})`,
            )
            .join("\n");
      const n = new Notification({
        title: `${phone() ? phone().name : "Phone"} connected`,
        body: `In This PC:\n${names}`,
        icon: path.join(__dirname, "icon.png"),
      });
      n.on("click", () => {
        if (r.native) nativeOpenRoot();
        else shell.openPath(r.letter + "\\");
      });
      n.show();
    }
  } catch (e) {
    log("autoCable", e);
  } finally {
    autoBusy = false;
  }
}
// Tiles in the phone window: each storage has its own drive (falls back to the folder inside the phone drive)
ipcMain.handle("pf:mounts", async () => {
  const mm = await davMounts(),
    m = {};
  for (const v of await vols().catch(() => [])) {
    const l = nativeOn ? "phone" : mm[v.name] || mm[""];
    if (l) m[v.name] = l;
  }
  return m;
});
ipcMain.handle("pf:mount", async (_, volName) => {
  if (
    !(await vols().catch(() => [])).some((v) => v.name === volName) ||
    badName(volName)
  )
    return { error: "That storage is not available any more." };
  const r = await connectCable();
  if (r.error) return r;
  if (r.native) {
    shell.openPath(
      `\\\\127.0.0.1@${DAV_PORT}\\DavWWWRoot\\${settings.davToken}\\${volName}`,
    );
    return { ok: true, native: true };
  }
  const own = r.letters[volName];
  shell.openPath(own ? own + "\\" : r.letter + "\\" + volName);
  return { ok: true, letter: own || r.letter };
});
ipcMain.handle("pf:unmount", async () => {
  await unmountAll();
  return { ok: true };
});

// ---- server ----
let wss, win;
const notify = () =>
  win &&
  !win.isDestroyed() &&
  win.webContents.send("clients", wss.clients.size);
function startServer() {
  const server = http.createServer((req, res) => {
    const u = new URL(req.url, "http://x");
    if (u.pathname.startsWith("/api/"))
      return api(req, res, u).catch((e) =>
        json(res, 500, { error: e.message }),
      );
    res.writeHead(404);
    res.end();
  });
  server.requestTimeout = 0;
  server.timeout = 0; // big files take a while
  server.on("error", (e) => console.error("server:", e.message));
  wss = new WebSocketServer({
    server,
    verifyClient: ({ req }) =>
      pinOk(new URL(req.url, "http://x").searchParams.get("pin") || ""),
  });
  wss.on("error", (e) => log("ws server", e.message));
  server.on("clientError", (e, sock) => {
    try {
      sock.destroy();
    } catch {}
  });
  server.listen(PORT);
  wss.on("connection", (ws) => {
    notify();
    ws.on("error", (e) => log("phone socket error", e.message));
    ws.on("close", (code, reason) =>
      log("phone connection closed", code, String(reason || "")),
    );
    ws.on("message", (data) => {
      let m;
      try {
        m = JSON.parse(data);
      } catch {
        return;
      }
      if (m.t === "ping") {
        ws.send(JSON.stringify({ t: "pong", ts: m.ts }));
        return;
      } // lets the phone measure latency
      if (m.t === "phone") {
        ws.phonePort = m.port | 0;
        ws.phoneName = String(m.name || "").slice(0, 60);
        ws.phoneIp = (ws._socket.remoteAddress || "").replace("::ffff:", "");
        notifyPhone();
        return;
      }
      if (m.t === "screen") return screenCtl(ws, m);
      if (m.t === "move") {
        mx += m.dx;
        my += m.dy;
        if (!moveQueued) {
          moveQueued = true;
          q = q.then(flushMove).catch(console.error);
        }
        return;
      }
      q = q.then(() => act(m)).catch(console.error);
    });
    ws.on("close", () => {
      clearTimeout(ws.timer);
      ws.streaming = false;
      ws.video = false;
      if (!videoClients().length) stopHelper();
      notify();
      notifyPhone();
    });
  });
}

// Answers "WINREMOTE?" broadcasts from the phone so it can list this PC automatically.
function startDiscovery() {
  const u = dgram.createSocket({ type: "udp4", reuseAddr: true });
  u.on("message", (msg, r) => {
    if (msg.toString().trim() !== "WINREMOTE?") return;
    u.send(
      JSON.stringify({ app: "winremote", name: os.hostname(), port: PORT }),
      r.port,
      r.address,
    );
  });
  u.on("error", (e) => console.error("discovery:", e.message));
  u.bind(8766);
}

ipcMain.handle("info", () => ({
  ips: lanIps(),
  port: PORT,
  pin: PIN,
  clients: wss.clients.size,
  autostart: app.getLoginItemSettings().openAtLogin,
  gpu: settings.gpu,
  files: settings.files,
  dataCable: settings.dataCable,
  phone: phone() ? phone().name : "",
}));
ipcMain.handle("disks", () => diskInfo());
ipcMain.handle("setfiles", (_, v) => {
  settings.files = !!v;
  saveSettings();
});
ipcMain.handle("openinbox", async () => {
  await fs.promises.mkdir(inboxDir(), { recursive: true });
  shell.openPath(inboxDir());
});
// Send files from the PC to the phone: the phone is told, then downloads them over the same API.
ipcMain.handle("push", async (_, paths) => {
  if (!settings.files) return -2;
  if (!wss.clients.size) return -1;
  if (!paths || !paths.length) {
    const r = await dialog.showOpenDialog(win, {
      properties: ["openFile", "multiSelections"],
    });
    if (r.canceled) return 0;
    paths = r.filePaths;
  }
  let n = 0;
  for (const p of paths) {
    try {
      const st = fs.statSync(p);
      if (!st.isFile()) continue;
      const msg = JSON.stringify({
        t: "push",
        name: path.basename(p),
        size: st.size,
        path: p,
      });
      wss.clients.forEach((c) => c.readyState === 1 && c.send(msg));
      n++;
    } catch {}
  }
  return n;
});
ipcMain.handle("setgpu", (_, v) => {
  settings.gpu = !!v;
  saveSettings();
  if (helper && lastCfg) {
    videoClients().forEach((c) => {
      c.waitKey = true;
    });
    startHelper(lastCfg);
  } // restart with the new encoder
});
ipcMain.handle("newpin", () => {
  newPin();
  wss.clients.forEach((c) => c.close());
  return PIN;
});
ipcMain.handle("autostart", (_, v) =>
  app.setLoginItemSettings({ openAtLogin: !!v }),
);

app.whenReady().then(() => {
  if (!gotLock) return;
  loadSettings();
  loadPin();
  startServer();
  startDav();
  startDiscovery();
  win = new BrowserWindow({
    width: 460,
    height: 820,
    resizable: false,
    autoHideMenuBar: true,
    backgroundColor: "#0d1117",
    title: "Windows Remote",
    icon: path.join(__dirname, "icon.png"),
    titleBarStyle: "hidden",
    titleBarOverlay: { color: "#0d1117", symbolColor: "#e8edf5", height: 38 },
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
    },
  });
  win.loadFile("index.html");
  if (process.argv.includes("--phone")) openPhoneWindow();
});
const gotLock = app.requestSingleInstanceLock();
if (!gotLock) app.quit();
app.on("second-instance", (_, argv) => {
  if (argv.includes("--phone")) openPhoneWindow();
  else if (win && !win.isDestroyed()) {
    if (win.isMinimized()) win.restore();
    win.focus();
  }
});
app.on("window-all-closed", () => app.quit());
app.on("will-quit", () => {
  stopHelper();
  try {
    execSync(`reg delete "${NS_KEY}" /f`, {
      stdio: "ignore",
      timeout: 5000,
      windowsHide: true,
    });
  } catch {}
  for (const L of mountedLetters) {
    try {
      execSync(`net use ${L} /delete /y`, {
        stdio: "ignore",
        timeout: 5000,
        windowsHide: true,
      });
    } catch {}
  }
});
