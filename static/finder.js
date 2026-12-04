// 🔎 SK Finder — search free, legal sources; download single files directly or the whole item with the SK engine.
(() => {
  const $ = (id) => document.getElementById(id);
  const csrf = $("csrf").value;
  const srcSel = $("fd-src"), q = $("fd-q"), msg = $("fd-msg"), list = $("fd-results"), err = $("fd-err");
  let engine = false;

  function el(tag, attrs = {}, text = "") {
    const e = document.createElement(tag);
    Object.entries(attrs).forEach(([k, v]) => e.setAttribute(k, v));
    if (text) e.textContent = text;
    return e;
  }
  function showErr(t) { err.textContent = t; err.classList.toggle("hidden", !t); }

  async function post(fields, file) {
    showErr("");
    const body = new FormData();
    body.append("csrf", csrf);
    Object.entries(fields).forEach(([k, v]) => body.append(k, v));
    if (file) body.append("file", file);
    const res = await fetch("/api/finder/get", { method: "POST", body });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) { showErr(data.error || "Error"); return false; }
    if (window.SKrefresh) window.SKrefresh();
    document.querySelector("#jobs")?.scrollIntoView({ behavior: "smooth", block: "center" });
    return true;
  }

  async function loadSources() {
    const res = await fetch("/api/finder/sources");
    if (!res.ok) return;
    const data = await res.json();
    engine = data.engine;
    const saved = localStorage.getItem("sk-finder-src");
    for (const s of data.sources) {
      const o = el("option", { value: s.id }, s.name);
      if (s.id === saved) o.selected = true;
      srcSel.append(o);
    }
    if (!engine) $("fd-magnet-go").title = "The SK engine is not available here";
  }
  srcSel.addEventListener("change", () => {
    localStorage.setItem("sk-finder-src", srcSel.value);
    if (q.value.trim()) doSearch();
  });

  async function showFiles(r, box, btn) {
    if (box.childElementCount) { box.replaceChildren(); btn.textContent = "📄 Files"; return; }
    btn.textContent = "Loading…";
    try {
      const res = await fetch("/api/finder/files?id=" + encodeURIComponent(r.id));
      const data = await res.json();
      if (!res.ok) throw new Error(data.error || "Error");
      btn.textContent = "📄 Hide files";
      if (!data.files.length) box.append(el("div", { class: "muted" }, "No files."));
      for (const f of data.files) {
        const row = el("div", { class: "fd-file" });
        row.append(el("span", { class: "grow" }, `${f.name}  ·  ${f.format || ""} ${f.size ? "· " + f.size : ""}${f.original ? "" : "  (copy)"}`));
        const b = el("button", { class: "link", type: "button" }, "⬇");
        b.title = "Download this file";
        b.onclick = async () => { b.disabled = true; if (!(await post({ kind: "url", url: f.url }))) b.disabled = false; else b.textContent = "✅"; };
        row.append(b);
        box.append(row);
      }
    } catch (e) {
      btn.textContent = "📄 Files";
      showErr(e.message);
    }
  }

  function render(results) {
    list.replaceChildren();
    for (const r of results) {
      const li = el("li", { class: "fd-item" });
      const box = el("div", { class: "grow" });
      box.append(el("div", { class: "fd-title" }, `${r.icon} ${r.title}`));
      const meta = [r.source, r.kind, r.year, r.by, r.size, r.popular ? r.popular.toLocaleString() + (r.views ? " views" : " downloads") : ""].filter(Boolean).join(" · ");
      box.append(el("div", { class: "muted" }, meta));
      const files = el("div", { class: "fd-files" });
      const act = el("div", { class: "actions fd-actions" });
      if (r.files) {
        const fb = el("button", { class: "link", type: "button" }, "📄 Files");
        fb.onclick = () => showFiles(r, files, fb);
        act.append(fb);
      }
      if (r.engine && engine) {
        const eb = el("button", { class: "link", type: "button" }, "⬇ All (SK engine)");
        eb.title = "Download the whole item" + (r.size ? " (" + r.size + ")" : "");
        eb.onclick = async () => {
          if (r.bytes > 2 * 1024 ** 3 && !confirm(`This item is ${r.size}. Download all of it?`)) return;
          eb.disabled = true;
          if (await post({ kind: "archive", id: r.id, title: r.title })) eb.textContent = "✅ Added"; else eb.disabled = false;
        };
        act.append(eb);
      }
      if (r.video) { // YouTube: the normal downloader, with the chosen video / audio settings
        const vb = el("button", { class: "link", type: "button" }, "⬇ Download");
        vb.onclick = () => {
          const f = document.getElementById("dl-form");
          f.url.value = r.video; vb.disabled = true; vb.textContent = "✅ Added";
          f.requestSubmit(); f.scrollIntoView({ behavior: "smooth" });
        };
        act.append(vb);
      }
      if (r.url) {
        const db = el("button", { class: "link", type: "button" }, "⬇ Download");
        db.onclick = async () => { db.disabled = true; if (await post({ kind: "url", url: r.url, title: r.title })) db.textContent = "✅ Added"; else db.disabled = false; };
        act.append(db);
      }
      const page = el("a", { href: r.page, target: "_blank", rel: "noopener noreferrer" }, "🔗 Page");
      act.append(page);
      box.append(act, files);
      li.append(box);
      list.append(li);
    }
  }

  async function doSearch() {
    const text = q.value.trim();
    if (!text) return;
    showErr("");
    msg.textContent = "Searching…";
    list.replaceChildren();
    $("fd-go").disabled = true;
    try {
      const res = await fetch(`/api/finder/search?src=${encodeURIComponent(srcSel.value)}&q=${encodeURIComponent(text)}`);
      if (res.status === 401) return location.reload();
      const data = await res.json();
      if (!res.ok) throw new Error(data.error || "Error");
      const n = data.results.length;
      msg.textContent = n ? `${n} results` : "Nothing found here — try other words or another search engine.";
      if (data.problems.length) msg.textContent += `  ⚠ Did not answer: ${data.problems.join(", ")}`;
      render(data.results);
    } catch (e) {
      msg.textContent = "";
      showErr("Search failed: " + e.message + " (internet?)");
    } finally {
      $("fd-go").disabled = false;
    }
  }

  $("fd-form").addEventListener("submit", (e) => { e.preventDefault(); doSearch(); });
  $("fd-magnet-go").addEventListener("click", async () => {
    const m = $("fd-magnet").value.trim();
    if (!m) return;
    if (await post({ kind: "magnet", magnet: m })) $("fd-magnet").value = "";
  });
  $("fd-file").addEventListener("change", async (e) => {
    const f = e.target.files[0];
    if (f && (await post({ kind: "torrent" }, f))) e.target.value = "";
  });
  loadSources();
})();
