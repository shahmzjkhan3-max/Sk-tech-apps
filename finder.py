"""SK Finder — search free, legal sources and download (direct or with the SK engine, peer-to-peer).

Sources (the user picks one, or "all"):
  * Internet Archive (archive.org) — public-domain / freely licensed movies, dramas, audio, books, software
  * Wikimedia Commons — freely licensed videos, audio and pictures
Plus: a magnet link or .torrent file the user already has.

Works without the peer-to-peer engine too (then only direct downloads); the engine is libtorrent.
"""
from __future__ import annotations

import json
import os
import re
import shutil
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

UA = "SK-Finder/1.0 (personal downloader)"
TIMEOUT = 20
MAX_TORRENT_FILE = 10 * 1024 * 1024

SOURCES = [
    ("all", "🌐 All sources (sab jagah)"),
    ("youtube", "🎥 YouTube — videos, tilawat, naat, lectures"),
    ("archive", "📚 Internet Archive — everything"),
    ("archive_movies", "🎬 Archive — movies, dramas, videos"),
    ("archive_audio", "🎵 Archive — audio, naat, tilawat, songs, audiobooks"),
    ("archive_texts", "📖 Archive — books"),
    ("archive_software", "🎮 Archive — software and old games"),
    ("commons", "🖼 Wikimedia Commons — free videos, audio, photos"),
]
SOURCE_IDS = {s for s, _ in SOURCES}
_YT_ID = re.compile(r"[A-Za-z0-9_-]{11}")


def search_youtube(q: str, rows: int = 20, newest: bool = False) -> list[dict]:
    import yt_dlp
    with yt_dlp.YoutubeDL({"quiet": True, "no_warnings": True, "extract_flat": "in_playlist", "skip_download": True}) as y:
        info = y.extract_info(("ytsearchdate" if newest else "ytsearch") + f"{rows}:{q}", download=False)
    out = []
    for e in info.get("entries") or []:
        vid = str(e.get("id") or "")
        if not _YT_ID.fullmatch(vid):
            continue
        d = int(e.get("duration") or 0)
        length = "" if d <= 0 else (f"{d // 3600}:{d // 60 % 60:02d}:{d % 60:02d}" if d >= 3600 else f"{d // 60}:{d % 60:02d}")
        link = f"https://www.youtube.com/watch?v={vid}"
        out.append({"source": "YouTube", "src": "youtube", "id": vid, "title": str(e.get("title") or vid)[:200],
                    "kind": "video", "icon": "🎥", "year": "", "by": str(e.get("channel") or e.get("uploader") or "")[:80],
                    "size": length, "bytes": 0, "popular": int(e.get("view_count") or 0), "views": True,
                    "page": link, "video": link, "files": False, "engine": False})
    return out
_ARCHIVE_TYPES = {"archive": None, "archive_movies": "movies", "archive_audio": "audio",
                  "archive_texts": "texts", "archive_software": "software"}
KIND_ICON = {"movies": "🎬", "audio": "🎵", "texts": "📖", "software": "🎮", "image": "🖼", "data": "📄",
             "video": "🎬", "web": "🌐", "etree": "🎵"}

# direct downloads only from these sites (never from an address the browser made up)
DIRECT_HOSTS = ("archive.org", "upload.wikimedia.org")


def _get(url: str, limit: int = 8 * 1024 * 1024) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=TIMEOUT) as r:  # noqa: S310 - fixed https hosts
        data = r.read(limit + 1)
    if len(data) > limit:
        raise ValueError("answer too big")
    return data


def _json(url: str):
    try:
        return json.loads(_get(url).decode("utf-8", "replace"))
    except (urllib.error.URLError, TimeoutError, ConnectionError):
        time.sleep(1.5)  # one more try: archive.org sometimes drops a request
        return json.loads(_get(url).decode("utf-8", "replace"))


def human(n) -> str:
    try:
        n = float(n)
    except (TypeError, ValueError):
        return ""
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if n < 1024 or unit == "TB":
            return f"{n:.0f} {unit}" if unit in ("B", "KB") else f"{n:.1f} {unit}"
        n /= 1024
    return ""


def allowed_direct(url: str) -> bool:
    try:
        u = urllib.parse.urlparse(url)
    except ValueError:
        return False
    host = (u.hostname or "").lower()
    return u.scheme == "https" and any(host == h or host.endswith("." + h) for h in DIRECT_HOSTS)


# ------------------------------------------------------------------ search

# words that say WHAT is wanted ("movie", "مووی") or WHEN ("latest", "نئی") rather than a title
MOVIE_WORDS = {"movie", "movies", "film", "films", "cinema", "picture", "drama", "dramas", "series", "video", "videos",
               "مووی", "موویز", "مووىز", "فلم", "فلمیں", "فلمز", "فیلم", "ڈرامہ", "ڈرامے", "ویڈیو", "سیریز",
               "full", "hd", "download", "ڈاؤن", "لوڈ"}
NEW_WORDS = {"latest", "new", "newest", "recent", "lates", "letest", "لیٹسٹ", "نیو", "نئی", "نیا", "نئے", "تازہ"}


def understand(q: str, src: str) -> tuple[str, str, bool, bool]:
    """Turns "latest movie" into (title words, source, newest-first)."""
    words = q.split()
    low = [w.lower().strip(".,!?") for w in words]
    movie = any(w in MOVIE_WORDS - {"full", "hd", "download", "ڈاؤن", "لوڈ"} for w in low)
    newest = any(w in NEW_WORDS for w in low)
    rest = " ".join(w for w, l in zip(words, low) if l not in MOVIE_WORDS and l not in NEW_WORDS)
    if movie and src == "archive":
        src = "archive_movies"
    return rest, src, newest, movie


def search_archive(q: str, mediatype: str | None, rows: int = 30, newest: bool = False) -> list[dict]:
    if not q:  # only "latest movie": full films, newest first
        q, newest = "collection:feature_films" if mediatype == "movies" else "*", True
    query = f"({q}) AND NOT mediatype:collection AND NOT mediatype:account"
    if mediatype:
        query += f" AND mediatype:{mediatype}"
    params = [("q", query), ("rows", str(rows)), ("page", "1"), ("output", "json")]  # best match first
    if newest:
        params += [("sort[]", "year desc"), ("sort[]", "addeddate desc")]
    params += [("fl[]", f) for f in ("identifier", "title", "mediatype", "downloads", "item_size", "year", "creator")]
    data = _json("https://archive.org/advancedsearch.php?" + urllib.parse.urlencode(params))
    out = []
    for d in data.get("response", {}).get("docs", []):
        ident = d.get("identifier")
        if not ident or not re.fullmatch(r"[A-Za-z0-9._-]{1,120}", ident):
            continue
        title = d.get("title") or ident
        if isinstance(title, list):
            title = title[0]
        creator = d.get("creator")
        if isinstance(creator, list):
            creator = creator[0]
        mt = d.get("mediatype") or ""
        out.append({
            "source": "Internet Archive", "src": "archive", "id": ident, "title": str(title)[:200],
            "kind": mt, "icon": KIND_ICON.get(mt, "📄"), "year": str(d.get("year") or "")[:4],
            "by": str(creator or "")[:80], "size": human(d.get("item_size")), "bytes": d.get("item_size") or 0,
            "popular": d.get("downloads") or 0, "page": f"https://archive.org/details/{ident}",
            "files": True, "engine": True,
        })
    return out


def title_matches(q: str, title: str) -> bool:
    """At least half of the searched words must be in the name (Commons also matches text inside PDFs)."""
    words = [w for w in re.findall(r"\w+", q.lower()) if len(w) > 2]
    t = title.lower()
    return not words or sum(w in t for w in words) * 2 >= len(words)


def search_commons(q: str, rows: int = 30, media_only: bool = False) -> list[dict]:
    params = {"action": "query", "format": "json", "generator": "search", "gsrnamespace": "6",
              "gsrsearch": q, "gsrlimit": str(rows * 2), "prop": "imageinfo", "iiprop": "url|size|mime"}
    data = _json("https://commons.wikimedia.org/w/api.php?" + urllib.parse.urlencode(params))
    pages = sorted(data.get("query", {}).get("pages", {}).values(), key=lambda p: p.get("index", 0))
    out = []
    for p in pages:
        info = (p.get("imageinfo") or [{}])[0]
        url = info.get("url", "")
        if not allowed_direct(url):
            continue
        mime = info.get("mime", "")
        kind = "video" if mime.startswith("video") else "audio" if mime.startswith("audio") else "image" if mime.startswith("image") else "data"
        title = p.get("title", "").removeprefix("File:")
        if not title_matches(q, title) or (media_only and kind not in ("video", "audio")):
            continue
        out.append({
            "source": "Wikimedia Commons", "src": "commons", "id": url, "title": title[:200], "kind": kind,
            "icon": KIND_ICON.get(kind, "📄"), "year": "", "by": "", "size": human(info.get("size")),
            "bytes": info.get("size") or 0, "popular": 0,
            "page": "https://commons.wikimedia.org/wiki/" + urllib.parse.quote(p.get("title", "")),
            "url": url, "files": False, "engine": False,
        })
    return out[:rows]


def search(q: str, src: str) -> tuple[list[dict], list[str]]:
    """Returns (results, problems). Problems name the sources that did not answer."""
    q = " ".join(q.split())[:200]
    if not q:
        return [], []
    full = q
    q, src, newest, movie = understand(q, src)
    jobs = {}
    if src == "all":
        if q:
            jobs["YouTube"] = lambda: search_youtube(q, 20, newest)
        jobs["Internet Archive"] = lambda: search_archive(q, "movies" if movie else None, 25, newest)
        if q and not movie:
            jobs["Wikimedia Commons"] = lambda: search_commons(q, 15, media_only=True)
    elif src == "youtube":
        jobs = {"YouTube": lambda: search_youtube(q or full, 40, newest)}
    elif src in _ARCHIVE_TYPES:
        jobs = {"Internet Archive": lambda: search_archive(q, _ARCHIVE_TYPES[src], 40, newest)}
    elif src == "commons":
        jobs = {"Wikimedia Commons": lambda: search_commons(q, 40)}
    results, problems = [], []
    with ThreadPoolExecutor(max_workers=4) as ex:
        futs = {name: ex.submit(fn) for name, fn in jobs.items()}
        for name, f in futs.items():
            try:
                results.extend(f.result(timeout=TIMEOUT * 2 + 5))
            except Exception as e:  # noqa: BLE001 - one source failing must not break the others
                problems.append(f"{name}: {type(e).__name__}")
    return results, problems


_SKIP_FORMATS = {"Metadata", "Item Tile", "Archive BitTorrent", "JSON", "Thumbnail", "Columbia Peaks",
                 "Spectrogram", "PNG Thumbnail", "Item Image"}


def archive_files(ident: str) -> list[dict]:
    if not re.fullmatch(r"[A-Za-z0-9._-]{1,120}", ident):
        raise ValueError("bad id")
    data = _json(f"https://archive.org/metadata/{ident}")
    out = []
    for f in data.get("files", []):
        name, fmt = f.get("name", ""), f.get("format", "")
        if not name or fmt in _SKIP_FORMATS or name.endswith(("_meta.xml", "_files.xml", "_meta.sqlite", ".torrent", "_reviews.xml")) \
                or "__ia_thumb" in name or name.startswith("history/"):
            continue
        out.append({"name": name, "format": fmt, "size": human(f.get("size")), "bytes": int(f.get("size") or 0),
                    "original": f.get("source") == "original",
                    "url": f"https://archive.org/download/{ident}/" + urllib.parse.quote(name)})
    out.sort(key=lambda f: (not f["original"], -f["bytes"]))
    return out[:300]


# ------------------------------------------------------------------ moving finished files

def unique(dest_dir: Path, name: str) -> Path:
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", name).strip(" .") or "file"
    dest = dest_dir / name
    stem, suf = dest.stem, dest.suffix
    n = 1
    while dest.exists():
        dest = dest_dir / f"{stem} ({n}){suf}"
        n += 1
    return dest


_IA_JUNK = ("_meta.xml", "_files.xml", "_meta.sqlite", "_reviews.xml", ".torrent", "__ia_thumb.jpg")


def move_out(work: Path, out_dir: Path) -> list[str]:
    names = []
    for p in sorted(work.rglob("*")):
        if not p.is_file() or p.name.endswith(_IA_JUNK) or p.name.endswith(".parts") or p.name.startswith(".~"):
            continue
        dest = unique(out_dir, p.name)
        shutil.move(str(p), dest)
        names.append(dest.name)
    return names


# ------------------------------------------------------------------ direct download (https)

def run_direct(url: str, name: str, work: Path, out_dir: Path, update, cancelled):
    """Download one file over https into work/, then move it to out_dir."""
    try:
        if not allowed_direct(url):
            raise ValueError("This address is not allowed")
        work.mkdir(parents=True, exist_ok=True)
        req = urllib.request.Request(url, headers={"User-Agent": UA})
        with urllib.request.urlopen(req, timeout=TIMEOUT) as r:  # noqa: S310 - allowed_direct checked
            if not allowed_direct(r.geturl()):
                raise ValueError("Redirected to a site that is not allowed")
            total = int(r.headers.get("Content-Length") or 0)
            part = work / (Path(name).name or "file")
            done, t0, last = 0, time.time(), 0.0
            with open(part, "wb") as f:
                while True:
                    if cancelled():
                        raise InterruptedError
                    chunk = r.read(256 * 1024)
                    if not chunk:
                        break
                    f.write(chunk)
                    done += len(chunk)
                    now = time.time()
                    if now - last > 0.7:
                        last = now
                        speed = done / max(now - t0, 0.1)
                        update(status="downloading", percent=round(done * 100 / total, 1) if total else None,
                               speed=human(speed) + "/s", detail=f"{human(done)} of {human(total)}" if total else human(done))
        update(status="processing", percent=100)
        update(status="done", percent=100, filenames=move_out(work, out_dir), speed="", detail="")
    except InterruptedError:
        update(status="error", error="Cancelled")
    except Exception as e:  # noqa: BLE001
        update(status="error", error=str(e)[:300] or type(e).__name__)
    finally:
        shutil.rmtree(work, ignore_errors=True)


# ------------------------------------------------------------------ SK engine (peer-to-peer, libtorrent)

class Engine:
    """One libtorrent session for the whole app. Finished downloads stop sharing and leave the session."""

    def __init__(self):
        import libtorrent as lt  # noqa: PLC0415 - optional
        self.lt = lt
        self.ses = lt.session({
            "user_agent": "SK Downloader",
            "listen_interfaces": "0.0.0.0:0,[::]:0",  # a random port (no fixed port to block or track)
            "enable_dht": True, "enable_lsd": True, "enable_upnp": False, "enable_natpmp": False,
            "in_enc_policy": 1, "out_enc_policy": 1, "allowed_enc_level": 3,  # prefer encrypted connections
            "anonymous_mode": False,
            "alert_mask": 0,
        })
        self.handles = {}
        self.lock = threading.Lock()

    def add(self, job_id: str, work: Path, magnet: str | None = None, data: bytes | None = None):
        lt = self.lt
        work.mkdir(parents=True, exist_ok=True)
        if magnet:
            atp = lt.parse_magnet_uri(magnet)
        else:
            atp = lt.add_torrent_params()
            atp.ti = lt.torrent_info(lt.bdecode(data))
        atp.save_path = str(work)
        h = self.ses.add_torrent(atp)
        with self.lock:
            self.handles[job_id] = h
        return h

    def remove(self, job_id: str, delete=False):
        with self.lock:
            h = self.handles.pop(job_id, None)
        if h is not None:
            try:
                self.ses.remove_torrent(h, self.lt.session.delete_files if delete else 0)
            except Exception:  # noqa: BLE001
                pass

    def handle(self, job_id: str):
        with self.lock:
            return self.handles.get(job_id)


_engine = None
_engine_err = None
_engine_lock = threading.Lock()


def engine() -> Engine | None:
    global _engine, _engine_err
    with _engine_lock:
        if _engine is None and _engine_err is None:
            try:
                _engine = Engine()
            except Exception as e:  # noqa: BLE001 - libtorrent missing: direct downloads still work
                _engine_err = f"{type(e).__name__}: {e}"
        return _engine


def engine_available() -> bool:
    return engine() is not None


_STATES = {0: "checking", 1: "checking", 2: "getting details", 3: "downloading", 4: "finished", 5: "finished",
           6: "checking", 7: "checking"}


def run_engine(job_id: str, work: Path, out_dir: Path, update, cancelled, magnet=None, data=None, torrent_url=None):
    eng = engine()
    if eng is None:
        update(status="error", error="The SK engine is not available on this computer")
        return
    try:
        if torrent_url:
            if not allowed_direct(torrent_url):
                raise ValueError("This address is not allowed")
            data = _get(torrent_url, MAX_TORRENT_FILE)
        h = eng.add(job_id, work, magnet=magnet, data=data)
        update(status="downloading", percent=0, speed="", detail="Finding people who share it…")
        quiet_since = time.time()
        while True:
            if cancelled():
                eng.remove(job_id, delete=True)
                update(status="error", error="Cancelled")
                return
            s = h.status()
            name = s.name or ""
            paused = bool(s.flags & eng.lt.torrent_flags.paused) if hasattr(eng.lt, "torrent_flags") else s.paused
            state = _STATES.get(int(s.state), "downloading")
            if s.has_metadata and (s.is_seeding or s.is_finished or int(s.state) in (4, 5)) and s.progress >= 0.999:
                break
            if s.download_rate > 0 or s.num_peers > 0:
                quiet_since = time.time()
            detail = f"{human(s.total_wanted_done)} of {human(s.total_wanted)} · {s.num_peers} people" if s.has_metadata \
                else f"Getting details… {s.num_peers} people"
            if not s.has_metadata and time.time() - quiet_since > 120:
                detail = "Nobody is sharing this right now — it may start later. Keep it open or cancel."
            update(status="paused" if paused else "downloading", title=(name or None) if not torrent_url else None, percent=round(s.progress * 100, 1),
                   speed=human(s.download_rate) + "/s" if s.download_rate else "", detail=detail, state=state)
            time.sleep(1)
        # finished: stop sharing, leave the session, move the files to "My videos"
        update(status="processing", percent=100, speed="", detail="Moving files…")
        eng.remove(job_id)
        time.sleep(0.5)
        files = move_out(work, out_dir)
        if not files:
            raise RuntimeError("Finished, but no file was found")
        update(status="done", percent=100, filenames=files, detail="")
    except Exception as e:  # noqa: BLE001
        eng.remove(job_id, delete=True)
        update(status="error", error=str(e)[:300] or type(e).__name__)
    finally:
        shutil.rmtree(work, ignore_errors=True)


def pause(job_id: str, on: bool) -> bool:
    eng = engine()
    h = eng.handle(job_id) if eng else None
    if h is None:
        return False
    if on:
        h.unset_flags(eng.lt.torrent_flags.auto_managed)
        h.pause()
    else:
        h.resume()
    return True


MAGNET_RE = re.compile(r"^magnet:\?(?=.*xt=urn:(btih|btmh):)[^\s<>\"']{20,4000}$", re.I)


def valid_magnet(m: str) -> bool:
    return bool(MAGNET_RE.match(m.strip()))


def selftest() -> dict:
    """Quick check used by CI: engine loads and can parse a magnet."""
    out = {"engine": engine_available(), "engine_error": _engine_err}
    if out["engine"]:
        atp = engine().lt.parse_magnet_uri("magnet:?xt=urn:btih:" + "a" * 40 + "&dn=test")
        out["magnet_ok"] = bool(atp)
    return out


if __name__ == "__main__":  # python finder.py "query" [source]
    import sys
    print(json.dumps(selftest()))
    if len(sys.argv) > 1:
        res, prob = search(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else "all")
        print(len(res), "results", prob)
        for r in res[:5]:
            print(" ", r["source"], "|", r["title"][:60], "|", r["size"])
        ia = next((r for r in res if r["src"] == "archive"), None)
        if ia:
            fl = archive_files(ia["id"])
            print("files of", ia["id"], len(fl), [f["name"] for f in fl[:3]])
        if prob:
            sys.exit(1)
