const csrf = document.getElementById("csrf").value;
const form = document.getElementById("dl-form");
const errBox = document.getElementById("form-error");
const jobsEl = document.getElementById("jobs");
const filesEl = document.getElementById("files");

function el(tag, attrs = {}, text = "") {
  const e = document.createElement(tag);
  Object.entries(attrs).forEach(([k, v]) => e.setAttribute(k, v));
  if (text) e.textContent = text;
  return e;
}

function syncOptions() {
  const mode = form.querySelector("input[name=mode]:checked").value;
  const video = mode !== "audio", audio = mode !== "video";
  document.getElementById("opt-quality").classList.toggle("hidden", !video);
  document.getElementById("opt-container").classList.toggle("hidden", !video);
  document.getElementById("opt-afmt").classList.toggle("hidden", !audio);
  const lossless = ["wav", "flac", "alac", "original"].includes(form.afmt.value);
  document.getElementById("opt-abr").classList.toggle("hidden", !audio || lossless);
}
form.addEventListener("change", syncOptions);
syncOptions();

form.addEventListener("submit", async (ev) => {
  ev.preventDefault();
  errBox.classList.add("hidden");
  const btn = document.getElementById("dl-btn");
  btn.disabled = true;
  try {
    const res = await fetch("/api/download", { method: "POST", body: new FormData(form) });
    const data = await res.json();
    if (!res.ok) throw new Error(data.error || "Error");
    document.getElementById("url").value = "";
    refreshJobs();
  } catch (e) {
    errBox.textContent = e.message;
    errBox.classList.remove("hidden");
  } finally {
    btn.disabled = false;
  }
});

window.SKrefresh = () => { refreshJobs(); refreshFiles(); };
const labels = { queued: "⏳ Waiting", downloading: "⬇ Downloading", processing: "⚙ Processing", done: "✅ Done", error: "❌ Failed", paused: "⏸ Paused" };
async function jobAction(path, fields) {
  const body = new FormData(); body.append("csrf", csrf);
  Object.entries(fields).forEach(([k, v]) => body.append(k, v));
  const res = await fetch(path, { method: "POST", body });
  if (!res.ok) { try { alert((await res.json()).error || "Error"); } catch (e) { /* ignore */ } }
  refreshJobs();
}

async function refreshJobs() {
  const res = await fetch("/api/jobs");
  if (res.status === 401) return location.reload();
  const { jobs } = await res.json();
  jobsEl.replaceChildren();
  if (!jobs.length) jobsEl.append(el("li", { class: "muted" }, "No downloads yet."));
  for (const j of jobs) {
    const li = el("li");
    const box = el("div", { class: "grow" });
    box.append(el("div", {}, j.title || j.url));
    let status = labels[j.status] || j.status;
    if (j.step && j.status !== "error") status += ` (${j.step})`;
    if ((j.status === "downloading" || j.status === "paused") && j.percent != null) status += ` ${j.percent}% ${j.speed || ""}`;
    if (j.detail && j.status !== "done" && j.status !== "error") status += " · " + j.detail;
    if (j.error) status += " — " + j.error;
    box.append(el("div", { class: "muted" }, status));
    if (j.status === "downloading" || j.status === "processing" || j.status === "paused") {
      const bar = el("div", { class: "bar" }), fill = el("div");
      fill.style.width = (j.percent || 0) + "%";
      bar.append(fill); box.append(bar);
    }
    li.append(box);
    const running = ["queued", "processing", "downloading", "paused"].includes(j.status);
    if (j.finder === "engine" && (j.status === "downloading" || j.status === "paused")) {
      const p = el("button", { class: "link" }, j.status === "paused" ? "▶ Resume" : "⏸ Pause");
      p.onclick = () => jobAction("/api/finder/pause", { id: j.id, on: j.status === "paused" ? "0" : "1" });
      li.append(p);
    }
    if ((j.edit || j.finder) && running && !(j.finder && j.status === "processing")) {
      const c = el("button", { class: "link del" }, "Cancel");
      c.onclick = () => { if (j.edit || confirm("Cancel this download?")) jobAction("/api/jobs/cancel", { id: j.id }); };
      li.append(c);
    }
    if (j.status === "done" && j.filenames) {
      const links = el("span", { class: "links" });
      for (const name of j.filenames) {
        const ext = name.split(".").pop().toUpperCase();
        if (/^(MP4|MKV|WEBM|MOV|M4V|MP3|M4A|OPUS|OGG|WAV|FLAC|AAC)$/.test(ext)) {
          const pl = el("button", { class: "link" }, "▶ " + ext);
          pl.onclick = () => window.SK.play(name);
          links.append(pl);
        }
        links.append(el("a", { href: "/files/" + encodeURIComponent(name) }, "Save " + ext));
      }
      li.append(links);
    }
    jobsEl.append(li);
  }
  return jobs;
}

async function refreshFiles() {
  const res = await fetch("/api/files");
  if (!res.ok) return;
  const { files, local, browser, ffmpeg } = await res.json();
  window.SKENV = { local, browser, ffmpeg };
  document.getElementById("open-browser").classList.toggle("hidden", !browser);
  filesEl.replaceChildren();
  if (!files.length) filesEl.append(el("li", { class: "muted" }, "Empty."));
  for (const f of files) {
    const li = el("li");
    const media = f.kind === "video" || f.kind === "audio";
    const label = el("span", { class: "grow" + (media ? " playable" : "") }, `${f.kind === "audio" ? "🎵" : f.kind === "video" ? "🎬" : "📄"} ${f.name} (${f.size_mb} MB)`);
    if (media) { label.title = "Play"; label.onclick = () => window.SK.play(f.name); }
    li.append(label);
    const act = el("span", { class: "actions" });
    if (media) {
      const play = el("button", { class: "link" }, "▶ Play");
      play.onclick = () => window.SK.play(f.name);
      act.append(play);
      if (ffmpeg) {
        const edit = el("button", { class: "link" }, "✂ Edit");
        edit.onclick = () => window.SK.edit(f.name);
        act.append(edit);
      }
    }
    if (local) {
      const folder = el("button", { class: "link", title: "Show in folder" }, "📂");
      folder.onclick = () => window.SK.local(f.name, "folder");
      act.append(folder);
    }
    act.append(el("a", { href: "/files/" + encodeURIComponent(f.name) }, "Save"));
    const del = el("button", { class: "link del" }, "Delete");
    del.onclick = async () => {
      if (!confirm("Delete " + f.name + "?")) return;
      const body = new FormData();
      body.append("csrf", csrf); body.append("name", f.name);
      await fetch("/api/files/delete", { method: "POST", body });
      refreshFiles();
    };
    act.append(del); li.append(act); filesEl.append(li);
  }
}

let lastDone = -1;
async function tick() {
  const jobs = (await refreshJobs()) || [];
  const done = jobs.filter((j) => j.status === "done").length;
  if (done !== lastDone) { lastDone = done; refreshFiles(); }
  const busy = jobs.some((j) => ["queued", "downloading", "processing", "paused"].includes(j.status));
  setTimeout(tick, busy ? 1000 : 4000);
}
tick();

// "Save" asks where to put the file (folder + name) in Chrome / Edge; other browsers use their normal download.
document.addEventListener("click", async (e) => {
  const a = e.target.closest('a[href^="/files/"]');
  if (!a || !window.showSaveFilePicker) return;
  e.preventDefault();
  const name = decodeURIComponent(a.getAttribute("href").slice(7));
  const ext = name.includes(".") ? "." + name.split(".").pop().toLowerCase() : "";
  let handle;
  try {
    handle = await window.showSaveFilePicker({
      suggestedName: name,
      types: ext ? [{ description: ext.slice(1).toUpperCase() + " file", accept: { "application/octet-stream": [ext] } }] : undefined,
    });
  } catch (err) {
    if (err.name !== "AbortError") location.href = a.href; // picker not allowed: normal download
    return;
  }
  const old = a.textContent;
  a.textContent = "Saving…";
  try {
    const res = await fetch(a.href);
    if (!res.ok) throw new Error("HTTP " + res.status);
    await res.body.pipeTo(await handle.createWritable());
    a.textContent = "✅ Saved";
  } catch (err) {
    a.textContent = old;
    alert("Could not save: " + err.message);
  }
  setTimeout(() => (a.textContent = old), 3000);
});
