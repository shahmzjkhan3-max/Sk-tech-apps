// SK Downloader (Android): UI for the Ytdl plugin (yt-dlp + FFmpeg on the phone).
"use strict";
const $ = (s) => document.querySelector(s);
// capacitor.js (copied from @capacitor/core at build time) provides registerPlugin
const core = window.capacitorExports || {};
const Cap = core.Capacitor || window.Capacitor;
const native = !!Cap?.isNativePlatform?.() && typeof core.registerPlugin === "function";
const Ytdl = native ? core.registerPlugin("Ytdl") : null;
const Clipboard = native ? core.registerPlugin("Clipboard") : null;

const store = {
  get: (k, d) => { try { return JSON.parse(localStorage.getItem("skd-" + k)) ?? d; } catch { return d; } },
  set: (k, v) => localStorage.setItem("skd-" + k, JSON.stringify(v)),
};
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
  $("#b-box").hidden = m === "video" || ["wav", "flac", "best"].includes($("#afmt").value);
}
document.querySelectorAll("input[name=mode], #afmt").forEach((e) => e.addEventListener("change", syncOptions));

function videoArgs() {
  const q = $("#quality").value, c = $("#container").value;
  const f = q === "best" ? "bv*+ba/b" : `bv*[height<=${q}]+ba/b[height<=${q}]/b`;
  const args = ["-f", f, "--merge-output-format", c];
  if (c === "mp4") args.push("-S", "vcodec:h264,acodec:m4a"); // plays on every phone
  return args;
}
function audioArgs() {
  const a = $("#afmt").value;
  const args = ["-f", "ba/b", "-x", "--audio-format", a];
  if (!["wav", "flac", "best"].includes(a)) args.push("--audio-quality", $("#abr").value + "K");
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
const queue = [];
const rowOf = new Map(); // job id -> its row, for progress events
let running = false;
const jobsEl = $("#jobs");

function addJob(url, kind, args) {
  const id = "j" + Date.now() + Math.random().toString(36).slice(2, 6);
  const li = document.createElement("li");
  li.innerHTML = `<div><b>${kind === "audio" ? "🎵 Audio" : "🎬 Video"}</b> <span class="muted small"></span></div>
    <div class="small state">Waiting…</div><div class="bar"><div style="width:0%"></div></div>
    <div class="row-actions"><button class="btn ghost sm cancel">Cancel</button></div>`;
  li.querySelector(".muted").textContent = url;
  jobsEl.prepend(li);
  $("#jobs-card").hidden = false;
  const job = { id, url, kind, args, li, cancelled: false };
  li.querySelector(".cancel").onclick = async () => {
    job.cancelled = true;
    li.querySelector(".state").textContent = "Cancelling…";
    try { await Ytdl.cancel({ id }); } catch { /* not started yet */ }
  };
  queue.push(job);
  rowOf.set(id, li);
  pump();
}

async function pump() {
  if (running) return;
  const job = queue.shift();
  if (!job) return;
  running = true;
  const st = job.li.querySelector(".state"), bar = job.li.querySelector(".bar > div");
  if (job.cancelled) { st.textContent = "Cancelled"; finishJob(job); return; }
  st.textContent = "Getting video details…";
  try {
    const res = await Ytdl.download({ url: job.url, id: job.id, args: job.args });
    bar.style.width = "100%";
    st.textContent = "✅ Downloaded";
    for (const f of res.files) await deliver(f);
    setTimeout(() => job.li.remove(), 2500);
  } catch (e) {
    const msg = String(e?.message || e);
    st.innerHTML = msg === "Cancelled" ? "Cancelled" : `<span class="err">❌ ${esc(friendly(msg))}</span>`;
    job.li.querySelector(".cancel").remove();
  }
  finishJob(job);
}
function finishJob() {
  running = false;
  if (!queue.length && !jobsEl.querySelector(".cancel")) setTimeout(() => { if (!jobsEl.children.length) $("#jobs-card").hidden = true; }, 3000);
  pump();
}
function friendly(msg) {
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
    li.querySelector(".state").textContent = pct >= 100 || /Merger|ExtractAudio|ffmpeg/i.test(p.line || "")
      ? "Finishing (joining video and sound)…"
      : `Downloading ${pct.toFixed(1)}%${p.eta > 0 ? ` · ${Math.ceil(p.eta / 60)} min left` : ""}`;
  });
}

// ---------- saving ----------
async function deliver(f) {
  let rec;
  if (store.get("saveMode", "ask") === "ask") {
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
    if (f.pending) {
      btn("💾 Save as…", async () => { const r = await Ytdl.saveAs({ path: f.path }).catch((e) => toast(String(e.message || e))); if (r?.saved) { update({ pending: false, path: null, uri: r.uri, name: r.name, where: "the folder you chose" }); toast(`✅ Saved: ${r.name}`); } }, "");
      btn("Save to Downloads", async () => { const r = await Ytdl.saveToDownloads({ path: f.path }); update({ pending: false, path: null, uri: r.uri, where: r.where }); toast(`✅ Saved in ${r.where}`); });
    } else {
      btn("▶ Open", () => Ytdl.open({ uri: f.uri, mime: f.mime }).catch((e) => toast(String(e.message || e))), "");
      btn("Share", () => Ytdl.share({ uri: f.uri, mime: f.mime }).catch((e) => toast(String(e.message || e))));
    }
    btn("✕", () => { const all = store.get("files", []); all.splice(i, 1); store.set("files", all); renderFiles(); if (!all.length) location.reload(); });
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

// ---------- settings ----------
$("#open-settings").onclick = () => { $("#save-mode").value = store.get("saveMode", "ask"); $("#settings").hidden = false; };
$("#close-settings").onclick = () => ($("#settings").hidden = true);
$("#save-settings").onclick = async () => {
  store.set("saveMode", $("#save-mode").value);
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

// ---------- start-up ----------
(async () => {
  syncOptions();
  renderFiles();
  await lockIfNeeded();
  if (!native) { $("#engine").textContent = "Open this inside the SK Downloader Android app."; return; }
  const useShared = (text) => {
    const u = findUrl(text);
    if (!u) return;
    $("#url").value = u;
    toast("Link received — choose Video or Audio and tap Download.");
  };
  Ytdl.addListener("shared", (d) => useShared(d.text));
  Ytdl.takeShared().then((d) => d.text && useShared(d.text)).catch(() => {});
  try {
    const r = await Ytdl.init();
    $("#engine").textContent = `Engine ready · yt-dlp ${r.version}`;
    // keep yt-dlp fresh (sites change often): at most once every 3 days
    if (Date.now() - store.get("lastUpdate", 0) > 3 * 86400000) updateEngine(false);
  } catch (e) {
    $("#engine").innerHTML = `<span class="err">${esc(String(e?.message || e))}</span>`;
  }
})();
