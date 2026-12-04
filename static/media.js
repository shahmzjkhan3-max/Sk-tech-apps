// ▶ Player and ✂ Editor for "My videos" (works in any browser; the editor needs ffmpeg on the computer).
(() => {
  const $ = (id) => document.getElementById(id);
  const csrf = $("csrf").value;
  const enc = encodeURIComponent;
  const post = async (url, fields) => {
    const body = new FormData();
    body.append("csrf", csrf);
    Object.entries(fields).forEach(([k, v]) => body.append(k, v));
    const res = await fetch(url, { method: "POST", body });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(data.error || "Error " + res.status);
    return data;
  };
  const fmt = (t) => {
    t = Math.max(0, t || 0);
    const h = Math.floor(t / 3600), m = Math.floor((t % 3600) / 60), s = Math.floor(t % 60);
    const d = (t % 1).toFixed(1).slice(1);
    return (h ? h + ":" + String(m).padStart(2, "0") : m) + ":" + String(s).padStart(2, "0") + (d !== ".0" ? d : "");
  };
  const parse = (v) => {
    v = String(v).trim();
    if (!v) return NaN;
    return v.split(":").reduce((a, p) => a * 60 + parseFloat(p || 0), 0);
  };
  const lockScroll = (on) => document.body.classList.toggle("noscroll", on);

  // ------------------------------------------------------------------ player
  const P = { box: $("player"), v: $("pl-video"), name: "" };
  const flash = (text) => {
    const f = $("pl-flash");
    f.textContent = text; f.classList.add("show");
    clearTimeout(flash.t); flash.t = setTimeout(() => f.classList.remove("show"), 700);
  };
  const posKey = (n) => "sk-pos:" + n;

  async function play(name) {
    closeEditor();
    P.name = name;
    $("pl-title").textContent = name;
    $("pl-msg").classList.add("hidden");
    $("pl-native").classList.toggle("hidden", !(window.SKENV && window.SKENV.local));
    $("pl-edit").classList.toggle("hidden", !(window.SKENV && window.SKENV.ffmpeg));
    P.v.querySelectorAll("track").forEach((t) => t.remove());
    P.v.src = "/stream/" + enc(name);
    P.v.playbackRate = parseFloat(localStorage.getItem("sk-speed") || "1");
    $("pl-speed").value = String(P.v.playbackRate);
    P.v.style.objectFit = localStorage.getItem("sk-fit") || "contain";
    $("pl-fit").value = P.v.style.objectFit;
    P.box.classList.remove("hidden");
    lockScroll(true);
    const saved = parseFloat(localStorage.getItem(posKey(name)) || "0");
    P.v.addEventListener("loadedmetadata", () => {
      if (saved > 5 && saved < P.v.duration - 5) { P.v.currentTime = saved; flash("Resumed at " + fmt(saved)); }
    }, { once: true });
    P.v.play().catch(() => {});
    // captions next to the file (name.en.vtt / name.srt)
    $("pl-subs-box").classList.add("hidden");
    try {
      const { subs } = await (await fetch("/api/subs/" + enc(name))).json();
      if (subs.length && P.name === name) {
        const sel = $("pl-subs");
        sel.replaceChildren(new Option("Off", ""));
        subs.forEach((s, i) => {
          const t = document.createElement("track");
          t.kind = "subtitles"; t.label = s.label; t.src = "/subs/" + enc(s.name);
          P.v.append(t);
          sel.append(new Option(s.label, String(i)));
        });
        sel.value = "";
        $("pl-subs-box").classList.remove("hidden");
      }
    } catch (e) { /* no captions */ }
  }

  function closePlayer() {
    if (P.box.classList.contains("hidden")) return;
    savePos();
    if (document.pictureInPictureElement === P.v) document.exitPictureInPicture().catch(() => {});
    if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
    P.v.pause(); P.v.removeAttribute("src"); P.v.load();
    P.box.classList.add("hidden");
    lockScroll(false);
  }

  function savePos() {
    if (!P.name || !isFinite(P.v.duration)) return;
    const t = P.v.currentTime;
    if (t > 5 && t < P.v.duration - 5) localStorage.setItem(posKey(P.name), String(t));
    else localStorage.removeItem(posKey(P.name));
  }

  P.v.addEventListener("timeupdate", () => { if (Math.floor(P.v.currentTime) % 5 === 0) savePos(); });
  P.v.addEventListener("error", () => {
    const m = $("pl-msg");
    m.replaceChildren();
    m.append("This browser cannot play this file's format. ");
    if (window.SKENV && window.SKENV.ffmpeg) {
      const b = document.createElement("button");
      b.textContent = "🔁 Make a playable MP4 copy";
      b.onclick = async () => {
        try { await post("/api/edit", { name: P.name, op: "convert", to: "mp4" }); closePlayer(); window.SKrefresh(); }
        catch (e) { alert(e.message); }
      };
      m.append(b);
    }
    if (window.SKENV && window.SKENV.local) {
      const b = document.createElement("button");
      b.className = "secondary"; b.textContent = "🪟 Open in the Windows player";
      b.onclick = () => SK.local(P.name, "open");
      m.append(" ", b);
    }
    m.classList.remove("hidden");
  });
  $("pl-close").onclick = closePlayer;
  $("pl-play").onclick = () => (P.v.paused ? P.v.play() : P.v.pause());
  document.querySelectorAll("[data-skip]").forEach((b) => {
    b.onclick = () => { P.v.currentTime += parseFloat(b.dataset.skip); };
  });
  $("pl-speed").onchange = (e) => {
    P.v.playbackRate = parseFloat(e.target.value);
    localStorage.setItem("sk-speed", e.target.value);
  };
  $("pl-fit").onchange = (e) => { P.v.style.objectFit = e.target.value; localStorage.setItem("sk-fit", e.target.value); };
  $("pl-subs").onchange = (e) => {
    [...P.v.textTracks].forEach((t, i) => { t.mode = String(i) === e.target.value ? "showing" : "disabled"; });
  };
  $("pl-loop").onclick = (e) => { P.v.loop = !P.v.loop; e.target.classList.toggle("on", P.v.loop); flash(P.v.loop ? "Repeat on" : "Repeat off"); };
  const pip = async () => {
    try {
      if (document.pictureInPictureElement) await document.exitPictureInPicture();
      else await P.v.requestPictureInPicture();
    } catch (e) { flash("Mini window not available"); }
  };
  $("pl-pip").onclick = pip;
  const full = () => (document.fullscreenElement ? document.exitFullscreen() : $("player").querySelector(".pl-stage").requestFullscreen()).catch(() => {});
  $("pl-full").onclick = full;
  P.v.addEventListener("dblclick", (e) => { e.preventDefault(); full(); });
  $("pl-edit").onclick = () => { const n = P.name; closePlayer(); edit(n); };
  $("pl-native").onclick = () => { P.v.pause(); SK.local(P.name, "open"); };
  if (!document.pictureInPictureEnabled) $("pl-pip").classList.add("hidden");

  document.addEventListener("keydown", (e) => {
    if (P.box.classList.contains("hidden") || e.target.matches("input, select, textarea")) return;
    const k = e.key;
    const speeds = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2, 2.5, 3];
    if (k === " " || k === "k") { e.preventDefault(); P.v.paused ? P.v.play() : P.v.pause(); }
    else if (k === "ArrowRight") { P.v.currentTime += 10; flash("+10 s"); }
    else if (k === "ArrowLeft") { P.v.currentTime -= 10; flash("−10 s"); }
    else if (k === "ArrowUp") { e.preventDefault(); P.v.volume = Math.min(1, P.v.volume + 0.1); flash("🔊 " + Math.round(P.v.volume * 100) + "%"); }
    else if (k === "ArrowDown") { e.preventDefault(); P.v.volume = Math.max(0, P.v.volume - 0.1); flash("🔉 " + Math.round(P.v.volume * 100) + "%"); }
    else if (k === "f" || k === "F") full();
    else if (k === "m" || k === "M") { P.v.muted = !P.v.muted; flash(P.v.muted ? "🔇 Muted" : "🔊 Sound on"); }
    else if (k === "p" || k === "P") pip();
    else if (k === ">" || k === "<") {
      let i = speeds.indexOf(P.v.playbackRate); if (i < 0) i = 2;
      i = Math.max(0, Math.min(speeds.length - 1, i + (k === ">" ? 1 : -1)));
      P.v.playbackRate = speeds[i]; $("pl-speed").value = String(speeds[i]);
      localStorage.setItem("sk-speed", String(speeds[i])); flash(speeds[i] + "×");
    } else if (k === "Escape" && !document.fullscreenElement) closePlayer();
  });
  window.addEventListener("beforeunload", savePos);

  // ------------------------------------------------------------------ editor
  const E = { box: $("editor"), v: $("ed-video"), name: "", dur: 0 };
  const op = () => E.box.querySelector("input[name=op]:checked").value;
  function showPanel() {
    E.box.querySelectorAll(".ed-panel").forEach((p) => p.classList.toggle("hidden", p.dataset.op !== op()));
  }
  E.box.querySelectorAll("input[name=op]").forEach((r) => r.addEventListener("change", showPanel));

  async function edit(name) {
    closePlayer();
    E.name = name; E.dur = 0;
    $("ed-title").textContent = "✂ " + name;
    $("ed-err").classList.add("hidden");
    $("ed-info").textContent = "Reading the file…";
    $("ed-start").value = "0:00"; $("ed-end").value = "";
    E.v.src = "/stream/" + enc(name);
    E.box.classList.remove("hidden");
    lockScroll(true);
    showPanel();
    try {
      const i = await (await fetch("/api/info/" + enc(name))).json();
      E.dur = i.duration || 0;
      $("ed-end").value = E.dur ? fmt(E.dur) : "";
      const parts = [E.dur ? "⏱ " + fmt(E.dur) : "", i.width ? `🖼 ${i.width}×${i.height}` : "🎵 audio only",
        i.vcodec ? "video " + i.vcodec : "", i.acodec ? "sound " + i.acodec : "no sound", i.size_mb + " MB"];
      $("ed-info").textContent = parts.filter(Boolean).join(" · ");
      const noVideo = !i.vcodec;
      ["compress", "mute", "rotate"].forEach((o) => {
        const r = E.box.querySelector(`input[name=op][value=${o}]`);
        r.disabled = noVideo; r.parentElement.classList.toggle("off", noVideo);
      });
      if (noVideo && ["compress", "mute", "rotate"].includes(op())) { E.box.querySelector("input[value=trim]").checked = true; showPanel(); }
    } catch (e) { $("ed-info").textContent = ""; }
  }

  function closeEditor() {
    if (E.box.classList.contains("hidden")) return;
    E.v.pause(); E.v.removeAttribute("src"); E.v.load();
    E.box.classList.add("hidden");
    lockScroll(false);
  }

  $("ed-close").onclick = closeEditor;
  $("ed-set-start").onclick = () => { $("ed-start").value = fmt(E.v.currentTime); };
  $("ed-set-end").onclick = () => { $("ed-end").value = fmt(E.v.currentTime); };
  $("ed-preview").onclick = () => {
    const s = parse($("ed-start").value), en = parse($("ed-end").value);
    if (!(s >= 0)) return;
    E.v.currentTime = s; E.v.play();
    const stop = () => { if (en > s && E.v.currentTime >= en) { E.v.pause(); E.v.removeEventListener("timeupdate", stop); } };
    E.v.addEventListener("timeupdate", stop);
  };
  $("ed-go").onclick = async () => {
    const err = $("ed-err");
    err.classList.add("hidden");
    const o = op();
    const f = { name: E.name, op: o };
    if (o === "trim") {
      const s = parse($("ed-start").value), en = parse($("ed-end").value || String(E.dur));
      if (!(s >= 0) || !(en > s)) { err.textContent = "Write the start and end like 1:05 — the end must be after the start."; err.classList.remove("hidden"); return; }
      Object.assign(f, { start: s, end: en, exact: $("ed-exact").checked ? "1" : "0" });
    } else if (o === "audio") Object.assign(f, { format: $("ed-afmt").value, bitrate: $("ed-abr").value });
    else if (o === "compress") Object.assign(f, { height: $("ed-height").value, quality: $("ed-quality").value });
    else if (o === "convert") f.to = $("ed-to").value;
    else if (o === "rotate") f.by = $("ed-by").value;
    else if (o === "speed") f.by = $("ed-speed").value;
    const btn = $("ed-go");
    btn.disabled = true;
    try {
      await post("/api/edit", f);
      closeEditor();
      window.SKrefresh();
      document.getElementById("jobs").scrollIntoView({ behavior: "smooth", block: "center" });
    } catch (e) {
      err.textContent = e.message; err.classList.remove("hidden");
    } finally { btn.disabled = false; }
  };
  document.addEventListener("keydown", (e) => { if (e.key === "Escape" && !E.box.classList.contains("hidden")) closeEditor(); });

  // ------------------------------------------------------------------ this computer (Windows app)
  async function local(name, how) {
    try { await post("/api/local/open", { name, how }); } catch (e) { alert(e.message); }
  }
  $("open-browser").onclick = async () => {
    try { await post("/api/local/browser", {}); } catch (e) { alert(e.message); }
  };

  window.SK = { play, edit, local };
})();
