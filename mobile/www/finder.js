// 🔎 SK Finder (phone) — uses globals from app.js: $, Ytdl, native, store, toast, esc, jobRow, jobFailed, jobDone, deliver.
"use strict";
(() => {
  const card = $("#finder"), list = $("#fd-results"), msg = $("#fd-msg"), srcSel = $("#fd-src"), q = $("#fd-q");
  let engine = null; // null = not asked yet

  srcSel.value = store.get("finderSrc", "all");
  $("#t-finder").onclick = () => {
    card.hidden = !card.hidden;
    if (!card.hidden) { card.scrollIntoView({ behavior: "smooth", block: "start" }); if (!q.value) q.focus(); }
    if (native && engine === null) Ytdl.finderInfo().then((r) => { engine = !!r.engine; }).catch(() => { engine = false; });
  };

  function el(tag, cls, text) {
    const e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text) e.textContent = text;
    return e;
  }

  /** Starts a Finder download; shows it in "Downloading" and saves the file like other downloads. */
  async function get(fields, label) {
    if (!native) return toast("Install the SK Downloader app to download.");
    const id = "f" + Date.now() + Math.random().toString(36).slice(2, 6);
    const li = jobRow(id, label || fields.title || "Download", "finder");
    if (fields.kind !== "url") {
      const pb = el("button", "btn ghost sm pause", "⏸ Pause");
      pb.onclick = () => Ytdl.finderPause({ id, on: pb.textContent.includes("Pause") }).catch(() => {});
      li.querySelector(".row-actions").prepend(pb);
    }
    li.querySelector(".state").textContent = "Starting…";
    $("#jobs-card").scrollIntoView({ behavior: "smooth", block: "center" });
    try {
      const res = await Ytdl.finderGet({ id, ...fields });
      li.querySelector(".bar > div").style.width = "100%";
      li.querySelector(".state").textContent = "✅ Downloaded";
      li.querySelector(".cancel")?.remove(); li.querySelector(".pause")?.remove();
      for (const f of res.files) await deliver(f);
      setTimeout(() => li.remove(), 2500);
      jobDone();
      return true;
    } catch (e) {
      li.querySelector(".pause")?.remove();
      jobFailed(li, String(e?.message || e));
      return false;
    }
  }

  async function showFiles(r, box, btn) {
    if (box.childElementCount) { box.replaceChildren(); btn.textContent = "📄 Files"; return; }
    btn.textContent = "…";
    try {
      const { files } = await Ytdl.finderFiles({ id: r.id });
      btn.textContent = "📄 Hide";
      if (!files.length) box.append(el("div", "small muted", "No files."));
      for (const f of files) {
        const row = el("div", "fd-file");
        row.append(el("span", "", `${f.name} · ${f.format || ""}${f.size ? " · " + f.size : ""}${f.original ? "" : " (copy)"}`));
        const b = el("button", "btn ghost sm", "⬇");
        b.onclick = () => { b.disabled = true; b.textContent = "✓"; get({ kind: "url", url: f.url, title: f.name }, f.name); };
        row.append(b);
        box.append(row);
      }
    } catch (e) {
      btn.textContent = "📄 Files";
      toast(String(e?.message || e));
    }
  }

  function render(results) {
    list.replaceChildren();
    for (const r of results) {
      const li = el("li", "fd-item");
      li.append(el("div", "t", `${r.icon} ${r.title}`));
      const meta = [r.source, r.kind, r.year, r.by, r.size, r.popular ? Number(r.popular).toLocaleString() + (r.views ? " views" : " downloads") : ""].filter(Boolean).join(" · ");
      li.append(el("div", "small muted", meta));
      const act = el("div", "row-actions");
      const files = el("div", "fd-files");
      if (r.files) {
        const fb = el("button", "btn ghost sm", "📄 Files");
        fb.onclick = () => showFiles(r, files, fb);
        act.append(fb);
      }
      if (r.engine && engine !== false) {
        const eb = el("button", "btn ghost sm", "⬇ All");
        eb.onclick = () => {
          if (r.bytes > 1024 ** 3 && !confirm(`This item is ${r.size}. Download all of it?`)) return;
          eb.disabled = true;
          get({ kind: "archive", ident: r.id, title: r.title }, r.title);
        };
        act.append(eb);
      }
      if (r.video) { // YouTube: use the normal downloader with the chosen video / audio settings
        const vb = el("button", "btn sm", "⬇ Download");
        vb.onclick = () => { vb.disabled = true; vb.textContent = "✓ Added"; $("#url").value = r.video; $("#go").click(); };
        act.append(vb);
      }
      if (r.url) {
        const db = el("button", "btn sm", "⬇ Download");
        db.onclick = () => { db.disabled = true; get({ kind: "url", url: r.url, title: r.title }, r.title); };
        act.append(db);
      }
      const pg = el("button", "btn ghost sm", "🔗");
      pg.title = "Open the page";
      pg.onclick = () => (native ? Ytdl.openBrowser({ url: r.page }) : window.open(r.page, "_blank")).catch?.(() => {});
      act.append(pg);
      li.append(act, files);
      list.append(li);
    }
  }

  async function search() {
    const text = q.value.trim();
    if (!text) return;
    if (!native) return toast("Install the SK Downloader app to search.");
    q.blur();
    msg.textContent = "Searching…";
    list.replaceChildren();
    $("#fd-go").disabled = true;
    try {
      const data = await Ytdl.finderSearch({ q: text, src: srcSel.value });
      const n = data.results.length;
      msg.textContent = n ? `${n} results` : "Nothing found — try other words or another search engine.";
      if (data.problems?.length) msg.textContent += `  ⚠ Did not answer: ${data.problems.join(", ")} (internet?)`;
      render(data.results);
    } catch (e) {
      msg.textContent = "Search failed: " + (e?.message || e) + " (internet?)";
    } finally {
      $("#fd-go").disabled = false;
    }
  }

  $("#fd-form").addEventListener("submit", (e) => { e.preventDefault(); search(); });
  srcSel.addEventListener("change", () => { store.set("finderSrc", srcSel.value); if (q.value.trim()) search(); });
  $("#fd-magnet-go").onclick = async () => {
    const m = $("#fd-magnet").value.trim();
    if (!m) return toast("Paste a magnet link first.");
    if (!/^magnet:\?/i.test(m)) return toast("This is not a magnet link (magnet:?xt=urn:btih:…)");
    const dn = new URLSearchParams(m.slice(8)).get("dn") || "Magnet link";
    $("#fd-magnet").value = "";
    get({ kind: "magnet", magnet: m, title: dn }, dn);
  };
  $("#fd-torrent").onclick = async () => {
    if (!native) return;
    const f = await Ytdl.finderPickTorrent().catch(() => null);
    if (f?.uri) get({ kind: "torrent", uri: f.uri, title: f.name }, f.name);
  };
})();
