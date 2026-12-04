"""SK Video Downloader - a private, login-protected video downloader.

Downloads videos and audio from YouTube, Facebook, TikTok, Instagram and 1000+ other sites using yt-dlp.
Runs on Windows, Mac, Linux, Android (Termux) or a cloud server; open it from any
phone or computer browser and install it to the home screen.
"""
import base64
import hashlib
import json
import os
import re
import secrets
import shutil
import socket
import sys
import sqlite3
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from functools import wraps
from pathlib import Path
from urllib.parse import urlparse

from flask import (Flask, abort, flash, g, jsonify, redirect, render_template,
                   request, send_from_directory, session, url_for)
from werkzeug.middleware.proxy_fix import ProxyFix
from werkzeug.security import check_password_hash, generate_password_hash

import yt_dlp

import finder

BASE_DIR = Path(__file__).resolve().parent
# inside the Windows .exe (PyInstaller) templates/static are unpacked to sys._MEIPASS
RES_DIR = Path(getattr(sys, "_MEIPASS", BASE_DIR))
FFMPEG_LOCATION = os.environ.get("FFMPEG_LOCATION")  # folder with ffmpeg(.exe), set by the Windows app
DATA_DIR = Path(os.environ.get("DATA_DIR", BASE_DIR / "data")).resolve()
DOWNLOAD_DIR = Path(os.environ.get("DOWNLOAD_DIR", BASE_DIR / "downloads")).resolve()
DB_PATH = DATA_DIR / "users.db"
SECRET_FILE = DATA_DIR / "secret.key"

DATA_DIR.mkdir(parents=True, exist_ok=True)
DOWNLOAD_DIR.mkdir(parents=True, exist_ok=True)


QUALITY_FORMATS = {
    "best": "bv*+ba/b",
    "2160": "bv*[height<=2160]+ba/b[height<=2160]/b",
    "1440": "bv*[height<=1440]+ba/b[height<=1440]/b",
    "1080": "bv*[height<=1080]+ba/b[height<=1080]/b",
    "720": "bv*[height<=720]+ba/b[height<=720]/b",
    "480": "bv*[height<=480]+ba/b[height<=480]/b",
    "360": "bv*[height<=360]+ba/b[height<=360]/b",
}

# What to download: video only, audio only, or both (video file + separate audio file).
MODES = {"video", "audio", "both"}
VIDEO_CONTAINERS = {"mp4", "mkv", "webm", "mov", "avi", "flv"}
# Audio formats -> yt-dlp/ffmpeg codec name. "original" keeps the source audio (no re-encode).
AUDIO_FORMATS = {
    "mp3": "mp3", "m4a": "m4a", "aac": "aac", "opus": "opus",
    "ogg": "vorbis", "wav": "wav", "flac": "flac", "alac": "alac", "original": "best",
}
AUDIO_BITRATES = {"320", "256", "192", "128", "96", "64"}

MAX_LOGIN_ATTEMPTS = 5
LOCKOUT_SECONDS = 15 * 60
MIN_PASSWORD_LEN = 8
# You stay logged in until you press Logout. Browsers keep a cookie at most ~400
# days; every visit renews it, so in practice it never expires while you use it.
LOGIN_COOKIE_DAYS = 400

GOOGLE_AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token"


def load_secret_key() -> bytes:
    if SECRET_FILE.exists():
        return SECRET_FILE.read_bytes()
    key = secrets.token_bytes(32)
    SECRET_FILE.write_bytes(key)
    try:
        os.chmod(SECRET_FILE, 0o600)
    except OSError:
        pass
    return key


app = Flask(__name__, template_folder=str(RES_DIR / "templates"), static_folder=str(RES_DIR / "static"))
app.config.update(
    SECRET_KEY=load_secret_key(),
    SESSION_COOKIE_NAME="skvd",
    SESSION_COOKIE_HTTPONLY=True,
    # Lax (not Strict) so the cookie survives the redirect back from Google login.
    SESSION_COOKIE_SAMESITE="Lax",
    SESSION_COOKIE_SECURE=os.environ.get("HTTPS", "0") == "1",
    PERMANENT_SESSION_LIFETIME=60 * 60 * 24 * LOGIN_COOKIE_DAYS,
    SESSION_REFRESH_EACH_REQUEST=True,
    MAX_CONTENT_LENGTH=64 * 1024,
)
if os.environ.get("TRUST_PROXY", "0") == "1":  # behind Render / Railway / nginx
    app.wsgi_app = ProxyFix(app.wsgi_app, x_for=1, x_proto=1, x_host=1)

# ---------------------------------------------------------------- database

def db():
    if "db" not in g:
        g.db = sqlite3.connect(DB_PATH)
        g.db.row_factory = sqlite3.Row
    return g.db


@app.teardown_appcontext
def close_db(_exc):
    conn = g.pop("db", None)
    if conn is not None:
        conn.close()


def init_db():
    with sqlite3.connect(DB_PATH) as conn:
        conn.execute(
            "CREATE TABLE IF NOT EXISTS users ("
            " id INTEGER PRIMARY KEY AUTOINCREMENT,"
            " username TEXT UNIQUE NOT NULL,"
            " password_hash TEXT NOT NULL,"
            " created_at INTEGER NOT NULL)"
        )
        cols = {r[1] for r in conn.execute("PRAGMA table_info(users)")}
        if "email" not in cols:
            conn.execute("ALTER TABLE users ADD COLUMN email TEXT")
        if "google_sub" not in cols:
            conn.execute("ALTER TABLE users ADD COLUMN google_sub TEXT")
        if "is_admin" not in cols:
            conn.execute("ALTER TABLE users ADD COLUMN is_admin INTEGER NOT NULL DEFAULT 0")
            conn.execute("UPDATE users SET is_admin = 1 WHERE id = (SELECT MIN(id) FROM users)")
        conn.execute(
            "CREATE TABLE IF NOT EXISTS logins ("
            " token_hash TEXT PRIMARY KEY,"
            " user_id INTEGER NOT NULL,"
            " device TEXT,"
            " created_at INTEGER NOT NULL,"
            " last_seen INTEGER NOT NULL)"
        )
        conn.execute("CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value TEXT)")
        # files from older versions (before per-user folders) belong to the first user
        first = conn.execute("SELECT MIN(id) FROM users").fetchone()[0]
        if first:
            dest = DOWNLOAD_DIR / f"user_{first}"
            for p in DOWNLOAD_DIR.iterdir():
                if p.is_file():
                    dest.mkdir(exist_ok=True)
                    p.replace(dest / p.name)


def user_count() -> int:
    return db().execute("SELECT COUNT(*) FROM users").fetchone()[0]


def get_setting(key: str, default: str = "") -> str:
    row = db().execute("SELECT value FROM settings WHERE key = ?", (key,)).fetchone()
    return row["value"] if row else default


def set_setting(key: str, value: str):
    db().execute("INSERT INTO settings (key, value) VALUES (?, ?) "
                 "ON CONFLICT(key) DO UPDATE SET value = excluded.value", (key, value))
    db().commit()


def google_config():
    cid = os.environ.get("GOOGLE_CLIENT_ID") or get_setting("google_client_id")
    secret = os.environ.get("GOOGLE_CLIENT_SECRET") or get_setting("google_client_secret")
    return (cid, secret) if cid and secret else (None, None)


def signups_open() -> bool:
    return get_setting("allow_signup", "0") == "1"


def user_dir(uid: int) -> Path:
    d = DOWNLOAD_DIR / f"user_{int(uid)}"
    d.mkdir(exist_ok=True)
    return d


# ---------------------------------------------------------------- security

_failed = {}  # key -> [count, first_fail_time]
_failed_lock = threading.Lock()


def _lock_key(username: str) -> str:
    return f"{request.remote_addr}|{username.lower()}"


def is_locked(username: str) -> int:
    """Return seconds remaining in lockout, or 0."""
    with _failed_lock:
        entry = _failed.get(_lock_key(username))
        if not entry:
            return 0
        count, since = entry
        if time.time() - since > LOCKOUT_SECONDS:
            _failed.pop(_lock_key(username), None)
            return 0
        if count >= MAX_LOGIN_ATTEMPTS:
            return int(LOCKOUT_SECONDS - (time.time() - since))
        return 0


def record_failure(username: str):
    with _failed_lock:
        key = _lock_key(username)
        count, since = _failed.get(key, [0, time.time()])
        _failed[key] = [count + 1, since]


def clear_failures(username: str):
    with _failed_lock:
        _failed.pop(_lock_key(username), None)


def csrf_token() -> str:
    if "csrf" not in session:
        session["csrf"] = secrets.token_urlsafe(32)
    return session["csrf"]


app.jinja_env.globals["csrf_token"] = csrf_token


@app.context_processor
def template_globals():
    return {"google_enabled": google_config()[0] is not None,
            "current_user": getattr(g, "user", None)}


@app.before_request
def local_only_guard():
    """Windows app: other devices are refused until 'Allow my phone' is switched on."""
    if app.config.get("LOCAL_ONLY") and request.remote_addr not in ("127.0.0.1", "::1"):
        return ("Phone access is switched off. Tick “Allow my phone” in the SK Downloader window "
                "on your computer.", 403)


@app.before_request
def check_csrf():
    if request.method == "POST" and request.path != "/api/local/download":
        sent = request.form.get("csrf") or request.headers.get("X-CSRF-Token", "")
        if not sent or not secrets.compare_digest(sent, session.get("csrf", "")):
            abort(400, "Invalid security token. Please reload the page.")


@app.after_request
def security_headers(resp):
    resp.headers["X-Content-Type-Options"] = "nosniff"
    resp.headers["X-Frame-Options"] = "DENY"
    resp.headers["Referrer-Policy"] = "no-referrer"
    resp.headers["Content-Security-Policy"] = (
        "default-src 'self'; style-src 'self' 'unsafe-inline'; "
        "script-src 'self'; img-src 'self' data: blob:; media-src 'self' blob:; frame-ancestors 'none'; "
        "form-action 'self' https://accounts.google.com"
    )
    return resp


def _hash_token(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


def start_login(user_row):
    """Log the user in on this device until they press Logout."""
    token = secrets.token_urlsafe(32)
    now = int(time.time())
    device = (request.headers.get("User-Agent") or "")[:200]
    db().execute("INSERT INTO logins (token_hash, user_id, device, created_at, last_seen) "
                 "VALUES (?,?,?,?,?)", (_hash_token(token), user_row["id"], device, now, now))
    db().commit()
    session.clear()  # prevent session fixation
    session.permanent = True
    session["login"] = token
    session["user_id"] = user_row["id"]
    session["username"] = user_row["username"]


def current_user():
    token = session.get("login")
    if not token:
        return None
    row = db().execute(
        "SELECT u.*, l.last_seen FROM logins l JOIN users u ON u.id = l.user_id "
        "WHERE l.token_hash = ?", (_hash_token(token),)).fetchone()
    if row is None:  # logged out elsewhere / revoked
        session.clear()
        return None
    if time.time() - row["last_seen"] > 3600:
        db().execute("UPDATE logins SET last_seen = ? WHERE token_hash = ?",
                     (int(time.time()), _hash_token(token)))
        db().commit()
    return row


def login_required(view):
    @wraps(view)
    def wrapped(*args, **kwargs):
        g.user = current_user()
        if g.user is None:
            if request.path.startswith("/api/"):
                return jsonify(error="Not logged in"), 401
            return redirect(url_for("login"))
        session["user_id"] = g.user["id"]
        session["username"] = g.user["username"]
        return view(*args, **kwargs)
    return wrapped


def admin_required(view):
    @wraps(view)
    @login_required
    def wrapped(*args, **kwargs):
        if not g.user["is_admin"]:
            abort(403)
        return view(*args, **kwargs)
    return wrapped


def is_allowed_url(url: str) -> bool:
    try:
        parsed = urlparse(url.strip())
    except ValueError:
        return False
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        return False
    host = parsed.hostname.lower().rstrip(".")
    # Any public website yt-dlp supports, but never this computer or the home/office network.
    if host == "localhost" or host.endswith((".local", ".localhost", ".internal", ".lan", ".home")):
        return False
    try:
        infos = socket.getaddrinfo(host, None)
    except (socket.gaierror, UnicodeError):
        return True  # yt-dlp will report that the site cannot be reached
    import ipaddress
    for info in infos:
        ip = ipaddress.ip_address(info[4][0].split("%")[0])
        if not ip.is_global:
            return False
    return True


def valid_password(pw: str) -> str | None:
    if len(pw) < MIN_PASSWORD_LEN:
        return f"Password must be at least {MIN_PASSWORD_LEN} characters."
    if not re.search(r"[A-Za-z]", pw) or not re.search(r"\d", pw):
        return "Password must contain letters and numbers."
    return None


def valid_username(name: str) -> str | None:
    if not re.fullmatch(r"[A-Za-z0-9_.-]{3,32}", name):
        return "Username: 3-32 letters/numbers (_ . - allowed)."
    if db().execute("SELECT 1 FROM users WHERE username = ? COLLATE NOCASE", (name,)).fetchone():
        return "This username is already taken."
    return None


def password_ok(row, pw: str) -> bool:
    # Google-only accounts have no password (empty hash) and can't log in with one.
    return bool(row and row["password_hash"]) and check_password_hash(row["password_hash"], pw)


def create_user(username: str, password: str | None, email: str | None = None,
                google_sub: str | None = None):
    is_admin = 1 if user_count() == 0 else 0
    cur = db().execute(
        "INSERT INTO users (username, password_hash, created_at, email, google_sub, is_admin) "
        "VALUES (?,?,?,?,?,?)",
        (username, generate_password_hash(password) if password else "", int(time.time()),
         email.lower() if email else None, google_sub, is_admin))
    db().commit()
    return db().execute("SELECT * FROM users WHERE id = ?", (cur.lastrowid,)).fetchone()


# ---------------------------------------------------------------- auth pages

@app.route("/setup", methods=["GET", "POST"])
def setup():
    """First run: create the owner (admin) account."""
    if user_count() > 0:
        return redirect(url_for("login"))
    return _signup_form(first=True)


@app.route("/signup", methods=["GET", "POST"])
def signup():
    if user_count() == 0:
        return redirect(url_for("setup"))
    if not signups_open():
        flash("New sign-ups are closed. Ask the owner to create your account.", "error")
        return redirect(url_for("login"))
    return _signup_form(first=False)


def _signup_form(first: bool):
    if request.method == "POST":
        username = request.form.get("username", "").strip()
        pw = request.form.get("password", "")
        pw2 = request.form.get("password2", "")
        err = valid_username(username) or ("Passwords do not match." if pw != pw2 else None) \
            or valid_password(pw)
        if err:
            flash(err, "error")
        else:
            start_login(create_user(username, pw))
            return redirect(url_for("index"))
    return render_template("signup.html", first=first)


@app.route("/login", methods=["GET", "POST"])
def login():
    if user_count() == 0:
        return redirect(url_for("setup"))
    if current_user():
        return redirect(url_for("index"))
    if request.method == "POST":
        username = request.form.get("username", "").strip()
        pw = request.form.get("password", "")
        remaining = is_locked(username)
        if remaining:
            flash(f"Too many wrong attempts. Try again in {remaining // 60 + 1} minutes.", "error")
            return render_template("login.html", signups=signups_open()), 429
        row = db().execute("SELECT * FROM users WHERE username = ? COLLATE NOCASE",
                           (username,)).fetchone()
        if password_ok(row, pw):
            clear_failures(username)
            start_login(row)
            return redirect(url_for("index"))
        record_failure(username)
        time.sleep(1)  # slow down guessing
        flash("Wrong username or password.", "error")
    return render_template("login.html", signups=signups_open())


@app.route("/logout", methods=["POST"])
def logout():
    token = session.get("login")
    if token:
        db().execute("DELETE FROM logins WHERE token_hash = ?", (_hash_token(token),))
        db().commit()
    session.clear()
    return redirect(url_for("login"))


@app.route("/account", methods=["GET", "POST"])
@login_required
def account():
    """Change/set password, connect Gmail, log out other devices."""
    u = g.user
    if request.method == "POST":
        action = request.form.get("action")
        if action == "password":
            old = request.form.get("old", "")
            new = request.form.get("new", "")
            new2 = request.form.get("new2", "")
            if u["password_hash"] and not password_ok(u, old):
                flash("Current password is wrong.", "error")
            elif new != new2:
                flash("New passwords do not match.", "error")
            elif (err := valid_password(new)):
                flash(err, "error")
            else:
                db().execute("UPDATE users SET password_hash = ? WHERE id = ?",
                             (generate_password_hash(new), u["id"]))
                # a new password logs out every other device
                db().execute("DELETE FROM logins WHERE user_id = ? AND token_hash != ?",
                             (u["id"], _hash_token(session["login"])))
                db().commit()
                flash("Password saved. Other devices were logged out.", "ok")
        elif action == "logout_others":
            db().execute("DELETE FROM logins WHERE user_id = ? AND token_hash != ?",
                         (u["id"], _hash_token(session["login"])))
            db().commit()
            flash("All other devices were logged out.", "ok")
        elif action == "unlink_google":
            if not u["password_hash"]:
                flash("Set a password first, otherwise you could not log in anymore.", "error")
            else:
                db().execute("UPDATE users SET google_sub = NULL, email = NULL WHERE id = ?",
                             (u["id"],))
                db().commit()
                flash("Gmail disconnected.", "ok")
        return redirect(url_for("account"))
    devices = db().execute("SELECT device, created_at, last_seen FROM logins WHERE user_id = ? "
                           "ORDER BY last_seen DESC", (u["id"],)).fetchall()
    return render_template("account.html", user=u, devices=devices)


# ---------------------------------------------------------------- Google (Gmail) login

def _redirect_uri() -> str:
    public = os.environ.get("PUBLIC_URL") or get_setting("public_url")
    if public:
        return public.rstrip("/") + "/auth/google/callback"
    return url_for("google_callback", _external=True)


@app.route("/auth/google")
def google_start():
    cid, _ = google_config()
    if not cid:
        flash("Gmail login is not set up yet (owner: Settings page).", "error")
        return redirect(url_for("login"))
    mode = "link" if request.args.get("link") and current_user() else "login"
    verifier = secrets.token_urlsafe(48)
    state, nonce = secrets.token_urlsafe(24), secrets.token_urlsafe(24)
    session["g_oauth"] = {"state": state, "nonce": nonce, "verifier": verifier,
                          "mode": mode, "t": time.time()}
    challenge = base64.urlsafe_b64encode(
        hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    params = {
        "client_id": cid, "redirect_uri": _redirect_uri(), "response_type": "code",
        "scope": "openid email profile", "state": state, "nonce": nonce,
        "code_challenge": challenge, "code_challenge_method": "S256",
        "prompt": "select_account",
    }
    return redirect(GOOGLE_AUTH_URL + "?" + urllib.parse.urlencode(params))


def _google_identity(code: str, flow: dict) -> dict:
    """Exchange the code with Google (directly, over HTTPS) and return the ID-token claims."""
    cid, secret = google_config()
    body = urllib.parse.urlencode({
        "code": code, "client_id": cid, "client_secret": secret,
        "redirect_uri": _redirect_uri(), "grant_type": "authorization_code",
        "code_verifier": flow["verifier"],
    }).encode()
    req = urllib.request.Request(GOOGLE_TOKEN_URL, data=body,
                                 headers={"Content-Type": "application/x-www-form-urlencoded"})
    with urllib.request.urlopen(req, timeout=15) as resp:
        tokens = json.load(resp)
    # The ID token came straight from Google's token endpoint over TLS, so per
    # OpenID Connect Core 3.1.3.7 its signature check may be skipped; we still
    # check issuer, audience, expiry and nonce.
    payload = tokens["id_token"].split(".")[1]
    claims = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
    if (claims.get("iss") not in ("https://accounts.google.com", "accounts.google.com")
            or claims.get("aud") != cid or claims.get("exp", 0) < time.time()
            or not secrets.compare_digest(claims.get("nonce", ""), flow["nonce"])):
        raise ValueError("Google sign-in could not be verified.")
    if not claims.get("email_verified"):
        raise ValueError("This Google account's email is not verified.")
    return claims


def _username_from_email(email: str) -> str:
    base = re.sub(r"[^A-Za-z0-9_.-]", "", email.split("@")[0])[:24] or "user"
    base = base if len(base) >= 3 else base + "_user"
    name, n = base, 1
    while db().execute("SELECT 1 FROM users WHERE username = ? COLLATE NOCASE", (name,)).fetchone():
        n += 1
        name = f"{base}{n}"
    return name


@app.route("/auth/google/callback")
def google_callback():
    flow = session.pop("g_oauth", None)
    state = request.args.get("state", "")
    if (not flow or time.time() - flow["t"] > 600
            or not secrets.compare_digest(state, flow["state"])):
        flash("Gmail login expired, please try again.", "error")
        return redirect(url_for("login"))
    if request.args.get("error") or not request.args.get("code"):
        flash("Gmail login was cancelled.", "error")
        return redirect(url_for("login"))
    try:
        claims = _google_identity(request.args["code"], flow)
    except (urllib.error.URLError, KeyError, ValueError) as exc:
        flash(f"Gmail login failed: {exc}", "error")
        return redirect(url_for("login"))
    sub, email = claims["sub"], claims["email"].lower()

    if flow["mode"] == "link":
        me = current_user()
        if not me:
            return redirect(url_for("login"))
        other = db().execute("SELECT id FROM users WHERE google_sub = ? AND id != ?",
                             (sub, me["id"])).fetchone()
        if other:
            flash("This Gmail is already connected to another account.", "error")
        else:
            db().execute("UPDATE users SET google_sub = ?, email = ? WHERE id = ?",
                         (sub, email, me["id"]))
            db().commit()
            flash(f"Gmail {email} connected. You can now log in with Google.", "ok")
        return redirect(url_for("account"))

    row = db().execute("SELECT * FROM users WHERE google_sub = ?", (sub,)).fetchone()
    if row is None:
        # an account the owner pre-approved for this Gmail address
        row = db().execute("SELECT * FROM users WHERE email = ? AND google_sub IS NULL",
                           (email,)).fetchone()
        if row:
            db().execute("UPDATE users SET google_sub = ? WHERE id = ?", (sub, row["id"]))
            db().commit()
    if row is None:
        if user_count() == 0 or signups_open():
            row = create_user(_username_from_email(email), None, email, sub)
        else:
            flash(f"{email} has no account here. Ask the owner to add it.", "error")
            return redirect(url_for("login"))
    start_login(row)
    return redirect(url_for("index"))


# ---------------------------------------------------------------- owner settings

@app.route("/admin", methods=["GET", "POST"])
@admin_required
def admin():
    if request.method == "POST":
        action = request.form.get("action")
        if action == "settings":
            set_setting("allow_signup", "1" if request.form.get("allow_signup") else "0")
            set_setting("public_url", request.form.get("public_url", "").strip().rstrip("/"))
            set_setting("google_client_id", request.form.get("google_client_id", "").strip())
            secret = request.form.get("google_client_secret", "").strip()
            if secret:  # empty = keep the saved one
                set_setting("google_client_secret", secret)
            if request.form.get("clear_google"):
                set_setting("google_client_id", "")
                set_setting("google_client_secret", "")
            flash("Settings saved.", "ok")
        elif action == "add_user":
            username = request.form.get("username", "").strip()
            pw = request.form.get("password", "")
            email = request.form.get("email", "").strip().lower()
            err = valid_username(username)
            if not err and not pw and not email:
                err = "Give a password, a Gmail address, or both."
            if not err and pw:
                err = valid_password(pw)
            if not err and email and not re.fullmatch(r"[^@\s]+@[^@\s]+\.[^@\s]+", email):
                err = "Invalid email address."
            if not err and email and db().execute(
                    "SELECT 1 FROM users WHERE email = ?", (email,)).fetchone():
                err = "This email already has an account."
            if err:
                flash(err, "error")
            else:
                create_user(username, pw or None, email or None)
                flash(f"User {username} created.", "ok")
        elif action == "delete_user":
            uid = int(request.form.get("user_id", "0"))
            if uid == g.user["id"]:
                flash("You cannot delete your own account.", "error")
            else:
                db().execute("DELETE FROM logins WHERE user_id = ?", (uid,))
                db().execute("DELETE FROM users WHERE id = ?", (uid,))
                db().commit()
                shutil.rmtree(DOWNLOAD_DIR / f"user_{uid}", ignore_errors=True)
                flash("User deleted.", "ok")
        return redirect(url_for("admin"))
    users = db().execute("SELECT id, username, email, google_sub, is_admin, password_hash != '' "
                         "AS has_pw FROM users ORDER BY id").fetchall()
    cid = get_setting("google_client_id")
    return render_template(
        "admin.html", users=users, allow_signup=signups_open(),
        google_client_id=cid, has_secret=bool(get_setting("google_client_secret")),
        env_google=bool(os.environ.get("GOOGLE_CLIENT_ID")),
        public_url=get_setting("public_url"), redirect_uri=_redirect_uri())


# ---------------------------------------------------------------- app install (PWA)

@app.route("/manifest.webmanifest")
def manifest():
    data = {
        "name": "SK Video Downloader", "short_name": "SK Downloader",
        "start_url": "/", "scope": "/", "display": "standalone",
        "background_color": "#0f172a", "theme_color": "#0f172a",
        "icons": [
            {"src": url_for("static", filename="icon-192.png"), "sizes": "192x192",
             "type": "image/png"},
            {"src": url_for("static", filename="icon-512.png"), "sizes": "512x512",
             "type": "image/png", "purpose": "any maskable"},
        ],
    }
    return app.response_class(json.dumps(data), mimetype="application/manifest+json")


@app.route("/sw.js")
def service_worker():
    resp = send_from_directory(RES_DIR / "static", "sw.js", mimetype="text/javascript")
    resp.headers["Cache-Control"] = "no-cache"
    return resp


# ---------------------------------------------------------------- downloads

jobs = {}  # job_id -> dict
jobs_lock = threading.Lock()


def update_job(job_id, **fields):
    with jobs_lock:
        jobs[job_id].update(fields)


def run_download(job_id: str, url: str, mode: str, quality: str,
                 container: str, afmt: str, abr: str, out_dir: Path):
    def hook(d):
        if d["status"] == "downloading":
            total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
            done = d.get("downloaded_bytes", 0)
            pct = round(done * 100 / total, 1) if total else None
            update_job(job_id, status="downloading", percent=pct,
                       speed=(d.get("_speed_str") or "").strip())
        elif d["status"] == "finished":
            produced.append(d.get("filename"))
            update_job(job_id, status="processing", percent=100)

    def pp_hook(d):
        if d["status"] == "finished":
            produced.append(d.get("info_dict", {}).get("filepath"))

    produced = []
    base = {
        "restrictfilenames": True,
        "noplaylist": True,
        "quiet": True,
        "noprogress": True,
        "no_warnings": True,
        "progress_hooks": [hook],
        "postprocessor_hooks": [pp_hook],
        "updatetime": False,  # file date = download date
        "max_filesize": 4 * 1024 ** 3,  # 4 GB safety limit
    }
    if FFMPEG_LOCATION:
        base["ffmpeg_location"] = FFMPEG_LOCATION
    name = "%(title).80s [%(id)s]"
    # each job works in its own temp folder so it never touches older downloads
    work = DOWNLOAD_DIR / ".tmp" / job_id
    work.mkdir(parents=True, exist_ok=True)

    # avi / flv cannot hold every codec: join into mkv first, then convert
    video_opts = dict(base, format=QUALITY_FORMATS[quality],
                      merge_output_format="mkv" if container in ("avi", "flv") else container,
                      outtmpl=str(work / (name + ".%(ext)s")))
    if container in ("mp4", "mov"):
        video_opts["format_sort"] = ["vcodec:h264", "acodec:aac"]  # codecs these players like
    elif container == "webm":
        video_opts["format_sort"] = ["vcodec:vp9", "acodec:opus"]
    # make sure the final file is in the chosen format; mp4/mkv can just be
    # re-packaged, mov/webm are converted when the codecs don't fit
    key = "FFmpegVideoRemuxer" if container in ("mp4", "mkv") else "FFmpegVideoConvertor"
    video_opts["postprocessors"] = [{"key": key, "preferedformat": container}]

    audio_opts = dict(base, format="ba/b", outtmpl=str(work / (name + "-audio.%(ext)s")),
                      postprocessors=[{"key": "FFmpegExtractAudio",
                                       "preferredcodec": AUDIO_FORMATS[afmt],
                                       "preferredquality": abr}])
    if afmt == "alac":  # yt-dlp drops its own "-acodec alac" and writes AAC; ask ffmpeg for ALAC
        audio_opts["postprocessor_args"] = {"extractaudio": ["-acodec", "alac"]}

    passes = {"video": [video_opts], "audio": [audio_opts], "both": [video_opts, audio_opts]}[mode]
    try:
        info = {}
        for i, opts in enumerate(passes, 1):
            if len(passes) > 1:
                update_job(job_id, step=f"{i}/{len(passes)} " + ("video" if opts is video_opts else "audio"))
            with yt_dlp.YoutubeDL(opts) as ydl:
                info = ydl.extract_info(url, download=True)
                produced.append(info.get("filepath"))
        # move finished files out of the temp folder (temporary parts get deleted)
        files = []
        for f in sorted({Path(f).resolve() for f in produced if f and Path(f).is_file()
                         and Path(f).resolve().parent == work}, key=lambda p: p.suffix):
            dest = out_dir / f.name
            n = 1
            while dest.exists():  # keep older files: "name (1).mp4"
                dest = out_dir / f"{f.stem} ({n}){f.suffix}"
                n += 1
            f.replace(dest)
            files.append(dest)
        if not files:
            raise RuntimeError("Download finished but no file was found.")
        update_job(job_id, status="done", percent=100, title=info.get("title"), step=None,
                   filenames=[p.name for p in files])
    except Exception as exc:  # noqa: BLE001 - report any failure to the UI
        msg = re.sub(r"\x1b\[[0-9;]*m", "", str(exc))
        update_job(job_id, status="error", error=msg[:300])
    finally:
        shutil.rmtree(work, ignore_errors=True)


@app.route("/")
@login_required
def index():
    return render_template("index.html")


@app.route("/api/download", methods=["POST"])
@login_required
def api_download():
    url = request.form.get("url", "").strip()
    mode = request.form.get("mode", "video")
    quality = request.form.get("quality", "best")
    container = request.form.get("container", "mp4")
    afmt = request.form.get("afmt", "mp3")
    abr = request.form.get("abr", "192")
    if (mode not in MODES or quality not in QUALITY_FORMATS or container not in VIDEO_CONTAINERS
            or afmt not in AUDIO_FORMATS or abr not in AUDIO_BITRATES):
        return jsonify(error="Invalid option"), 400
    if not is_allowed_url(url):
        return jsonify(error="Please paste a normal public video link (https://…)."), 400
    job_id = uuid.uuid4().hex
    with jobs_lock:
        jobs[job_id] = {"id": job_id, "url": url, "status": "queued", "percent": 0,
                        "owner": g.user["id"], "created": time.time()}
    threading.Thread(target=run_download, daemon=True,
                     args=(job_id, url, mode, quality, container, afmt, abr,
                           user_dir(g.user["id"]))).start()
    return jsonify(id=job_id)


@app.route("/api/jobs")
@login_required
def api_jobs():
    with jobs_lock:
        mine = [{k: v for k, v in j.items() if k != "owner"}
                for j in jobs.values() if j["owner"] == g.user["id"]]
    mine.sort(key=lambda j: j["created"], reverse=True)
    return jsonify(jobs=mine[:30])


@app.route("/api/files")
@login_required
def api_files():
    files = []
    for p in sorted(user_dir(g.user["id"]).iterdir(), key=lambda p: p.stat().st_mtime, reverse=True):
        if p.is_file() and not p.name.endswith((".part", ".ytdl")) and not p.name.startswith(".edit-"):
            kind = MEDIA_TYPES.get(p.suffix.lower(), "").split("/")[0] or ("subs" if p.suffix.lower() in (".srt", ".vtt") else "")
            files.append({"name": p.name, "size_mb": round(p.stat().st_size / 1024 ** 2, 1), "kind": kind})
    return jsonify(files=files, local=is_local_request() and os.name == "nt",
                   browser=bool(app.config.get("OPEN_BROWSER")) and is_local_request(), ffmpeg=bool(tool("ffmpeg")))


def safe_file(name: str) -> Path:
    folder = user_dir(g.user["id"])
    path = (folder / name).resolve()
    if path.parent != folder or not path.is_file():
        abort(404)
    return path


@app.route("/files/<path:name>")
@login_required
def get_file(name):
    path = safe_file(name)
    return send_from_directory(path.parent, path.name, as_attachment=True)


@app.route("/api/files/delete", methods=["POST"])
@login_required
def delete_file():
    safe_file(request.form.get("name", "")).unlink()
    return jsonify(ok=True)


# ---------------------------------------------------------------- player + editor (ffmpeg)

MEDIA_TYPES = {".mp4": "video/mp4", ".m4v": "video/mp4", ".mov": "video/quicktime", ".webm": "video/webm",
               ".mkv": "video/x-matroska", ".mp3": "audio/mpeg", ".m4a": "audio/mp4", ".aac": "audio/aac",
               ".opus": "audio/ogg", ".ogg": "audio/ogg", ".wav": "audio/wav", ".flac": "audio/flac"}
_procs = {}  # job_id -> running ffmpeg process (for Cancel)


def tool(name: str):
    """Path of ffmpeg / ffprobe (bundled with the Windows app, or installed)."""
    if FFMPEG_LOCATION:
        for cand in (Path(FFMPEG_LOCATION) / (name + ".exe"), Path(FFMPEG_LOCATION) / name):
            if cand.is_file():
                return str(cand)
    return shutil.which(name)


def _run_kwargs():
    import subprocess
    kw = {"stdin": subprocess.DEVNULL}
    if os.name == "nt":
        kw["creationflags"] = 0x08000000  # CREATE_NO_WINDOW: no black console window
    return kw


def probe(path: Path) -> dict:
    import subprocess
    exe = tool("ffprobe")
    if not exe:
        return {}
    try:
        out = subprocess.run([exe, "-v", "error", "-print_format", "json", "-show_format", "-show_streams", str(path)],
                             capture_output=True, timeout=30, **_run_kwargs()).stdout
        data = json.loads(out or b"{}")
    except (OSError, ValueError, subprocess.SubprocessError):
        return {}
    v = next((st for st in data.get("streams", []) if st.get("codec_type") == "video"
              and not st.get("disposition", {}).get("attached_pic")), None)
    a = next((st for st in data.get("streams", []) if st.get("codec_type") == "audio"), None)
    try:
        dur = float(data.get("format", {}).get("duration") or 0)
    except ValueError:
        dur = 0
    return {"duration": round(dur, 2), "width": v and v.get("width"), "height": v and v.get("height"),
            "vcodec": v and v.get("codec_name"), "acodec": a and a.get("codec_name"),
            "rotation": v and next((sd.get("rotation") for sd in v.get("side_data_list", []) if "rotation" in sd), None)}


def is_local_request() -> bool:
    return request.remote_addr in ("127.0.0.1", "::1")


@app.route("/stream/<path:name>")
@login_required
def stream_file(name):
    path = safe_file(name)
    from flask import send_file
    resp = send_file(path, mimetype=MEDIA_TYPES.get(path.suffix.lower(), "application/octet-stream"),
                     conditional=True)  # Range requests: seeking works
    resp.headers["Cache-Control"] = "no-store"
    return resp


def _srt_to_vtt(text: str) -> str:
    text = text.replace("\r\n", "\n").lstrip("\ufeff")
    text = re.sub(r"(\d\d:\d\d:\d\d),(\d\d\d)", r"\1.\2", text)
    return "WEBVTT\n\n" + text


@app.route("/api/subs/<path:name>")
@login_required
def api_subs(name):
    """Subtitle files next to a video (same name + .srt / .vtt / .en.vtt …)."""
    path = safe_file(name)
    stem = path.stem
    subs = []
    for p in sorted(path.parent.iterdir()):
        if p.is_file() and p.suffix.lower() in (".vtt", ".srt") and p.name.startswith(stem + "."):
            lang = p.name[len(stem) + 1:-len(p.suffix)] or "subtitles"
            subs.append({"name": p.name, "label": lang})
    return jsonify(subs=subs)


@app.route("/subs/<path:name>")
@login_required
def get_subs(name):
    path = safe_file(name)
    if path.suffix.lower() not in (".vtt", ".srt"):
        abort(404)
    text = path.read_text(encoding="utf-8", errors="replace")
    if path.suffix.lower() == ".srt":
        text = _srt_to_vtt(text)
    return app.response_class(text, mimetype="text/vtt")


@app.route("/api/info/<path:name>")
@login_required
def api_info(name):
    path = safe_file(name)
    info = probe(path)
    info["size_mb"] = round(path.stat().st_size / 1024 ** 2, 1)
    info["ffmpeg"] = bool(tool("ffmpeg"))
    return jsonify(info)


def _num(v, lo=0.0, hi=1e7):
    try:
        f = float(v)
    except (TypeError, ValueError):
        abort(400, "Bad number")
    if not (lo <= f <= hi) or f != f:
        abort(400, "Bad number")
    return f


EDIT_LABELS = {"trim": "✂ Cut", "audio": "🎵 Audio", "compress": "🗜 Smaller", "convert": "🔁 Convert",
               "mute": "🔇 No sound", "rotate": "↻ Rotate", "speed": "⏩ Speed"}


def build_edit(src: Path, op: str, f, info: dict):
    """-> (args before -i, output extension, name label, duration of the result, args after -i)."""
    dur = info.get("duration") or 0
    has_v = bool(info.get("vcodec"))
    x264 = ["-c:v", "libx264", "-preset", "veryfast", "-crf", "23", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "160k",
            "-movflags", "+faststart"]
    ext = src.suffix.lower()
    if op == "trim":
        start = _num(f.get("start", 0)); end = _num(f.get("end", dur or 0))
        if dur:
            end = min(end, dur)
        if end <= start:
            abort(400, "The end must be after the start.")
        pre = ["-ss", f"{start:.3f}", "-to", f"{end:.3f}"]
        if f.get("exact") == "1" and has_v:
            return pre, ".mp4", "cut", end - start, x264
        return pre, ext, "cut", end - start, ["-c", "copy", "-avoid_negative_ts", "make_zero"]
    if op == "audio":
        fmt = f.get("format", "mp3")
        codecs = {"mp3": ["-c:a", "libmp3lame"], "m4a": ["-c:a", "aac"], "opus": ["-c:a", "libopus"],
                  "wav": ["-c:a", "pcm_s16le"], "flac": ["-c:a", "flac"]}
        if fmt not in codecs:
            abort(400, "Unknown audio format")
        br = f.get("bitrate", "192")
        if br not in AUDIO_BITRATES:
            abort(400, "Bad bitrate")
        rate = [] if fmt in ("wav", "flac") else ["-b:a", br + "k"]
        return [], "." + fmt, "audio", dur, ["-vn"] + codecs[fmt] + rate
    if op == "compress":
        if not has_v:
            abort(400, "This file has no video.")
        h = f.get("height", "720")
        crf = {"small": "30", "medium": "26", "good": "23"}.get(f.get("quality", "medium"))
        if h not in ("1080", "720", "480", "360", "same") or not crf:
            abort(400, "Bad option")
        vf = [] if h == "same" else ["-vf", f"scale=-2:'min({h},ih)'"]
        return [], ".mp4", f"{h}p" if h != "same" else "smaller", dur, \
            vf + ["-c:v", "libx264", "-preset", "veryfast", "-crf", crf, "-pix_fmt", "yuv420p",
                  "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart"]
    if op == "convert":
        to = f.get("to", "mp4")
        if to == "mp4" or to == "mov":
            if info.get("vcodec") == "h264" and info.get("acodec") in ("aac", "mp3", None):
                args = ["-c", "copy", "-movflags", "+faststart"]
            else:
                args = x264
            return [], "." + to, to, dur, args
        if to == "mkv":
            return [], ".mkv", "mkv", dur, ["-c", "copy"]
        if to == "webm":
            return [], ".webm", "webm", dur, ["-c:v", "libvpx-vp9", "-b:v", "0", "-crf", "33", "-row-mt", "1",
                                                "-deadline", "realtime", "-cpu-used", "8", "-c:a", "libopus", "-b:a", "128k"]
        if to == "gif":
            return [], ".gif", "gif", dur, ["-vf", "fps=12,scale=480:-1:flags=lanczos,split[a][b];[a]palettegen[p];[b][p]paletteuse",
                                            "-an"]
        abort(400, "Unknown format")
    if op == "mute":
        if not has_v:
            abort(400, "This file has no video.")
        return [], ext, "no sound", dur, ["-an", "-c:v", "copy"]
    if op == "rotate":
        turn = {"90": "transpose=1", "180": "transpose=1,transpose=1", "270": "transpose=2", "flip": "hflip"}.get(f.get("by", "90"))
        if not turn or not has_v:
            abort(400, "Bad option")
        return [], ".mp4", "rotated", dur, ["-vf", turn] + x264
    if op == "speed":
        sp = _num(f.get("by", "2"), 0.25, 4)
        atempo, rest = [], sp
        while rest > 2:
            atempo.append("atempo=2"); rest /= 2
        while rest < 0.5:
            atempo.append("atempo=0.5"); rest /= 0.5
        atempo.append(f"atempo={rest:.4f}")
        args = (["-vf", f"setpts=PTS/{sp:.4f}"] if has_v else []) + \
               (["-af", ",".join(atempo)] if info.get("acodec") else []) + (x264 if has_v else ["-c:a", "aac"])
        return [], ".mp4" if has_v else ".m4a", f"{sp:g}x", dur / sp if dur else 0, args
    abort(400, "Unknown edit")


def run_edit(job_id: str, cmd: list, dest_tmp: Path, dest: Path, duration: float):
    import subprocess
    try:
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                                encoding="utf-8", errors="replace", **_run_kwargs())
        _procs[job_id] = proc
        err_tail = []
        threading.Thread(target=lambda: err_tail.extend(proc.stderr.read().splitlines()[-6:]), daemon=True).start()
        update_job(job_id, status="processing", percent=0)
        for line in proc.stdout:
            k, _, v = line.strip().partition("=")
            if k in ("out_time_us", "out_time_ms") and duration and v.isdigit():
                update_job(job_id, percent=min(99.0, round(int(v) / 1e6 / duration * 100, 1)))
        proc.wait()
        if jobs[job_id].get("cancelled"):
            raise RuntimeError("Cancelled")
        if proc.returncode != 0 or not dest_tmp.is_file():
            time.sleep(0.2)
            raise RuntimeError(" ".join(err_tail[-2:])[-280:] or "ffmpeg failed")
        base, n = dest, 1
        while dest.exists():  # keep older files: "name (cut) (1).mp4"
            dest = base.with_name(f"{base.stem} ({n}){base.suffix}")
            n += 1
        dest_tmp.replace(dest)
        update_job(job_id, status="done", percent=100, filenames=[dest.name])
    except Exception as exc:  # noqa: BLE001
        update_job(job_id, status="error", error=str(exc)[:300])
        try:
            dest_tmp.unlink()
        except OSError:
            pass
    finally:
        _procs.pop(job_id, None)


@app.route("/api/edit", methods=["POST"])
@login_required
def api_edit():
    exe = tool("ffmpeg")
    if not exe:
        return jsonify(error="ffmpeg is not installed on this computer."), 400
    src = safe_file(request.form.get("name", ""))
    op = request.form.get("op", "")
    if op not in EDIT_LABELS:
        return jsonify(error="Unknown edit"), 400
    info = probe(src)
    pre, ext, label, duration, args = build_edit(src, op, request.form, info)
    folder = user_dir(g.user["id"])
    dest = folder / f"{src.stem[:150]} ({label}){ext}"
    job_id = uuid.uuid4().hex
    dest_tmp = folder / f".edit-{job_id}{ext}"
    cmd = [exe, "-hide_banner", "-nostdin", "-y", "-v", "error", "-progress", "pipe:1", "-nostats",
           *pre, "-i", str(src), "-map_metadata", "0", *args, str(dest_tmp)]
    with jobs_lock:
        jobs[job_id] = {"id": job_id, "url": src.name, "title": f"{EDIT_LABELS[op]} · {src.name}",
                        "status": "queued", "percent": 0, "owner": g.user["id"], "created": time.time(), "edit": True}
    threading.Thread(target=run_edit, daemon=True, args=(job_id, cmd, dest_tmp, dest, duration)).start()
    return jsonify(id=job_id)


@app.route("/api/jobs/cancel", methods=["POST"])
@login_required
def api_cancel():
    job_id = request.form.get("id", "")
    with jobs_lock:
        j = jobs.get(job_id)
        if not j or j["owner"] != g.user["id"]:
            abort(404)
        j["cancelled"] = True
    p = _procs.get(job_id)
    if p:
        p.kill()
    return jsonify(ok=True)


# ---------------------------------------------------------------- SK Finder (free, legal sources + SK engine)

def _finder_job(title: str, kind: str) -> str:
    job_id = uuid.uuid4().hex
    with jobs_lock:
        jobs[job_id] = {"id": job_id, "url": title, "title": title, "status": "queued", "percent": 0,
                        "owner": g.user["id"], "created": time.time(), "finder": kind}
    return job_id


def _finder_start(jid: str, target, **kw):
    out_dir = user_dir(g.user["id"])
    work = DOWNLOAD_DIR / ".tmp" / jid

    def update(**fields):
        fields = {k: v for k, v in fields.items() if v is not None or k in ("percent",)}
        update_job(jid, **fields)

    def cancelled():
        with jobs_lock:
            return bool(jobs.get(jid, {}).get("cancelled"))

    threading.Thread(target=target, daemon=True, args=(), kwargs=dict(kw, work=work, out_dir=out_dir,
                                                                       update=update, cancelled=cancelled)).start()


@app.route("/api/finder/sources")
@login_required
def finder_sources():
    return jsonify(sources=[{"id": i, "name": n} for i, n in finder.SOURCES], engine=finder.engine_available())


@app.route("/api/finder/search")
@login_required
def finder_search():
    src = request.args.get("src", "all")
    if src not in finder.SOURCE_IDS:
        return jsonify(error="Unknown source"), 400
    results, problems = finder.search(request.args.get("q", ""), src)
    return jsonify(results=results, problems=problems)


@app.route("/api/finder/files")
@login_required
def finder_files():
    try:
        return jsonify(files=finder.archive_files(request.args.get("id", "")))
    except Exception as e:  # noqa: BLE001
        return jsonify(error=f"Could not read the file list ({type(e).__name__})"), 502


@app.route("/api/finder/get", methods=["POST"])
@login_required
def finder_get():
    kind = request.form.get("kind", "")
    title = request.form.get("title", "").strip()[:200] or "Download"
    if kind == "url":
        url = request.form.get("url", "")
        if not finder.allowed_direct(url):
            return jsonify(error="This address is not allowed"), 400
        name = urllib.parse.unquote(urlparse(url).path.rsplit("/", 1)[-1])[:180] or "file"
        job_id = _finder_job(name, "direct")
        _finder_start(job_id, finder.run_direct, url=url, name=name)
    elif kind in ("archive", "magnet", "torrent"):
        if not finder.engine_available():
            return jsonify(error="The SK engine is not available here — use the single files instead."), 400
        if kind == "archive":
            ident = request.form.get("id", "")
            if not re.fullmatch(r"[A-Za-z0-9._-]{1,120}", ident):
                return jsonify(error="Bad item"), 400
            job_id = _finder_job(title, "engine")
            _finder_start(job_id, finder.run_engine, job_id=job_id,
                          torrent_url=f"https://archive.org/download/{ident}/{ident}_archive.torrent")
        elif kind == "magnet":
            m = request.form.get("magnet", "").strip()
            if not finder.valid_magnet(m):
                return jsonify(error="This is not a magnet link (magnet:?xt=urn:btih:…)"), 400
            dn = urllib.parse.parse_qs(urlparse(m).query).get("dn", [""])[0][:200]
            job_id = _finder_job(dn or "Magnet link", "engine")
            _finder_start(job_id, finder.run_engine, job_id=job_id, magnet=m)
        else:
            f = request.files.get("file")
            data = f.read(finder.MAX_TORRENT_FILE + 1) if f else b""
            if not data or len(data) > finder.MAX_TORRENT_FILE or not data.startswith(b"d"):
                return jsonify(error="Choose a .torrent file"), 400
            job_id = _finder_job((f.filename or "file.torrent")[:200], "engine")
            _finder_start(job_id, finder.run_engine, job_id=job_id, data=data)
    else:
        return jsonify(error="Unknown kind"), 400
    return jsonify(id=job_id)


@app.route("/api/finder/pause", methods=["POST"])
@login_required
def finder_pause():
    job_id = request.form.get("id", "")
    with jobs_lock:
        j = jobs.get(job_id)
        if not j or j["owner"] != g.user["id"]:
            abort(404)
    if not finder.pause(job_id, request.form.get("on") == "1"):
        return jsonify(error="Not running"), 400
    return jsonify(ok=True)


# ---------------------------------------------------------------- Windows app only (this computer)

@app.route("/api/local/open", methods=["POST"])
@login_required
def local_open():
    """Open a file in Windows' own player, or show it in its folder. Only from this computer."""
    if not is_local_request() or os.name != "nt":
        abort(403)
    path = safe_file(request.form.get("name", ""))
    import subprocess
    if request.form.get("how") == "folder":
        subprocess.Popen(["explorer", "/select,", str(path)])
    else:
        os.startfile(str(path))  # noqa: S606 - the user's own downloaded file
    return jsonify(ok=True)


@app.route("/api/local/browser", methods=["POST"])
@login_required
def local_browser():
    opener = app.config.get("OPEN_BROWSER")
    if not is_local_request() or not opener:
        abort(403)
    opener(request.form.get("url") or "")
    return jsonify(ok=True)


@app.route("/api/local/download", methods=["POST"])
def local_download():
    """Used by SK Browser (same computer): starts a download for the computer's owner account."""
    token = app.config.get("LOCAL_TOKEN")
    sent = request.headers.get("X-SK-Local", "")
    if not token or not is_local_request() or not secrets.compare_digest(sent, token):
        abort(403)
    row = db().execute("SELECT * FROM users WHERE is_admin = 1 ORDER BY id LIMIT 1").fetchone() \
        or db().execute("SELECT * FROM users ORDER BY id LIMIT 1").fetchone()
    if row is None:
        return jsonify(error="Open SK Downloader once and create your account first."), 400
    url = request.form.get("url", "").strip()
    mode = request.form.get("mode", "video")
    quality = request.form.get("quality", "best")
    container = request.form.get("container", "mp4")
    afmt = request.form.get("afmt", "mp3")
    abr = request.form.get("abr", "192")
    if (mode not in MODES or quality not in QUALITY_FORMATS or container not in VIDEO_CONTAINERS
            or afmt not in AUDIO_FORMATS or abr not in AUDIO_BITRATES):
        return jsonify(error="Invalid option"), 400
    if not is_allowed_url(url):
        return jsonify(error="This page cannot be downloaded."), 400
    job_id = uuid.uuid4().hex
    with jobs_lock:
        jobs[job_id] = {"id": job_id, "url": url, "status": "queued", "percent": 0,
                        "owner": row["id"], "created": time.time()}
    threading.Thread(target=run_download, daemon=True,
                     args=(job_id, url, mode, quality, container, afmt, abr, user_dir(row["id"]))).start()
    return jsonify(id=job_id)


@app.route("/api/local/jobs")
def local_jobs():
    token = app.config.get("LOCAL_TOKEN")
    if not token or not is_local_request() or not secrets.compare_digest(request.headers.get("X-SK-Local", ""), token):
        abort(403)
    with jobs_lock:
        mine = [{k: j.get(k) for k in ("id", "status", "percent", "title", "url", "error", "filenames")}
                for j in sorted(jobs.values(), key=lambda j: j["created"], reverse=True)[:10]]
    return jsonify(jobs=mine)


init_db()

def lan_addresses() -> list[str]:
    ips = set()
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.connect(("10.255.255.255", 1))  # no packet is sent
            ips.add(sock.getsockname()[0])
    except OSError:
        pass
    return sorted(ip for ip in ips if not ip.startswith("127."))


if __name__ == "__main__":
    host = os.environ.get("HOST", "127.0.0.1")
    port = int(os.environ.get("PORT", "5000"))
    print("\n  SK Video Downloader is running")
    print(f"  On this computer open:  http://localhost:{port}")
    if host == "0.0.0.0":
        for ip in lan_addresses():
            print(f"  On your phone (same Wi-Fi) open:  http://{ip}:{port}")
    print(f"  Files are saved in: {DOWNLOAD_DIR}\n")
    try:
        from waitress import serve
        serve(app, host=host, port=port, threads=8)
    except ImportError:
        app.run(host=host, port=port, debug=False)
