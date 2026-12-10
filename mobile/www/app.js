// SK Downloader (Android): UI for the Ytdl plugin (yt-dlp + FFmpeg on the phone).
"use strict";
const $ = (s) => document.querySelector(s);
// capacitor.js (copied from @capacitor/core at build time) provides registerPlugin
const core = window.capacitorExports || {};
const Cap = core.Capacitor || window.Capacitor;
const native = !!Cap?.isNativePlatform?.() && typeof core.registerPlugin === "function";
const Ytdl = native ? core.registerPlugin("Ytdl") : null;
const Clipboard = native ? core.registerPlugin("Clipboard") : null;

// Settings live in the page's storage AND in a copy inside the app (Android), so nothing can wipe them.
let backupTimer = 0;
function backupSettings() {
  if (!native) return;
  clearTimeout(backupTimer);
  backupTimer = setTimeout(() => {
    const all = {};
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i);
      if (k.startsWith("skd-")) all[k] = localStorage.getItem(k);
    }
    Ytdl.backupSettings({ data: JSON.stringify(all) }).catch(() => {});
  }, 300);
}
const store = {
  get: (k, d) => { try { return JSON.parse(localStorage.getItem("skd-" + k)) ?? d; } catch { return d; } },
  set: (k, v) => { localStorage.setItem("skd-" + k, JSON.stringify(v)); localStorage.setItem("skd-_saved", "1"); backupSettings(); },
};
// page storage was emptied (e.g. by an older version's browser "private" cleanup): bring the settings back
const hasLocal = Object.keys(localStorage).some((k) => k.startsWith("skd-"));
if (native && hasLocal) { localStorage.setItem("skd-_saved", "1"); backupSettings(); } // keep the copy fresh
else if (native) {
  Ytdl.restoreSettings().then((r) => {
    const o = r?.data ? JSON.parse(r.data) : {};
    if (!Object.keys(o).length) return;
    for (const [k, v] of Object.entries(o)) if (k.startsWith("skd-")) localStorage.setItem(k, v);
    localStorage.setItem("skd-_saved", "1");
    location.reload();
  }).catch(() => {});
}
const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
const size = (b) => (b > 1048576 ? (b / 1048576).toFixed(1) + " MB" : Math.max(1, Math.round(b / 1024)) + " KB");
function toast(msg, ms = 4000) {
  const t = $("#toast"); t.textContent = msg; t.classList.add("show");
  clearTimeout(t._h); t._h = setTimeout(() => t.classList.remove("show"), ms);
}

// ---------- PIN lock ----------
async function sha(s) {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode("skd:" + s));
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}
async function lockIfNeeded() {
  const pinHash = store.get("pin", null);
  if (!pinHash) return;
  $("#lock").hidden = false;
  const tryUnlock = async () => {
    if ((await sha($("#lock-pin").value)) === pinHash) { $("#lock").hidden = true; $("#lock-pin").value = ""; }
    else { $("#lock-msg").textContent = "Wrong PIN — try again"; $("#lock-pin").value = ""; }
  };
  $("#lock-go").onclick = tryUnlock;
  $("#lock-pin").onkeydown = (e) => { if (e.key === "Enter") tryUnlock(); };
}

// ---------- options ----------
const mode = () => document.querySelector("input[name=mode]:checked").value;
function syncOptions() {
  const m = mode();
  $("#q-box").hidden = $("#c-box").hidden = m === "audio";
  $("#a-box").hidden = m === "video";
  $("#b-box").hidden = m === "video" || ["wav", "flac", "alac", "best"].includes($("#afmt").value);
  $("#s-box").hidden = m === "audio";
  $("#lang-note").hidden = !$("#alang").value && !$("#subs").value;
}
document.querySelectorAll("input[name=mode], #afmt, #alang, #subs").forEach((e) => e.addEventListener("change", syncOptions));

function videoArgs() {
  const q = $("#quality").value, c = $("#container").value, lang = $("#alang").value;
  const v = q === "best" ? "bv*" : `bv*[height<=${q}]`, any = q === "best" ? "b" : `b[height<=${q}]/b`;
  let f = `${v}+ba/${any}`;
  const args = [];
  if (lang === "all") { f = `${v}+mergeall[vcodec=none]/${f}`; args.push("--audio-multistreams"); }
  else if (lang) f = `${v}+ba[language^=${lang}]/${f}`;
  // mp4 / mkv / webm / mov: joined directly; avi / flv: joined into mkv, then converted
  if (["mp4", "mkv", "webm", "mov"].includes(c)) args.push("-f", f, "--merge-output-format", c);
  else args.push("-f", f, "--merge-output-format", "mkv", "--recode-video", c);
  if (c === "mp4" || c === "mov") args.push("-S", "vcodec:h264,acodec:m4a"); // plays on every phone
  const subs = $("#subs").value;
  if (subs === "all") args.push("--write-subs", "--sub-langs", "all,-live_chat", "--embed-subs");
  else if (subs) args.push("--write-subs", "--write-auto-subs", "--sub-langs", subs.split(",").map((l) => `${l}.*,${l}`).join(","), "--embed-subs");
  // show the captions by default in any player (gallery, VLC, ours)
  if (subs) args.push(...(c === "webm" ? [] : ["--convert-subs", "srt"]), "--postprocessor-args", "EmbedSubtitle:-disposition:s:0 default");
  return args;
}
function audioArgs() {
  const a = $("#afmt").value, lang = $("#alang").value;
  const f = lang && lang !== "all" ? `ba[language^=${lang}]/ba/b` : "ba/b";
  const args = ["-f", f, "-x", "--audio-format", a];
  if (!["wav", "flac", "alac", "best"].includes(a)) args.push("--audio-quality", $("#abr").value + "K");
  if (a === "alac") args.push("--postprocessor-args", "ExtractAudio:-acodec alac"); // yt-dlp would otherwise write AAC
  return args;
}

/** First web link in a text (shared text often has a title before the link). */
function findUrl(text) {
  const m = String(text || "").match(/https?:\/\/[^\s"'<>]+/i);
  return m ? m[0].replace(/[).,]+$/, "") : "";
}
function allowed(url) {
  try {
    const u = new URL(url);
    if (!/^https?:$/.test(u.protocol)) return false;
    const h = u.hostname.toLowerCase();
    // never home-network addresses
    return !(h === "localhost" || /^(127\.|10\.|192\.168\.|169\.254\.|172\.(1[6-9]|2\d|3[01])\.|0\.)/.test(h) || h.endsWith(".local") || h.includes(":"));
  } catch { return false; }
}

// ---------- jobs ----------
// Every job goes straight to the phone's download queue, which keeps running in the background
// (even if the app is closed — then the file is saved to Download/SK Downloader by itself).
const rowOf = new Map(); // job id -> its row, for progress events
const jobsEl = $("#jobs");

function jobRow(id, url, kind) {
  const li = document.createElement("li");
  li.innerHTML = `<div><b>${kind === "finder" ? "🔎 Finder" : kind === "audio" ? "🎵 Audio" : "🎬 Video"}</b> <span class="muted small"></span></div>
    <div class="small state">Waiting in line…</div><div class="bar"><div style="width:0%"></div></div>
    <div class="row-actions"><button class="btn ghost sm cancel">Cancel</button></div>`;
  li.querySelector(".muted").textContent = url;
  jobsEl.prepend(li);
  $("#jobs-card").hidden = false;
  li.querySelector(".cancel").onclick = async () => {
    li.querySelector(".state").textContent = "Cancelling…";
    try { await Ytdl.cancel({ id }); } catch { /* already finished */ }
  };
  rowOf.set(id, li);
  return li;
}

function jobFailed(li, msg, retry) {
  li.querySelector(".state").innerHTML = msg === "Cancelled" ? "Cancelled" : `<span class="err">❌ ${esc(friendly(msg))}</span>`;
  li.querySelector(".cancel")?.remove();
  const act = li.querySelector(".row-actions");
  // a failed download gets a Retry button so the user can try again with one tap
  if (retry && msg !== "Cancelled" && act && !act.querySelector(".retry")) {
    const b = document.createElement("button");
    b.className = "btn ghost sm retry"; b.textContent = "🔄 Dobara koshish";
    b.onclick = () => { li.remove(); retry(); };
    act.append(b);
  }
  jobDone();
}

function jobDone() {
  setTimeout(() => { if (!jobsEl.querySelector(".cancel") && !jobsEl.children.length) $("#jobs-card").hidden = true; }, 3000);
}

async function addJob(url, kind, args) {
  const id = "j" + Date.now() + Math.random().toString(36).slice(2, 6);
  const li = jobRow(id, url, kind);
  try {
    const all = store.get("dlTor", false) ? [...args, "--proxy", "socks5://127.0.0.1:9050"] : args;
    const res = await Ytdl.download({ url, id, kind, args: all });
    li.querySelector(".bar > div").style.width = "100%";
    li.querySelector(".state").textContent = "✅ Downloaded";
    li.querySelector(".cancel")?.remove();
    for (const f of res.files) await deliver(f);
    setTimeout(() => li.remove(), 2500);
    jobDone();
  } catch (e) {
    jobFailed(li, String(e?.message || e), () => addJob(url, kind, args));
  }
}

// downloads that were started before the app was closed and opened again
async function resumeJobs() {
  try {
    const { jobs } = await Ytdl.activeJobs();
    for (const j of jobs) if (!rowOf.has(j.id)) {
      const li = jobRow(j.id, j.url, j.kind);
      if (j.started) li.querySelector(".state").textContent = "Downloading in the background…";
    }
  } catch { /* old engine */ }
  await takeFinished();
}

async function takeFinished() {
  try {
    const { files } = await Ytdl.takeFinished();
    for (const f of files || []) addFile({ name: f.name, uri: f.uri, where: f.where, mime: f.mime, size: f.size });
    if (files?.length) toast(`✅ ${files.length} download${files.length > 1 ? "s" : ""} finished while the app was closed — saved in Download/SK Downloader`);
  } catch { /* nothing */ }
}

function friendly(msg) {
  if (/proxy|SOCKS|127\.0\.0\.1:9050/i.test(msg) && store.get("dlTor", false)) return "Tor is not running — open Orbot and tap START, or turn off “Download through Tor” in Settings.";
  if (/Unsupported URL/i.test(msg)) return "This website or link is not supported.";
  if (/private|login|sign in|cookies/i.test(msg)) return "This video is private or needs a login, so it cannot be downloaded.";
  if (/Unable to download webpage|timed out|Network|resolve/i.test(msg)) return "No internet or the site did not answer. Try again.";
  if (/Requested format is not available/i.test(msg)) return "That quality is not available — choose “Best available”.";
  return msg + "  (If a site stopped working, open Settings → Update engine.)";
}

if (native) {
  Ytdl.addListener("progress", (p) => {
    const li = rowOf.get(p.id);
    if (!li) return;
    const pct = Math.max(0, Math.min(100, p.percent));
    li.querySelector(".bar > div").style.width = pct + "%";
    if (p.line === "finder") {
      li.querySelector(".state").textContent = `${p.paused ? "⏸ Paused" : "Downloading"} ${pct.toFixed(1)}%${p.detail ? " · " + p.detail : ""}`;
      if (p.name) li.querySelector(".muted").textContent = p.name;
      const pb = li.querySelector(".pause");
      if (pb) pb.textContent = p.paused ? "▶ Resume" : "⏸ Pause";
      return;
    }
    li.querySelector(".state").textContent = !p.line && pct === 0
      ? "Getting video details…"
      : pct >= 100 || /Merger|ExtractAudio|ffmpeg/i.test(p.line || "")
        ? "Finishing (joining video and sound)…"
        : `Downloading ${pct.toFixed(1)}%${p.eta > 0 ? ` · ${Math.ceil(p.eta / 60)} min left` : ""}`;
  });
  // a job that belonged to an earlier (closed) screen ended
  Ytdl.addListener("away", async (p) => {
    const li = rowOf.get(p.id);
    if (p.ok) {
      await takeFinished();
      if (li) { li.querySelector(".state").textContent = "✅ Saved in Download/SK Downloader"; li.querySelector(".cancel")?.remove(); setTimeout(() => li.remove(), 2500); jobDone(); }
    } else if (li && li.querySelector(".cancel")) jobFailed(li, p.error || "Failed");
  });
}

// ---------- saving ----------
const whenVisible = () => document.hidden
  ? new Promise((ok) => document.addEventListener("visibilitychange", function on() { if (!document.hidden) { document.removeEventListener("visibilitychange", on); ok(); } }))
  : Promise.resolve();

async function deliver(f) {
  let rec;
  if (store.get("saveMode", "ask") === "ask") {
    await whenVisible(); // the "Save as" screen can only open while the app is on screen
    try {
      const r = await Ytdl.saveAs({ path: f.path });
      if (r.saved) { rec = { name: r.name, uri: r.uri, where: "the folder you chose" }; }
    } catch (e) { toast(String(e?.message || e)); }
    if (!rec) {
      // not saved: keep it in the list with Save buttons
      addFile({ name: f.name, path: f.path, mime: f.mime, size: f.size, pending: true });
      toast("Not saved yet — tap “Save” in My downloads.");
      return;
    }
  } else {
    const r = await Ytdl.saveToDownloads({ path: f.path });
    rec = { name: r.name, uri: r.uri, where: r.where };
  }
  addFile({ ...rec, mime: f.mime, size: f.size });
  toast(`✅ Saved: ${rec.name}`);
}

function addFile(rec) {
  const files = store.get("files", []);
  files.unshift({ ...rec, date: Date.now() });
  store.set("files", files.slice(0, 100));
  renderFiles();
}

function renderFiles() {
  const files = store.get("files", []);
  const el = $("#files");
  if (!files.length) return;
  el.replaceChildren(...files.map((f, i) => {
    const li = document.createElement("li");
    li.innerHTML = `<div><b></b></div><div class="small muted">${f.size ? size(f.size) + " · " : ""}${new Date(f.date).toLocaleString()}${f.where ? " · " + esc(f.where) : ""}</div><div class="row-actions"></div>`;
    li.querySelector("b").textContent = f.name;
    const act = li.querySelector(".row-actions");
    const btn = (t, fn, cls = "ghost") => { const b = document.createElement("button"); b.className = `btn ${cls} sm`; b.textContent = t; b.onclick = fn; act.append(b); };
    const update = (patch) => { const all = store.get("files", []); all[i] = { ...all[i], ...patch }; store.set("files", all); renderFiles(); };
    const src = f.pending ? f.path : f.uri;
    btn("▶ Play", () => playFile({ uri: src, name: f.name }), "");
    btn("✂ Edit", () => openEditor({ uri: src, name: f.name }));
    if (f.pending) {
      btn("💾 Save as…", async () => { const r = await Ytdl.saveAs({ path: f.path }).catch((e) => toast(String(e.message || e))); if (r?.saved) { update({ pending: false, path: null, uri: r.uri, name: r.name, where: "the folder you chose" }); toast(`✅ Saved: ${r.name}`); } }, "");
      btn("Save to Downloads", async () => { const r = await Ytdl.saveToDownloads({ path: f.path }); update({ pending: false, path: null, uri: r.uri, where: r.where }); toast(`✅ Saved in ${r.where}`); });
    } else {
      btn("Open with…", () => Ytdl.open({ uri: f.uri, mime: f.mime }).catch((e) => toast(String(e.message || e))));
      btn("Share", () => Ytdl.share({ uri: f.uri, mime: f.mime }).catch((e) => toast(String(e.message || e))));
    }
    btn("🗑 Delete", async () => {
      if (!confirm(`"${f.name}" delete karein? File phone se hat jayegi.`)) return;
      try {
        if (native && (f.uri || f.path)) await Ytdl.deleteFile({ uri: f.uri, path: f.pending ? f.path : undefined });
        toast("🗑 File delete ho gayi");
      } catch (e) { toast(String(e?.message || e)); }
      // remove from the list whatever happened (if the file was already gone, this tidies the list)
      const all = store.get("files", []); all.splice(i, 1); store.set("files", all); renderFiles(); if (!all.length) location.reload();
    });
    return li;
  }));
}

// ---------- start a download ----------
$("#go").onclick = () => {
  const url = findUrl($("#url").value) || $("#url").value.trim();
  if (!url) return toast("Paste a video link first.");
  if (!allowed(url)) return toast("That does not look like a video link (https://…).");
  if (!native) return toast("Install the SK Downloader app to download.");
  const m = mode();
  if (m !== "audio") addJob(url, "video", videoArgs());
  if (m !== "video") addJob(url, "audio", audioArgs());
  $("#url").value = "";
};
$("#paste").onclick = async () => {
  try {
    const text = Clipboard ? (await Clipboard.read()).value : await navigator.clipboard.readText();
    $("#url").value = findUrl(text) || text || "";
    if (!$("#url").value) toast("The clipboard is empty — copy a video link first.");
  } catch { toast("Could not read the clipboard — long-press the box and choose Paste."); }
};

// ---------- theme ----------
const darkQuery = window.matchMedia("(prefers-color-scheme: dark)");
function applyTheme(theme = store.get("theme", "system"), accent = store.get("accent", "blue")) {
  const t = theme === "system" ? (darkQuery.matches ? "dark" : "light") : theme;
  document.documentElement.dataset.theme = t;
  document.documentElement.dataset.accent = accent;
  document.querySelector('meta[name="theme-color"]').content = t === "light" ? "#ffffff" : "#0f172a";
}
applyTheme();
darkQuery.addEventListener?.("change", () => applyTheme());
// preview while choosing
["#theme", "#accent"].forEach((s) => $(s).addEventListener("change", () => applyTheme($("#theme").value, $("#accent").value)));

// ---------- help ----------
$("#open-help").onclick = () => ($("#help").hidden = false);
$("#close-help").onclick = () => ($("#help").hidden = true);

// ---------- settings ----------
$("#open-settings").onclick = () => {
  $("#theme").value = store.get("theme", "system");
  $("#accent").value = store.get("accent", "blue");
  $("#save-mode").value = store.get("saveMode", "ask");
  $("#dl-tor").checked = store.get("dlTor", false);
  $("#settings").hidden = false;
};
$("#close-settings").onclick = () => { $("#settings").hidden = true; applyTheme(); };
// choices are kept as soon as they are picked (no need to press Save)
$("#save-mode").addEventListener("change", () => store.set("saveMode", $("#save-mode").value));
$("#dl-tor").addEventListener("change", () => store.set("dlTor", $("#dl-tor").checked));
$("#theme").addEventListener("change", () => { store.set("theme", $("#theme").value); applyTheme(); });
$("#accent").addEventListener("change", () => { store.set("accent", $("#accent").value); applyTheme(); });
$("#save-settings").onclick = async () => {
  store.set("saveMode", $("#save-mode").value);
  store.set("dlTor", $("#dl-tor").checked);
  store.set("theme", $("#theme").value);
  store.set("accent", $("#accent").value);
  applyTheme();
  const pin = $("#pin-new").value.trim();
  if (pin) {
    if (!/^\d{4,8}$/.test(pin)) { $("#settings-msg").textContent = "PIN must be 4–8 digits."; return; }
    store.set("pin", await sha(pin));
  }
  $("#pin-new").value = "";
  $("#settings").hidden = true;
  toast("Settings saved.");
};
$("#pin-new").placeholder = store.get("pin", null) ? "PIN is on — type a new one to change it" : "4–8 digits, empty = no lock";
$("#update-engine").onclick = () => updateEngine(true);

// ---------- device block (owner can disable this app remotely) ----------
function deviceBlockOverlay(show) {
  let el = $("#dev-block");
  if (!show) { el?.remove(); return; }
  if (el) return;
  el = document.createElement("div");
  el.id = "dev-block";
  el.style.cssText = "position:fixed;inset:0;z-index:99999;background:#0b141a;color:#e9edef;display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center;padding:32px;font-size:18px;line-height:1.6";
  el.innerHTML = "<div style='font-size:52px'>⛔</div><div style='margin-top:14px;font-weight:700'>Yeh app band kar di gayi hai</div><div style='margin-top:8px;font-size:15px;opacity:.8'>Owner ne is phone par SK Downloader ko off kar diya hai.<br>Dobara chalane ke liye owner se raabta karein.</div>";
  document.body.appendChild(el);
}
async function checkDevice(initial) {
  if (!native || !Ytdl.deviceCheckin) return;
  try {
    const r = initial ? await Ytdl.deviceCheckin() : await Ytdl.deviceStatus();
    deviceBlockOverlay(r && r.active === false);
  } catch { /* offline: leave as-is */ }
}

// ---------- owner control (list my devices, block / unblock) ----------
$("#open-owner").onclick = () => { $("#settings").hidden = true; $("#owner").hidden = false; $("#owner-key").value = store.get("ownerKey", ""); };
$("#close-owner").onclick = () => { $("#owner").hidden = true; $("#owner-list").innerHTML = ""; };
$("#owner-load").onclick = () => loadDevices();
async function loadDevices() {
  const key = $("#owner-key").value.trim();
  if (key.length < 6) { $("#owner-msg").textContent = "Admin key kam az kam 6 character."; return; }
  store.set("ownerKey", key);
  $("#owner-msg").textContent = "Loading…"; $("#owner-list").innerHTML = "";
  try {
    const { devices } = await Ytdl.deviceAdminList({ key });
    $("#owner-msg").textContent = devices.length ? `${devices.length} device(s)` : "Abhi koi device nahi.";
    const myId = store.get("myDevId", "");
    for (const d of devices) {
      const row = document.createElement("div");
      row.className = "file-row";
      row.style.cssText = "display:flex;align-items:center;gap:8px;padding:10px;border-radius:10px;background:#1f2c34;margin-top:6px";
      const seen = d.lastSeen ? new Date(d.lastSeen).toLocaleString() : "—";
      row.innerHTML = `<div style="flex:1;min-width:0"><div style="font-weight:600">${esc(d.model || d.name || d.devId)}${d.devId === myId ? " (yeh phone)" : ""}</div>`
        + `<div class="small muted">v${esc(d.ver || "?")} · last seen ${esc(seen)} · ${d.active ? "🟢 Active" : "🔴 Blocked"}</div></div>`;
      const btn = document.createElement("button");
      btn.className = "btn " + (d.active ? "ghost" : "");
      btn.textContent = d.active ? "Block" : "Unblock";
      btn.onclick = async () => {
        btn.disabled = true;
        try { await Ytdl.deviceAdminSet({ key, devId: d.devId, active: !d.active }); toast(d.active ? "Blocked" : "Unblocked"); loadDevices(); }
        catch { toast("Nahi ho saka"); btn.disabled = false; }
      };
      row.appendChild(btn);
      $("#owner-list").appendChild(row);
    }
  } catch (e) {
    $("#owner-msg").textContent = "Ghalat admin key, ya net masla.";
  }
}

async function updateEngine(manual) {
  if (!native) return;
  if (manual) $("#settings-msg").textContent = "Updating… (this needs internet)";
  try {
    const r = await Ytdl.update();
    store.set("lastUpdate", Date.now());
    $("#engine").textContent = `Engine ready · yt-dlp ${r.version}`;
    if (manual) $("#settings-msg").textContent = r.status === "ALREADY_UP_TO_DATE" ? `Already the newest (${r.version}).` : `Updated to ${r.version}.`;
  } catch (e) {
    if (manual) $("#settings-msg").textContent = String(e?.message || e);
  }
}

// ---------- tools: browser, player, editor ----------
const extOf = (name) => (String(name).match(/\.([a-z0-9]{2,5})$/i)?.[1] || "").toLowerCase();
const baseOf = (name) => String(name).replace(/\.[a-z0-9]{2,5}$/i, "");
const AUDIO_EXT = ["mp3", "m4a", "aac", "wav", "flac", "opus", "ogg", "oga", "wma", "amr"];

$("#t-browser").onclick = async () => {
  if (!native) return toast("Install the SK Downloader app to use the browser.");
  const r = await Ytdl.openBrowser({}).catch((e) => toast(String(e.message || e)));
  if (r?.url) {
    $("#url").value = r.url;
    window.scrollTo({ top: 0, behavior: "smooth" });
    toast("Link ready — choose Video or Audio and tap ⬇ Download.");
  }
};
$("#t-guard").onclick = async () => {
  if (!native) return toast("Install the SK Downloader app for Privacy Guard.");
  await Ytdl.openPrivacy().catch((e) => toast(String(e.message || e)));
};
$("#t-remote").onclick = async () => {
  if (!native) return toast("Install the SK Downloader app to use the remote.");
  await Ytdl.openRemote().catch((e) => toast(String(e.message || e)));
};
$("#t-player").onclick = async () => {
  if (!native) return toast("Install the SK Downloader app to use the player.");
  const f = await Ytdl.pickMedia().catch(() => null);
  if (f?.uri) playFile({ uri: f.uri, name: f.name });
};
$("#t-editor").onclick = async () => {
  if (!native) return toast("Install the SK Downloader app to use the editor.");
  const f = await Ytdl.pickMedia().catch(() => null);
  if (f?.uri) openEditor({ uri: f.uri, name: f.name });
};

/** Plays in the built-in player; formats the phone can't decode are converted with FFmpeg first. */
async function playFile(f) {
  const r = await Ytdl.play({ uri: f.uri, title: f.name }).catch((e) => ({ error: String(e.message || e) }));
  if (!r?.error) return;
  if (r.error !== "unsupported") return toast("Could not play: " + r.error);
  if (!confirm(`Your phone cannot play “${f.name}” directly.\n\nConvert it now (on this phone) and play it?`)) return;
  const info = await Ytdl.mediaInfo({ uri: f.uri }).catch(() => ({ video: true, duration: 0 }));
  const ext = info.video === false ? "m4a" : "mp4";
  const args = ext === "mp4"
    ? ["-i", "{in}", "-map", "0:v:0", "-map", "0:a:0?", ...(await vEnc(23)), "-c:a", "aac", "-b:a", "160k", "-movflags", "+faststart", "{out}"]
    : ["-i", "{in}", "-vn", "-c:a", "aac", "-b:a", "192k", "{out}"];
  const out = await runEdit({ uri: f.uri, args, ext, name: baseOf(f.name) + "_playable", duration: info.duration, label: "Converting to play" });
  if (out) {
    await Ytdl.play({ uri: out.path, title: f.name }).catch(() => {});
    if (confirm("Keep the converted copy (it plays everywhere)?")) await deliver(out);
  }
}

// ----- editor -----
let edFile = null, edInfo = { duration: 0, video: true }, encList = null;

async function encoders() {
  if (!encList) encList = (await Ytdl.encoders().catch(() => ({ list: [] }))).list || [];
  return encList;
}
/** Best H.264 encoder this phone's FFmpeg has. */
async function vEnc(crf) {
  const e = await encoders();
  if (e.includes("libx264")) return ["-c:v", "libx264", "-preset", "veryfast", "-crf", String(crf), "-pix_fmt", "yuv420p"];
  if (e.includes("h264_mediacodec")) return ["-c:v", "h264_mediacodec", "-b:v", crf >= 28 ? "1500k" : "5M"];
  return ["-c:v", "mpeg4", "-q:v", crf >= 28 ? "6" : "3"];
}
function aEncFor(ext) {
  return {
    mp3: ["-c:a", "libmp3lame", "-q:a", "2"], wav: ["-c:a", "pcm_s16le"], flac: ["-c:a", "flac"],
    opus: ["-c:a", "libopus", "-b:a", "128k"], webm: ["-c:a", "libopus", "-b:a", "128k"],
    ogg: ["-c:a", "libvorbis", "-q:a", "5"], avi: ["-c:a", "libmp3lame", "-q:a", "3"],
  }[ext] || ["-c:a", "aac", "-b:a", "192k"];
}
function secs(t) {
  const parts = String(t).trim().split(":").map(Number);
  if (parts.some((n) => isNaN(n))) return NaN;
  return parts.reduce((a, n) => a * 60 + n, 0);
}
const clock = (s) => `${Math.floor(s / 60)}:${String(Math.floor(s % 60)).padStart(2, "0")}`;

async function openEditor(f) {
  if (!native) return;
  edFile = f;
  $("#ed-name").textContent = f.name;
  $("#ed-info").textContent = "Reading the file…";
  $("#editor").hidden = false;
  edInfo = await Ytdl.mediaInfo({ uri: f.uri }).catch(() => ({ duration: 0, video: true }));
  if (AUDIO_EXT.includes(extOf(f.name))) edInfo.video = false;
  $("#ed-info").textContent = `${edInfo.video ? "🎬 Video" : "🎵 Audio"}${edInfo.duration ? " · " + clock(edInfo.duration) : ""}${edInfo.width ? ` · ${edInfo.width}×${edInfo.height}` : ""}`;
  $("#ed-start").value = "0:00";
  $("#ed-end").value = edInfo.duration ? clock(edInfo.duration) : "";
  // formats this phone's FFmpeg can make
  const e = await encoders();
  const fmts = edInfo.video
    ? ["mp4", "mkv", "mov", "avi", ...(e.includes("libvpx-vp9") ? ["webm"] : []), "gif", "mp3", "m4a", "wav", "flac", ...(e.includes("libopus") ? ["opus"] : []), ...(e.includes("libvorbis") ? ["ogg"] : [])]
    : ["mp3", "m4a", "wav", "flac", ...(e.includes("libopus") ? ["opus"] : []), ...(e.includes("libvorbis") ? ["ogg"] : [])];
  $("#ed-fmt").innerHTML = fmts.map((x) => `<option value="${x}">${x.toUpperCase()}</option>`).join("");
  for (const o of $("#ed-op").options) o.hidden = !edInfo.video && ["audio", "compress", "mute", "rotate"].includes(o.value);
  if ($("#ed-op").selectedOptions[0]?.hidden) $("#ed-op").value = "trim";
  syncEditor();
}
function syncEditor() {
  const op = $("#ed-op").value;
  $("#ed-trim").hidden = op !== "trim";
  $("#ed-fast-box").hidden = op !== "trim";
  $("#ed-fmt-box").hidden = op !== "convert";
  $("#ed-size-box").hidden = op !== "compress";
  $("#ed-rot-box").hidden = op !== "rotate";
  $("#ed-speed-box").hidden = op !== "speed";
  $("#ed-vol-box").hidden = op !== "volume";
}
$("#ed-op").onchange = syncEditor;
$("#ed-close").onclick = () => ($("#editor").hidden = true);
$("#ed-play").onclick = () => edFile && playFile(edFile);

/** FFmpeg options for the chosen edit: {args, ext, name, duration}. */
async function buildEdit() {
  const op = $("#ed-op").value, inExt = extOf(edFile.name) || (edInfo.video ? "mp4" : "mp3"), base = baseOf(edFile.name);
  const dur = edInfo.duration || 0, video = edInfo.video;
  const keepExt = video ? (["mp4", "mkv", "mov", "webm", "avi"].includes(inExt) ? inExt : "mp4") : inExt;
  const sameAudio = aEncFor(keepExt);
  switch (op) {
    case "trim": {
      const a = secs($("#ed-start").value), b = $("#ed-end").value.trim() ? secs($("#ed-end").value) : dur;
      if (isNaN(a) || isNaN(b) || b <= a) throw new Error("Check the start and end times (for example 0:15 and 1:30).");
      const cut = ["-ss", String(a), "-to", String(b), "-i", "{in}"];
      const args = $("#ed-fast").checked
        ? [...cut, "-map", "0:v?", "-map", "0:a?", "-c", "copy", "-avoid_negative_ts", "make_zero", "{out}"]
        : [...cut, ...(video ? await vEnc(20) : []), ...sameAudio, ...(keepExt === "mp4" ? ["-movflags", "+faststart"] : []), "{out}"];
      return { args, ext: keepExt, name: `${base}_cut`, duration: b - a };
    }
    case "convert": case "audio": {
      const to = op === "audio" ? "mp3" : $("#ed-fmt").value;
      const audioOnly = AUDIO_EXT.includes(to);
      let args;
      if (audioOnly) args = ["-i", "{in}", "-vn", ...aEncFor(to), "{out}"];
      else if (to === "gif") args = ["-i", "{in}", "-vf", "fps=12,scale=480:-2:flags=lanczos,split[a][b];[a]palettegen[p];[b][p]paletteuse", "-loop", "0", "{out}"];
      else if (to === "mkv") args = ["-i", "{in}", "-map", "0", "-c", "copy", "{out}"]; // MKV holds anything: no re-encoding
      else if (to === "webm") args = ["-i", "{in}", "-c:v", "libvpx-vp9", "-b:v", "0", "-crf", "33", "-deadline", "realtime", "-cpu-used", "8", "-c:a", "libopus", "{out}"];
      else if (to === "avi") args = ["-i", "{in}", "-c:v", "mpeg4", "-q:v", "3", ...aEncFor("avi"), "{out}"];
      else args = ["-i", "{in}", ...(await vEnc(22)), ...aEncFor(to), "-movflags", "+faststart", "{out}"];
      return { args, ext: to, name: base, duration: dur };
    }
    case "compress": {
      const h = $("#ed-size").value;
      return { args: ["-i", "{in}", "-vf", `scale=-2:'min(${h},ih)'`, ...(await vEnc(28)), "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart", "{out}"], ext: "mp4", name: `${base}_${h}p`, duration: dur };
    }
    case "mute":
      return { args: ["-i", "{in}", "-map", "0:v", "-c", "copy", "-an", "{out}"], ext: keepExt, name: `${base}_nosound`, duration: dur };
    case "rotate":
      return { args: ["-i", "{in}", "-vf", $("#ed-rot").value, ...(await vEnc(20)), "-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart", "{out}"], ext: "mp4", name: `${base}_rotated`, duration: dur };
    case "speed": {
      const sp = Number($("#ed-speed").value);
      const args = video
        ? ["-i", "{in}", "-vf", `setpts=PTS/${sp}`, "-af", `atempo=${sp}`, ...(await vEnc(21)), "-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart", "{out}"]
        : ["-i", "{in}", "-af", `atempo=${sp}`, ...sameAudio, "{out}"];
      return { args, ext: video ? "mp4" : keepExt, name: `${base}_${sp}x`, duration: dur / sp };
    }
    case "volume": {
      const v = $("#ed-vol").value;
      const args = video
        ? ["-i", "{in}", "-map", "0:v?", "-map", "0:a", "-c:v", "copy", "-af", `volume=${v}`, ...sameAudio, "{out}"]
        : ["-i", "{in}", "-vn", "-af", `volume=${v}`, ...sameAudio, "{out}"];
      return { args, ext: keepExt, name: `${base}_vol${Math.round(v * 100)}`, duration: dur };
    }
  }
  throw new Error("Choose what to do");
}

$("#ed-go").onclick = async () => {
  let job;
  try { job = await buildEdit(); } catch (e) { return toast(e.message); }
  $("#editor").hidden = true;
  const out = await runEdit({ uri: edFile.uri, ...job, label: $("#ed-op").selectedOptions[0].textContent });
  if (out) await deliver(out);
};

let editing = null;
/** Runs one FFmpeg job with the progress card; returns the new file or null. */
async function runEdit({ uri, args, ext, name, duration, label }) {
  if (editing) { toast("Please wait — another edit is running."); return null; }
  const id = "e" + Date.now();
  editing = id;
  $("#edit-card").hidden = false;
  $("#ec-state").textContent = `${label}… 0%`;
  $("#ec-bar").style.width = "0%";
  $("#ec-cancel").onclick = () => Ytdl.cancelEdit({ id }).catch(() => {});
  const h = await Ytdl.addListener("editProgress", (p) => {
    if (p.id !== id) return;
    $("#ec-bar").style.width = p.percent + "%";
    $("#ec-state").textContent = `${label}… ${Math.floor(p.percent)}%`;
  });
  try {
    const out = await Ytdl.edit({ uri, args, ext, name, id, duration: duration || 0 });
    toast("✅ Done: " + out.name);
    return out;
  } catch (e) {
    const msg = String(e?.message || e);
    if (msg !== "Cancelled") alert("Editing failed:\n\n" + msg);
    else toast("Cancelled");
    return null;
  } finally {
    h?.remove?.();
    editing = null;
    $("#edit-card").hidden = true;
  }
}

// ---------- start-up ----------
(async () => {
  syncOptions();
  renderFiles();
  await lockIfNeeded();
  if (!native) { $("#engine").textContent = "Open this inside the SK Downloader Android app."; return; }
  // owner remote control: learn this device's id, apply any block, then re-check periodically
  try { const r = await Ytdl.deviceCheckin(); if (r?.devId) store.set("myDevId", r.devId); deviceBlockOverlay(r && r.active === false); } catch {}
  setTimeout(() => checkDevice(false), 8000);
  setInterval(() => checkDevice(false), 60000);
  const useShared = (text) => {
    const u = findUrl(text);
    if (!u) return;
    $("#url").value = u;
    toast("Link received — choose Video or Audio and tap Download.");
  };
  Ytdl.addListener("shared", (d) => useShared(d.text));
  Ytdl.takeShared().then((d) => d.text && useShared(d.text)).catch(() => {});
  // "Open with → SK Downloader" on a video / audio file
  const useOpened = (d) => d?.uri && playFile({ uri: d.uri, name: d.name || "Video" });
  Ytdl.addListener("opened", useOpened);
  Ytdl.takeOpened().then(useOpened).catch(() => {});
  resumeJobs();
  try {
    const r = await Ytdl.init();
    $("#engine").textContent = `Engine ready · yt-dlp ${r.version}`;
    // keep yt-dlp fresh (sites change often): at most once every 3 days
    if (Date.now() - store.get("lastUpdate", 0) > 3 * 86400000) updateEngine(false);
  } catch (e) {
    $("#engine").innerHTML = `<span class="err">${esc(String(e?.message || e))}</span>`;
  }
})();
