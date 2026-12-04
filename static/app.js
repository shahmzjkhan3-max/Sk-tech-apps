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
  const lossless = ["wav", "flac", "original"].includes(form.afmt.value);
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
const labels = { queued: "⏳ Waiting", downloading: "⬇ Downloading", processing: "⚙ Processing", done: "✅ Done", error: "❌ Failed" };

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
    if (j.status === "downloading" && j.percent != null) status += ` ${j.percent}% ${j.speed || ""}`;
    if (j.error) status += " — " + j.error;
    box.append(el("div", { class: "muted" }, status));
    if (j.status === "downloading" || j.status === "processing") {
      const bar = el("div", { class: "bar" }), fill = el("div");
      fill.style.width = (j.percent || 0) + "%";
      bar.append(fill); box.append(bar);
    }
    li.append(box);
    if (j.edit && (j.status === "queued" || j.status === "processing")) {
      const c = el("button", { class: "link del" }, "Cancel");
      c.onclick = async () => {
        const body = new FormData(); body.append("csrf", csrf); body.append("id", j.id);
        await fetch("/api/jobs/cancel", { method: "POST", body });
      };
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
  const busy = jobs.some((j) => ["queued", "downloading", "processing"].includes(j.status));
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
