"""SK Browser for Windows: a private browser window inside SK Downloader (Chromium engine via Qt).

Started by the SK Downloader window ("🌐 Browser") as a separate process:  SK Downloader.exe --browser [url]
- tabs (restored next time), incognito tabs (nothing kept), history, bookmarks
- saved passwords: encrypted with Windows (DPAPI), filled only on the same website
- ad/tracker blocking, website dark mode, full-screen video, file downloads
- "⬇ Download" sends the page (or a link) to SK Downloader on this computer
Nothing is sent anywhere else; all data stays in %APPDATA%\\SK Downloader\\browser.
"""
import base64
import ctypes
import json
import os
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

from PySide6.QtCore import QObject, Qt, QTimer, QUrl, Signal
from PySide6.QtGui import QAction, QColor, QDesktopServices, QIcon, QKeySequence, QPalette, QShortcut
from PySide6.QtNetwork import QLocalServer, QLocalSocket
from PySide6.QtWebEngineCore import (QWebEnginePage, QWebEngineProfile, QWebEngineScript,
                                     QWebEngineSettings, QWebEngineUrlRequestInterceptor)
from PySide6.QtWebEngineWidgets import QWebEngineView
from PySide6.QtWidgets import (QApplication, QCheckBox, QComboBox, QDialog, QDialogButtonBox, QFileDialog,
                               QHBoxLayout, QInputDialog, QLabel, QLineEdit, QListWidget, QListWidgetItem,
                               QMainWindow, QMenu, QMessageBox, QProgressBar, QPushButton, QTabWidget,
                               QToolBar, QToolButton, QVBoxLayout, QWidget)

APP = "SK Browser"
WINDOWS = os.name == "nt"
DATA = Path(os.environ.get("APPDATA", Path.home())) / "SK Downloader" / "browser"
DOWNLOADS = Path(os.environ.get("SK_DOWNLOAD_DIR") or Path.home() / "Downloads" / "SK Downloader")
LOCAL_URL = os.environ.get("SK_LOCAL_URL", "")       # SK Downloader on this computer
LOCAL_TOKEN = os.environ.get("SK_LOCAL_TOKEN", "")   # proves the request comes from SK Browser
PIPE = "sk-browser-" + (os.environ.get("USERNAME") or "user")
HOME = "https://www.google.com/"

SEARCH = {"Google": "https://www.google.com/search?q=", "DuckDuckGo": "https://duckduckgo.com/?q=",
          "Bing": "https://www.bing.com/search?q=", "YouTube": "https://www.youtube.com/results?search_query="}

BLOCKED = {
    "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
    "google-analytics.com", "googletagservices.com", "amazon-adsystem.com", "adnxs.com", "criteo.com",
    "criteo.net", "taboola.com", "outbrain.com", "scorecardresearch.com", "quantserve.com", "moatads.com",
    "pubmatic.com", "rubiconproject.com", "openx.net", "casalemedia.com", "advertising.com", "zedo.com",
    "popads.net", "popcash.net", "propellerads.com", "exoclick.com", "adsterra.com", "mgid.com",
    "revcontent.com", "yieldmo.com", "adform.net", "smartadserver.com", "bidswitch.net", "33across.com",
    "hotjar.com", "mouseflow.com", "onclickads.net", "adcash.com", "trafficjunky.net", "juicyads.com",
    "clickadu.com", "hilltopads.net",
}

def _load_blocklist() -> set:
    """The big ad / tracker / malware list (≈80 000 sites), packed next to the program when it is built."""
    for base in (Path(getattr(sys, "_MEIPASS", "")), Path(__file__).resolve().parent, Path(__file__).resolve().parent.parent):
        f = base / "blocklist.txt"
        if f.is_file():
            try:
                return {ln.strip() for ln in f.read_text("utf-8", "ignore").splitlines() if ln.strip() and not ln.startswith("#")}
            except OSError:
                pass
    return set()


BIG_BLOCKED = _load_blocklist()

# Runs in the page itself, before its scripts: hides ad boxes, stops ad pop-ups, skips YouTube ads.
AD_JS = r"""(function(){try{
if(window.__skAds)return;window.__skAds=1;
var css='ins.adsbygoogle,.adsbygoogle,[id^="google_ads_iframe"],[id^="div-gpt-ad"],[data-ad-slot],[data-ad-unit],[data-google-query-id],iframe[src*="doubleclick.net"],iframe[src*="googlesyndication"],iframe[id^="google_ads"],.ad-banner,.ad_banner,.adBanner,.ad-container,.ad-wrapper,.ad-slot,.adslot,.sponsored-ad,[id^="taboola-"],.trc_related_container,.OUTBRAIN,[data-widget-id^="outbrain"],.mgbox,ytd-ad-slot-renderer,ytd-display-ad-renderer,ytd-in-feed-ad-layout-renderer,ytd-promoted-sparkles-web-renderer,ytd-promoted-video-renderer,ytd-banner-promo-renderer,ytd-statement-banner-renderer,ytd-companion-slot-renderer,ytd-player-legacy-desktop-watch-ads-renderer,#player-ads,#masthead-ad,.ytp-ad-overlay-container,.ytp-ad-image-overlay,ytm-promoted-sparkles-web-renderer,ytm-companion-ad-renderer,ad-slot-renderer{display:none!important}';
function addCss(){var s=document.createElement('style');s.textContent=css;(document.head||document.documentElement).appendChild(s);}
if(document.documentElement)addCss();else document.addEventListener('DOMContentLoaded',addCss);
var g=0;['click','touchend','keydown','pointerup'].forEach(function(e){addEventListener(e,function(){g=Date.now();},true);});
var o=window.open;window.open=function(){if(Date.now()-g>1500)return null;return o.apply(this,arguments);};
if(/(^|\.)youtube\.com$/.test(location.hostname)){var m=false;setInterval(function(){try{
var p=document.querySelector('.ad-showing');var v=p&&p.querySelector('video');
if(v){if(!v.muted){v.muted=true;m=true;}if(isFinite(v.duration)&&v.duration>0&&v.currentTime<v.duration-0.1)v.currentTime=v.duration;}
else if(m){m=false;var w=document.querySelector('video');if(w)w.muted=false;}
var b=document.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button,.ytp-ad-skip-button-container button');if(b)b.click();
}catch(e){}},300);}
}catch(e){}})();"""

# Runs in a private script world (pages cannot see or fake it): reports a typed login when a form is sent.
LOGIN_JS = r"""(function(){try{
  if(window.top!==window||location.protocol!=='https:')return;
  var last='';
  function grab(){try{
    var ps=[].slice.call(document.querySelectorAll('input[type=password]')).filter(function(p){return p.value;});
    if(!ps.length)return;var p=ps[0];
    var ins=[].slice.call(document.querySelectorAll('input')),i=ins.indexOf(p),u='';
    for(var j=i-1;j>=0;j--){var t=(ins[j].type||'text').toLowerCase();
      if((t==='text'||t==='email'||t==='tel')&&ins[j].value){u=ins[j].value;break;}}
    var m=JSON.stringify({u:u,p:p.value});if(m===last)return;last=m;console.log('SKPASS:'+m);
  }catch(e){}}
  document.addEventListener('submit',grab,true);
  document.addEventListener('click',function(e){var b=e.target&&e.target.closest&&e.target.closest('button,input[type=submit],input[type=button],[role=button]');if(b)grab();},true);
  document.addEventListener('keydown',function(e){if(e.key==='Enter'&&e.target&&e.target.type==='password')grab();},true);
}catch(e){}})();"""

FILL_JS = r"""(function(user,pass){
  var setter=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set;
  function put(e,v){e.focus();setter.call(e,v);e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));}
  function shown(e){return e.offsetParent!==null&&!e.disabled&&!e.readOnly;}
  function texty(e){var t=(e.type||'text').toLowerCase();return t==='text'||t==='email'||t==='tel';}
  var ins=[].slice.call(document.querySelectorAll('input'));
  var ps=ins.filter(function(e){return e.type==='password'&&shown(e);});
  var p=ps[0]||null,u=null;
  if(p){for(var j=ins.indexOf(p)-1;j>=0;j--){if(texty(ins[j])&&shown(ins[j])){u=ins[j];break;}}}
  else{u=ins.filter(function(e){return texty(e)&&shown(e);})[0]||null;}
  if(u&&user)put(u,user);if(p)put(p,pass);return !!(u||p);})"""

GOOGLE_REFUSED_JS = "(function(){var t=document.body?document.body.innerText:'';return /may not be secure|rejected/i.test(t+' '+location.pathname)})()"


# ---------------------------------------------------------------- storage
def _read(name, default):
    try:
        return json.loads((DATA / name).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return default


def _write(name, value):
    DATA.mkdir(parents=True, exist_ok=True)
    tmp = DATA / (name + ".tmp")
    tmp.write_text(json.dumps(value, ensure_ascii=False), encoding="utf-8")
    tmp.replace(DATA / name)


class _Blob(ctypes.Structure):
    _fields_ = [("cbData", ctypes.c_uint32), ("pbData", ctypes.POINTER(ctypes.c_char))]


def dpapi(data: bytes, protect: bool) -> bytes:
    """Encrypts with the Windows account (only this user on this computer can decrypt)."""
    if not WINDOWS:
        if os.environ.get("SK_TEST_NO_DPAPI"):  # tests on Linux only
            return data
        raise OSError("Saving passwords needs Windows")
    crypt32, kernel32 = ctypes.windll.crypt32, ctypes.windll.kernel32
    buf = ctypes.create_string_buffer(data, len(data))
    src, out = _Blob(len(data), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char))), _Blob()
    fn = crypt32.CryptProtectData if protect else crypt32.CryptUnprotectData
    if not fn(ctypes.byref(src), None, None, None, None, 0x1, ctypes.byref(out)):
        raise OSError("Windows could not protect the data")
    try:
        return ctypes.string_at(out.pbData, out.cbData)
    finally:
        kernel32.LocalFree(out.pbData)


class Store:
    def __init__(self):
        self.settings = {"search": "Google", "restore": True, "adblock": True, "darkweb": False,
                         "passwords": True, "javascript": True, "theme": "dark", "newtab": "new"} | _read("settings.json", {})
        self.history = _read("history.json", [])
        self.bookmarks = _read("bookmarks.json", [])
        self.never = set(_read("never.json", []))
        self._logins = None

    def set(self, key, value):
        self.settings[key] = value
        _write("settings.json", self.settings)

    def add_history(self, url, title):
        if not url.startswith(("http://", "https://")):
            return
        if self.history and self.history[0]["url"] == url:
            self.history[0]["title"] = title or self.history[0]["title"]
        else:
            self.history.insert(0, {"url": url, "title": title or url, "t": int(time.time())})
            del self.history[3000:]
        _write("history.json", self.history)

    def clear_history(self):
        self.history = []
        _write("history.json", [])

    def toggle_bookmark(self, url, title):
        found = [b for b in self.bookmarks if b["url"] == url]
        if found:
            self.bookmarks = [b for b in self.bookmarks if b["url"] != url]
        else:
            self.bookmarks.insert(0, {"url": url, "title": title or url})
        _write("bookmarks.json", self.bookmarks)
        return not found

    def is_bookmarked(self, url):
        return any(b["url"] == url for b in self.bookmarks)

    # passwords: [{host, user, pass}] encrypted as a whole with DPAPI
    def logins(self):
        if self._logins is None:
            try:
                blob = base64.b64decode((DATA / "logins.bin").read_bytes())
                self._logins = json.loads(dpapi(blob, False).decode("utf-8"))
            except (OSError, ValueError):
                self._logins = []
        return self._logins

    def save_logins(self, items):
        self._logins = items
        DATA.mkdir(parents=True, exist_ok=True)
        (DATA / "logins.bin").write_bytes(base64.b64encode(dpapi(json.dumps(items).encode("utf-8"), True)))

    def add_login(self, host, user, pw):
        items = [x for x in self.logins() if not (x["host"] == host and x["user"] == user)]
        items.insert(0, {"host": host, "user": user, "pass": pw})
        self.save_logins(items)

    def logins_for(self, host):
        return [x for x in self.logins() if x["host"] == host]

    def add_never(self, host):
        self.never.add(host)
        _write("never.json", sorted(self.never))


# ---------------------------------------------------------------- engine pieces
class Blocker(QWebEngineUrlRequestInterceptor):
    def __init__(self, store):
        super().__init__()
        self.store = store
        self.count = 0

    def interceptRequest(self, info):  # noqa: N802 (Qt name)
        if not self.store.settings.get("adblock", True):
            return
        info.setHttpHeader(b"Sec-GPC", b"1")  # "do not sell / share my data"
        info.setHttpHeader(b"DNT", b"1")
        host = info.requestUrl().host().lower()
        while host:
            if host in BLOCKED or host in BIG_BLOCKED:
                info.block(True)
                self.count += 1
                return
            host = host.partition(".")[2]


class Page(QWebEnginePage):
    login_seen = Signal(str, str, str)  # host, user, password

    def __init__(self, profile, browser, tab):
        super().__init__(profile, tab)
        self.browser, self.tab = browser, tab
        self.fullScreenRequested.connect(browser.fullscreen)

    def javaScriptConsoleMessage(self, level, message, line, source):  # noqa: N802
        # only our private-world script writes "SKPASS:"; the page's own scripts are a different world
        if message.startswith("SKPASS:") and not self.profile().isOffTheRecord():
            try:
                d = json.loads(message[7:])
                self.login_seen.emit(self.url().host(), str(d.get("u", ""))[:200], str(d.get("p", ""))[:500])
            except ValueError:
                pass

    def createWindow(self, kind):  # noqa: N802 - links that open a new window/tab
        if self.browser.store.settings.get("newtab") == "same" and kind != QWebEnginePage.WebWindowType.WebBrowserBackgroundTab:
            return self
        tab = self.browser.new_tab(None, incognito=self.tab.incognito,
                                   background=kind == QWebEnginePage.WebWindowType.WebBrowserBackgroundTab)
        return tab.page()

    def acceptNavigationRequest(self, url, kind, main):  # noqa: N802
        if url.scheme() not in ("http", "https", "about", "data", "blob", "file", "view-source"):
            self.browser.status("Blocked: the page tried to open another app")
            return False
        return super().acceptNavigationRequest(url, kind, main)

    def certificateError(self, error):  # noqa: N802 - never continue on a bad certificate
        self.browser.status("⚠ This site's security certificate is not valid — page blocked")
        return False


class Tab(QWebEngineView):
    def __init__(self, browser, incognito):
        super().__init__()
        self.browser, self.incognito = browser, incognito
        self.google_tries = 0
        self.setPage(Page(browser.incognito_profile if incognito else browser.profile, browser, self))
        self.page().login_seen.connect(browser.offer_save)

    def contextMenuEvent(self, event):  # noqa: N802
        menu = self.createStandardContextMenu()
        req = self.lastContextMenuRequest()
        link = req.linkUrl() if req else QUrl()
        first = menu.actions()[0] if menu.actions() else None
        if link.isValid() and link.scheme() in ("http", "https"):
            a = QAction("⬇ Download this link with SK Downloader", menu)
            a.triggered.connect(lambda: self.browser.download_dialog(link.toString()))
            menu.insertAction(first, a)
            b = QAction("🕶 Open link in incognito tab", menu)
            b.triggered.connect(lambda: self.browser.new_tab(link.toString(), incognito=True))
            menu.insertAction(first, b)
            menu.insertSeparator(first)
        elif req and req.mediaUrl().isValid() and req.mediaUrl().scheme() in ("http", "https"):
            a = QAction("⬇ Download this video with SK Downloader", menu)
            a.triggered.connect(lambda: self.browser.download_dialog(self.url().toString()))
            menu.insertAction(first, a)
        menu.popup(event.globalPos())


# ---------------------------------------------------------------- window
class Browser(QMainWindow):
    def __init__(self, store, first_url=None):
        super().__init__()
        self.store = store
        self.setWindowTitle(APP)
        self.resize(1200, 800)
        icon = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent)) / "icon.ico"
        if icon.exists():
            self.setWindowIcon(QIcon(str(icon)))

        DATA.mkdir(parents=True, exist_ok=True)
        self.blocker = Blocker(store)
        self.profile = QWebEngineProfile("sk", QApplication.instance())  # outlives the pages; kept: cookies, logins to websites, cache
        self.profile.setPersistentStoragePath(str(DATA / "profile"))
        self.profile.setCachePath(str(DATA / "cache"))
        self.profile.setPersistentCookiesPolicy(QWebEngineProfile.PersistentCookiesPolicy.AllowPersistentCookies)
        self.incognito_profile = QWebEngineProfile(QApplication.instance())  # off the record: nothing is written to disk
        for prof in (self.profile, self.incognito_profile):
            prof.setUrlRequestInterceptor(self.blocker)
            ua = prof.httpUserAgent()
            prof.setHttpUserAgent(" ".join(w for w in ua.split() if not w.startswith("QtWebEngine/")))
            prof.downloadRequested.connect(self.file_download)
            self.apply_settings(prof)
        script = QWebEngineScript()
        script.setName("sk-login")
        script.setSourceCode(LOGIN_JS)
        script.setInjectionPoint(QWebEngineScript.InjectionPoint.DocumentReady)
        script.setWorldId(QWebEngineScript.ScriptWorldId.ApplicationWorld)
        script.setRunsOnSubFrames(False)
        self.profile.scripts().insert(script)
        self.ad_scripts = []
        for prof in (self.profile, self.incognito_profile):
            ads = QWebEngineScript()
            ads.setName("sk-ads")
            ads.setSourceCode(AD_JS)
            ads.setInjectionPoint(QWebEngineScript.InjectionPoint.DocumentCreation)
            ads.setWorldId(QWebEngineScript.ScriptWorldId.MainWorld)
            ads.setRunsOnSubFrames(True)
            self.ad_scripts.append((prof, ads))
        self.sync_ad_scripts()

        self.tabs = QTabWidget()
        self.tabs.setTabsClosable(True)
        self.tabs.setMovable(True)
        self.tabs.setDocumentMode(True)
        self.tabs.tabCloseRequested.connect(self.close_tab)
        self.tabs.currentChanged.connect(lambda _: self.sync())
        plus = QToolButton()
        plus.setText(" ＋ ")
        plus.setToolTip("New tab (Ctrl+T)")
        plus.clicked.connect(lambda: self.new_tab(None))
        self.tabs.setCornerWidget(plus, Qt.Corner.TopRightCorner)

        bar = QToolBar()
        bar.setMovable(False)
        self.toolbar = bar
        self.addToolBar(bar)

        def button(text, tip, fn):
            act = QAction(text, self)
            act.setToolTip(tip)
            act.triggered.connect(fn)
            bar.addAction(act)
            return act

        button("◀", "Back (Alt+←)", lambda: self.tab() and self.tab().back())
        button("▶", "Forward (Alt+→)", lambda: self.tab() and self.tab().forward())
        button("⟳", "Reload (F5)", lambda: self.tab() and self.tab().reload())
        button("🏠", "Home", lambda: self.go(HOME))
        self.lock = QLabel(" ")
        bar.addWidget(self.lock)
        self.address = QLineEdit()
        self.address.setPlaceholderText("Search or type a website")
        self.address.returnPressed.connect(lambda: self.go(self.address.text()))
        self.address.setClearButtonEnabled(True)
        bar.addWidget(self.address)
        self.key = button("🔑", "Fill a saved password", self.fill_password)
        self.star = button("☆", "Bookmark this page (Ctrl+D)", self.toggle_bookmark)
        dl = QPushButton("⬇ Download")
        dl.setToolTip("Download this page's video with SK Downloader")
        dl.setObjectName("dl")
        dl.clicked.connect(lambda: self.download_dialog(self.tab().url().toString() if self.tab() else ""))
        bar.addWidget(dl)
        more = QToolButton()
        more.setText(" ⋮ ")
        more.setPopupMode(QToolButton.ToolButtonPopupMode.InstantPopup)
        more.setMenu(self.build_menu())
        bar.addWidget(more)

        self.progress = QProgressBar()
        self.progress.setMaximumHeight(3)
        self.progress.setTextVisible(False)
        self.progress.hide()
        central = QWidget()
        lay = QVBoxLayout(central)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(0)
        lay.addWidget(self.progress)
        lay.addWidget(self.tabs)
        self.setCentralWidget(central)

        for keys, fn in [("Ctrl+T", lambda: self.new_tab(None)), ("Ctrl+Shift+N", lambda: self.new_tab(None, incognito=True)),
                         ("Ctrl+W", lambda: self.close_tab(self.tabs.currentIndex())), ("Ctrl+L", self.focus_address),
                         ("F6", self.focus_address), ("F5", lambda: self.tab() and self.tab().reload()),
                         ("Ctrl+R", lambda: self.tab() and self.tab().reload()), ("Alt+Left", lambda: self.tab() and self.tab().back()),
                         ("Alt+Right", lambda: self.tab() and self.tab().forward()), ("Ctrl+D", self.toggle_bookmark),
                         ("Ctrl+H", self.show_history), ("Ctrl+F", self.find), ("Ctrl+=", lambda: self.zoom(0.1)),
                         ("Ctrl++", lambda: self.zoom(0.1)), ("Ctrl+-", lambda: self.zoom(-0.1)), ("Ctrl+0", lambda: self.zoom(0)),
                         ("Ctrl+Tab", lambda: self.tabs.setCurrentIndex((self.tabs.currentIndex() + 1) % max(1, self.tabs.count()))),
                         ("Esc", self.leave_fullscreen)]:
            QShortcut(QKeySequence(keys), self, activated=fn)

        self.full_request = None
        self.apply_theme()
        saved = _read("tabs.json", {}) if store.settings.get("restore") else {}
        for url in saved.get("urls", []):
            self.new_tab(url, background=True)
        if first_url:
            self.new_tab(first_url)
        elif self.tabs.count():
            self.tabs.setCurrentIndex(min(saved.get("current", 0), self.tabs.count() - 1))
        else:
            self.new_tab(HOME)
        self.jobs_timer = QTimer(self, interval=1500, timeout=self.poll_jobs)
        self.watch = {}  # SK Downloader job id -> title

    # ---- tabs
    def tab(self):
        return self.tabs.currentWidget()

    def new_tab(self, url, incognito=False, background=False):
        t = Tab(self, incognito)
        t.titleChanged.connect(lambda title, t=t: self.retitle(t, title))
        t.urlChanged.connect(lambda _u, t=t: t is self.tab() and self.sync())
        t.loadProgress.connect(lambda p, t=t: t is self.tab() and self.show_progress(p))
        t.loadFinished.connect(lambda ok, t=t: self.loaded(t, ok))
        t.iconChanged.connect(lambda icon, t=t: self.tabs.setTabIcon(self.tabs.indexOf(t), icon))
        i = self.tabs.addTab(t, "🕶 Incognito" if incognito else "New tab")
        if incognito:
            self.tabs.tabBar().setTabTextColor(i, QColor("#c084fc"))
        if url:
            t.load(QUrl(url))
        if not background or self.tabs.count() == 1:
            self.tabs.setCurrentIndex(i)
            if not url:
                self.focus_address()
        return t

    def close_tab(self, i):
        t = self.tabs.widget(i)
        if t is None:
            return
        self.tabs.removeTab(i)
        t.deleteLater()
        if self.tabs.count() == 0:
            self.new_tab(HOME)
        self.save_tabs()

    def retitle(self, t, title):
        i = self.tabs.indexOf(t)
        if i >= 0:
            short = (title or "…")[:28]
            self.tabs.setTabText(i, ("🕶 " if t.incognito else "") + short)
            self.tabs.setTabToolTip(i, title)
        if t is self.tab():
            self.setWindowTitle(f"{title} — {APP}" if title else APP)

    def loaded(self, t, ok):
        if t is self.tab():
            self.progress.hide()
            self.sync()
        url = t.url().toString()
        if ok and not t.incognito:
            self.store.add_history(url, t.title())
            self.save_tabs()
        if t.url().host() == "accounts.google.com":
            t.page().runJavaScript(GOOGLE_REFUSED_JS, 0, lambda refused, t=t: refused and self.google_refused(t))

    def save_tabs(self):
        normal = [self.tabs.widget(i) for i in range(self.tabs.count()) if not self.tabs.widget(i).incognito]
        urls = [t.url().toString() for t in normal if t.url().scheme() in ("http", "https")]
        cur = self.tab()
        _write("tabs.json", {"urls": urls[:30], "current": normal.index(cur) if cur in normal else 0})

    def sync(self):
        t = self.tab()
        if not t:
            return
        url = t.url()
        if not self.address.hasFocus():
            self.address.setText(url.toString() if url.scheme() in ("http", "https", "file") else "")
        self.lock.setText(" 🔒 " if url.scheme() == "https" else (" ⚠ " if url.scheme() == "http" else "   "))
        self.star.setText("★" if self.store.is_bookmarked(url.toString()) else "☆")
        has = bool(not t.incognito and url.scheme() == "https" and self.safe_logins(url.host()))
        self.key.setVisible(has)
        self.setWindowTitle(f"{t.title()} — {APP}" if t.title() else APP)
        pal = self.address.palette()
        pal.setColor(QPalette.ColorRole.Base, QColor("#3b0764" if t.incognito else ("#1f2937" if self.dark() else "#ffffff")))
        self.address.setPalette(pal)

    def show_progress(self, p):
        self.progress.setValue(p)
        self.progress.setVisible(0 < p < 100)

    def focus_address(self):
        self.address.setFocus()
        self.address.selectAll()

    def go(self, text):
        text = text.strip()
        if not text:
            return
        if "://" in text or text.startswith(("about:", "view-source:")):
            url = text
        elif "." in text and " " not in text:
            url = "https://" + text
        else:
            url = SEARCH.get(self.store.settings.get("search"), SEARCH["Google"]) + urllib.parse.quote_plus(text)
        t = self.tab() or self.new_tab(None)
        t.load(QUrl(url))
        t.setFocus()

    def zoom(self, step):
        t = self.tab()
        if t:
            t.setZoomFactor(1.0 if step == 0 else max(0.3, min(3.0, t.zoomFactor() + step)))
            self.status(f"Zoom {round(t.zoomFactor() * 100)}%")

    def find(self):
        t = self.tab()
        if not t:
            return
        text, ok = QInputDialog.getText(self, "Find on page", "Find:")
        if ok and text:
            t.findText(text)

    def status(self, text, ms=4000):
        self.statusBar().showMessage(text, ms)

    # ---- full screen video
    def fullscreen(self, request):
        request.accept()
        if request.toggleOn():
            self.full_request = request
            self.toolbar.hide()
            self.tabs.tabBar().hide()
            self.statusBar().hide()
            self.showFullScreen()
        else:
            self.full_request = None
            self.toolbar.show()
            self.tabs.tabBar().show()
            self.statusBar().show()
            self.showNormal()

    def leave_fullscreen(self):
        if self.full_request and self.tab():
            self.tab().triggerPageAction(QWebEnginePage.WebAction.ExitFullScreen)

    # ---- settings, theme
    def dark(self):
        return self.store.settings.get("theme", "dark") == "dark"

    def apply_theme(self):
        if self.dark():
            self.setStyleSheet("""
              QMainWindow, QToolBar, QStatusBar, QTabBar, QTabWidget::pane { background:#0f172a; color:#e2e8f0; }
              QToolBar { border:0; padding:4px; spacing:4px; }
              QToolButton, QToolBar QToolButton { color:#e2e8f0; font-size:15px; padding:4px 6px; border-radius:6px; }
              QToolButton:hover { background:#1e293b; }
              QLineEdit { background:#1f2937; color:#f1f5f9; border:1px solid #334155; border-radius:16px; padding:6px 12px; font-size:14px; }
              QTabBar::tab { background:#111827; color:#cbd5e1; padding:7px 12px; border:0; margin-right:1px; max-width:220px; }
              QTabBar::tab:selected { background:#1e293b; color:#fff; }
              QPushButton#dl { background:#0284c7; color:white; border:0; border-radius:14px; padding:6px 14px; font-weight:600; }
              QProgressBar { background:#0f172a; border:0; } QProgressBar::chunk { background:#38bdf8; }
              QMenu { background:#1e293b; color:#e2e8f0; } QMenu::item:selected { background:#0284c7; }
              QStatusBar { color:#94a3b8; }""")
        else:
            self.setStyleSheet("""
              QToolBar { border:0; padding:4px; spacing:4px; }
              QLineEdit { border:1px solid #cbd5e1; border-radius:16px; padding:6px 12px; font-size:14px; }
              QTabBar::tab { padding:7px 12px; max-width:220px; }
              QPushButton#dl { background:#0284c7; color:white; border:0; border-radius:14px; padding:6px 14px; font-weight:600; }
              QProgressBar { border:0; } QProgressBar::chunk { background:#0284c7; }""")
        self.sync()

    def sync_ad_scripts(self):
        on = self.store.settings.get("adblock", True)
        for prof, sc in self.ad_scripts:
            have = bool(prof.scripts().find("sk-ads"))
            if on and not have:
                prof.scripts().insert(sc)
            elif not on and have:
                for old in prof.scripts().find("sk-ads"):
                    prof.scripts().remove(old)

    def apply_settings(self, prof):
        st = prof.settings()
        A = QWebEngineSettings.WebAttribute
        st.setAttribute(A.JavascriptEnabled, self.store.settings.get("javascript", True))
        st.setAttribute(A.JavascriptCanOpenWindows, False)  # pop-ups without a click are blocked
        st.setAttribute(A.FullScreenSupportEnabled, True)
        st.setAttribute(A.WebRTCPublicInterfacesOnly, True)  # WebRTC cannot reveal home-network addresses
        st.setAttribute(A.LocalContentCanAccessRemoteUrls, False)
        st.setAttribute(A.PlaybackRequiresUserGesture, True)
        st.setAttribute(A.ScrollAnimatorEnabled, True)
        if hasattr(A, "ForceDarkMode"):
            st.setAttribute(A.ForceDarkMode, self.store.settings.get("darkweb", False))

    def build_menu(self):
        m = QMenu(self)
        m.addAction("＋ New tab\tCtrl+T", lambda: self.new_tab(None))
        m.addAction("🕶 New incognito tab\tCtrl+Shift+N", lambda: self.new_tab(None, incognito=True))
        m.addSeparator()
        m.addAction("★ Bookmarks", self.show_bookmarks)
        m.addAction("🕘 History\tCtrl+H", self.show_history)
        m.addAction("🔑 Saved passwords", self.show_passwords)
        m.addAction("🔎 Find on page\tCtrl+F", self.find)
        m.addSeparator()

        def toggle(label, key, after=None):
            a = QAction(label, self, checkable=True)
            a.setChecked(bool(self.store.settings.get(key)))

            def flip(on):
                self.store.set(key, on)
                if after:
                    after()
            a.toggled.connect(flip)
            m.addAction(a)
            return a

        def resettings():
            for prof in (self.profile, self.incognito_profile):
                self.apply_settings(prof)
            if self.tab():
                self.tab().reload()

        toggle("🌙 Dark websites", "darkweb", resettings)
        ab = toggle("🛡 Block ads, pop-ups and trackers", "adblock",
                    lambda: (self.sync_ad_scripts(), self.tab() and self.tab().reload()))
        m.aboutToShow.connect(lambda: ab.setText(f"🛡 Block ads, pop-ups and trackers ({self.blocker.count} blocked so far)"))
        toggle("🔑 Offer to save passwords", "passwords")
        toggle("⚙ JavaScript (turn off only if a site misbehaves)", "javascript", resettings)
        toggle("↺ Reopen my tabs next time", "restore")
        m.addSeparator()
        m.addAction("🎨 Browser look: dark / light", self.flip_theme)
        m.addAction("🔍 Search engine…", self.choose_search)
        m.addAction("🗗 Links that open a new window…", self.choose_newtab)
        m.addAction("📂 Open downloads folder", lambda: QDesktopServices.openUrl(QUrl.fromLocalFile(str(DOWNLOADS))))
        m.addSeparator()
        m.addAction("🧹 Clear browsing data…", self.clear_data)
        m.addAction("❓ Help", self.help)
        return m

    def flip_theme(self):
        self.store.set("theme", "light" if self.dark() else "dark")
        self.apply_theme()

    def choose_search(self):
        names = list(SEARCH)
        cur = names.index(self.store.settings.get("search", "Google")) if self.store.settings.get("search") in names else 0
        name, ok = QInputDialog.getItem(self, APP, "Search with:", names, cur, False)
        if ok:
            self.store.set("search", name)

    def choose_newtab(self):
        opts = ["Open in a new tab", "Open in the same tab"]
        cur = 1 if self.store.settings.get("newtab") == "same" else 0
        choice, ok = QInputDialog.getItem(self, APP, "When a link wants a new window:", opts, cur, False)
        if ok:
            self.store.set("newtab", "same" if choice == opts[1] else "new")

    def clear_data(self):
        d = QDialog(self)
        d.setWindowTitle("Clear browsing data")
        lay = QVBoxLayout(d)
        boxes = {k: QCheckBox(label) for k, label in [("history", "History"), ("cookies", "Cookies and website logins, cache"),
                                                       ("bookmarks", "Bookmarks"), ("passwords", "Saved passwords"),
                                                       ("tabs", "Open tabs")]}
        for k, b in boxes.items():
            b.setChecked(k in ("history", "cookies"))
            lay.addWidget(b)
        bb = QDialogButtonBox(QDialogButtonBox.StandardButton.Ok | QDialogButtonBox.StandardButton.Cancel)
        bb.accepted.connect(d.accept)
        bb.rejected.connect(d.reject)
        lay.addWidget(bb)
        if d.exec() != QDialog.DialogCode.Accepted:
            return
        if boxes["history"].isChecked():
            self.store.clear_history()
            self.profile.clearAllVisitedLinks()
        if boxes["cookies"].isChecked():
            self.profile.cookieStore().deleteAllCookies()
            self.profile.clearHttpCache()
        if boxes["bookmarks"].isChecked():
            self.store.bookmarks = []
            _write("bookmarks.json", [])
        if boxes["passwords"].isChecked():
            self.store.save_logins([])
        if boxes["tabs"].isChecked():
            _write("tabs.json", {})
        self.sync()
        self.status("🧹 Cleared")

    def help(self):
        QMessageBox.information(self, APP, (
            "SK Browser — private browser of SK Downloader\n\n"
            "• ⬇ Download: sends the video on this page to SK Downloader (choose video or audio and quality).\n"
            "  Right-click a link → “Download this link”.\n"
            "• 🕶 Incognito tab (Ctrl+Shift+N): no history, no cookies kept after closing.\n"
            "• 🔑 Passwords: after you log in, it asks to save (encrypted with your Windows account). "
            "The 🔑 button fills them — only on the same website.\n"
            "• ★ Bookmark (Ctrl+D), 🕘 History (Ctrl+H), find on page (Ctrl+F), zoom (Ctrl + / −).\n"
            "• Ads and trackers are blocked. 🌙 Dark websites in the ⋮ menu.\n"
            "• Full screen video: the site's full-screen button; Esc to leave.\n"
            "• Google may refuse sign-in in browsers inside apps — then use “Open in Edge/Chrome”."))

    # ---- bookmarks & history
    def toggle_bookmark(self):
        t = self.tab()
        if not t or t.url().scheme() not in ("http", "https"):
            return
        on = self.store.toggle_bookmark(t.url().toString(), t.title())
        self.status("★ Bookmarked" if on else "Bookmark removed")
        self.sync()

    def pick_list(self, title, items, on_delete=None, on_clear=None):
        d = QDialog(self)
        d.setWindowTitle(title)
        d.resize(640, 520)
        lay = QVBoxLayout(d)
        search = QLineEdit()
        search.setPlaceholderText("Search…")
        lay.addWidget(search)
        lst = QListWidget()
        lay.addWidget(lst)

        def fill():
            q = search.text().lower()
            lst.clear()
            for it in items():
                if q and q not in (it["title"] + " " + it["url"]).lower():
                    continue
                row = QListWidgetItem(f"{it['title']}\n{it['url']}")
                row.setData(Qt.ItemDataRole.UserRole, it["url"])
                lst.addItem(row)
        search.textChanged.connect(fill)
        fill()

        def open_item(row):
            self.go(row.data(Qt.ItemDataRole.UserRole))
            d.accept()
        lst.itemActivated.connect(open_item)
        btns = QHBoxLayout()
        if on_delete:
            b = QPushButton("Remove selected")
            b.clicked.connect(lambda: [on_delete(r.data(Qt.ItemDataRole.UserRole)) for r in lst.selectedItems()] and fill())
            btns.addWidget(b)
        if on_clear:
            b = QPushButton("Clear all")
            b.clicked.connect(lambda: (QMessageBox.question(d, APP, "Clear all?") == QMessageBox.StandardButton.Yes)
                              and (on_clear() or fill()))
            btns.addWidget(b)
        btns.addStretch()
        close = QPushButton("Close")
        close.clicked.connect(d.reject)
        btns.addWidget(close)
        lay.addLayout(btns)
        d.exec()

    def show_bookmarks(self):
        def delete(url):
            self.store.bookmarks = [b for b in self.store.bookmarks if b["url"] != url]
            _write("bookmarks.json", self.store.bookmarks)
        self.pick_list("★ Bookmarks", lambda: self.store.bookmarks, on_delete=delete)
        self.sync()

    def show_history(self):
        self.pick_list("🕘 History", lambda: self.store.history[:1500], on_clear=self.store.clear_history)

    # ---- passwords
    def safe_logins(self, host):
        try:
            return self.store.logins_for(host)
        except OSError:
            return []

    def offer_save(self, host, user, pw):
        if not pw or not self.store.settings.get("passwords", True) or host in self.store.never:
            return
        if any(x["user"] == user and x["pass"] == pw for x in self.safe_logins(host)):
            return
        box = QMessageBox(self)
        box.setWindowTitle("Save password?")
        box.setText(f"Save the password for {user or 'this account'} on {host}?\n\n"
                    "It is encrypted with your Windows account and kept only on this computer.")
        save = box.addButton("Save", QMessageBox.ButtonRole.AcceptRole)
        never = box.addButton("Never for this site", QMessageBox.ButtonRole.DestructiveRole)
        box.addButton("Not now", QMessageBox.ButtonRole.RejectRole)
        box.exec()
        if box.clickedButton() is save:
            try:
                self.store.add_login(host, user, pw)
                self.status("🔑 Password saved")
            except OSError as e:
                QMessageBox.warning(self, APP, f"Could not save: {e}")
            self.sync()
        elif box.clickedButton() is never:
            self.store.add_never(host)

    def fill_password(self):
        t = self.tab()
        if not t or t.incognito or t.url().scheme() != "https":
            return
        items = self.safe_logins(t.url().host())
        if not items:
            return
        if len(items) == 1:
            chosen = items[0]
        else:
            names = [x["user"] or "(no name)" for x in items]
            name, ok = QInputDialog.getItem(self, "Fill password", "Account:", names, 0, False)
            if not ok:
                return
            chosen = items[names.index(name)]
        js = FILL_JS + f"({json.dumps(chosen['user'])},{json.dumps(chosen['pass'])})"
        t.page().runJavaScript(js, QWebEngineScript.ScriptWorldId.ApplicationWorld,
                               lambda ok: self.status("🔑 Filled" if ok else "No login boxes on this page"))

    def show_passwords(self):
        d = QDialog(self)
        d.setWindowTitle("🔑 Saved passwords")
        d.resize(560, 440)
        lay = QVBoxLayout(d)
        lay.addWidget(QLabel("Encrypted with your Windows account. Filled only on the same website."))
        lst = QListWidget()
        lay.addWidget(lst)

        def fill():
            lst.clear()
            for i, x in enumerate(self.safe_logins_all()):
                row = QListWidgetItem(f"{x['host']}   —   {x['user'] or '(no name)'}   ••••••••")
                row.setData(Qt.ItemDataRole.UserRole, i)
                lst.addItem(row)
        fill()
        btns = QHBoxLayout()

        def selected():
            r = lst.currentItem()
            return None if r is None else self.safe_logins_all()[r.data(Qt.ItemDataRole.UserRole)]

        def copy():
            x = selected()
            if x:
                QApplication.clipboard().setText(x["pass"])
                self.status("Password copied (it is cleared from the clipboard in 30 s)")
                QTimer.singleShot(30000, lambda: QApplication.clipboard().text() == x["pass"] and QApplication.clipboard().clear())

        def delete():
            x = selected()
            if x and QMessageBox.question(d, APP, f"Delete the password for {x['host']}?") == QMessageBox.StandardButton.Yes:
                self.store.save_logins([y for y in self.safe_logins_all() if y is not x])
                fill()
                self.sync()
        for label, fn in (("Copy password", copy), ("Delete", delete)):
            b = QPushButton(label)
            b.clicked.connect(fn)
            btns.addWidget(b)
        btns.addStretch()
        close = QPushButton("Close")
        close.clicked.connect(d.reject)
        btns.addWidget(close)
        lay.addLayout(btns)
        d.exec()

    def safe_logins_all(self):
        try:
            return self.store.logins()
        except OSError:
            return []

    # ---- Google sign-in refused
    def google_refused(self, t):
        if t.google_tries == 0:
            t.google_tries = 1
            prof = t.page().profile()
            prof.setHttpUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0")
            self.status("Google refused — trying again…")
            cont = QUrl(t.url()).query()
            t.load(QUrl("https://accounts.google.com/ServiceLogin" + ("?" + cont if "continue=" in cont else "")))
            return
        if t.google_tries == 1:
            t.google_tries = 2
            if QMessageBox.question(self, "Google sign-in blocked",
                                    "Google does not allow signing in from browsers built into apps.\n\n"
                                    "Open this page in your normal browser (Edge / Chrome)?\n"
                                    "For downloading, sign-in is usually not needed.") == QMessageBox.StandardButton.Yes:
                QDesktopServices.openUrl(QUrl("https://accounts.google.com/"))

    # ---- downloads
    def file_download(self, item):
        """A file link (zip, pdf, mp4 …) clicked on a website: save it in Downloads\\SK Downloader."""
        DOWNLOADS.mkdir(parents=True, exist_ok=True)
        name = item.downloadFileName() or "download"
        path, _ = QFileDialog.getSaveFileName(self, "Save file", str(DOWNLOADS / name))
        if not path:
            item.cancel()
            return
        item.setDownloadDirectory(str(Path(path).parent))
        item.setDownloadFileName(Path(path).name)
        item.accept()
        item.receivedBytesChanged.connect(lambda: self.status(
            f"⬇ {item.downloadFileName()}  {item.receivedBytes() // 1048576} / {max(1, item.totalBytes()) // 1048576} MB", 2000))
        item.isFinishedChanged.connect(lambda: self.status(f"✅ Saved {item.downloadFileName()}", 8000))

    def download_dialog(self, url):
        if not url.startswith(("http://", "https://")):
            QMessageBox.information(self, APP, "Open a video page first (YouTube, Facebook, TikTok …).")
            return
        if not LOCAL_URL or not LOCAL_TOKEN:
            QMessageBox.warning(self, APP, "Open the browser from the SK Downloader window to download.")
            return
        d = QDialog(self)
        d.setWindowTitle("⬇ Download with SK Downloader")
        lay = QVBoxLayout(d)
        lab = QLabel(url)
        lab.setWordWrap(True)
        lay.addWidget(lab)
        mode = QComboBox()
        mode.addItems(["🎬 Video", "🎵 Audio only", "🎬+🎵 Video + Audio (2 files)"])
        quality = QComboBox()
        quality.addItems(["Best", "2160", "1440", "1080", "720", "480", "360"])
        afmt = QComboBox()
        afmt.addItems(["mp3", "m4a", "aac", "opus", "ogg", "wav", "flac", "alac"])
        for label, w in (("What", mode), ("Video quality", quality), ("Audio format", afmt)):
            row = QHBoxLayout()
            row.addWidget(QLabel(label))
            row.addWidget(w, 1)
            lay.addLayout(row)
        last = self.store.settings.get("last_dl", {})
        mode.setCurrentIndex(last.get("mode", 0))
        quality.setCurrentIndex(last.get("quality", 0))
        afmt.setCurrentIndex(last.get("afmt", 0))
        bb = QDialogButtonBox(QDialogButtonBox.StandardButton.Ok | QDialogButtonBox.StandardButton.Cancel)
        bb.button(QDialogButtonBox.StandardButton.Ok).setText("⬇ Download")
        bb.accepted.connect(d.accept)
        bb.rejected.connect(d.reject)
        lay.addWidget(bb)
        if d.exec() != QDialog.DialogCode.Accepted:
            return
        self.store.set("last_dl", {"mode": mode.currentIndex(), "quality": quality.currentIndex(), "afmt": afmt.currentIndex()})
        fields = {"url": url, "mode": ["video", "audio", "both"][mode.currentIndex()],
                  "quality": "best" if quality.currentIndex() == 0 else quality.currentText(),
                  "container": "mp4", "afmt": afmt.currentText(), "abr": "192"}
        try:
            res = local_api("/api/local/download", fields)
        except Exception as e:  # noqa: BLE001
            QMessageBox.warning(self, APP, f"Could not start the download:\n{e}")
            return
        self.watch[res["id"]] = self.tab().title() if self.tab() else url
        self.status("⬇ Download started — it also shows in SK Downloader")
        self.jobs_timer.start()

    def poll_jobs(self):
        if not self.watch:
            self.jobs_timer.stop()
            return

        def work():
            try:
                jobs = local_api("/api/local/jobs")["jobs"]
            except Exception:  # noqa: BLE001
                return
            self.jobs_result.emit(jobs)
        threading.Thread(target=work, daemon=True).start()

    def jobs_update(self, jobs):
        for j in jobs:
            if j["id"] not in self.watch:
                continue
            title = (j.get("title") or self.watch[j["id"]])[:60]
            if j["status"] == "done":
                self.watch.pop(j["id"])
                self.status(f"✅ Downloaded: {title}", 10000)
            elif j["status"] == "error":
                self.watch.pop(j["id"])
                self.status(f"❌ Failed: {j.get('error') or title}", 15000)
            else:
                pct = j.get("percent")
                self.status(f"⬇ {title}  {pct if pct is not None else '…'}%", 3000)

    jobs_result = Signal(list)

    def closeEvent(self, e):  # noqa: N802
        self.save_tabs()
        super().closeEvent(e)


def local_api(path, fields=None):
    data = urllib.parse.urlencode(fields).encode() if fields is not None else None
    req = urllib.request.Request(LOCAL_URL.rstrip("/") + path, data=data, headers={"X-SK-Local": LOCAL_TOKEN})
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            return json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        try:
            msg = json.loads(e.read().decode("utf-8")).get("error")
        except ValueError:
            msg = None
        raise RuntimeError(msg or f"HTTP {e.code}") from None
    except urllib.error.URLError as e:
        if isinstance(e.reason, ConnectionRefusedError) or "10061" in str(e.reason):
            raise RuntimeError("SK Downloader is closed. Open SK Downloader, then open this browser again "
                               "from its window (🌐 Browser) and press ⬇ Download.") from None
        raise


# ---------------------------------------------------------------- start
def main(argv=None):
    argv = [a for a in (argv or sys.argv[1:]) if a != "--browser"]
    selftest = "--selftest" in argv
    argv = [a for a in argv if not a.startswith("--")]
    url = argv[0] if argv else None
    os.environ.setdefault("QTWEBENGINE_CHROMIUM_FLAGS", "--disable-features=Translate")
    QApplication.setAttribute(Qt.ApplicationAttribute.AA_ShareOpenGLContexts)
    app = QApplication.instance() or QApplication(sys.argv[:1])
    app.setApplicationName(APP)

    if not selftest:  # one window: a second start just opens the link in the running browser
        sock = QLocalSocket()
        sock.connectToServer(PIPE)
        if sock.waitForConnected(300):
            # also hand over where SK Downloader listens now (it gets a new port each time it starts)
            sock.write(json.dumps({"link": url or "", "local": LOCAL_URL, "token": LOCAL_TOKEN}).encode("utf-8"))
            sock.flush()
            sock.waitForBytesWritten(1000)
            return 0

    # Browser.jobs_result is a class-level Signal: Browser must be a QObject subclass (it is)
    store = Store()
    win = Browser(store, url)
    win.jobs_result.connect(win.jobs_update)

    server = QLocalServer()
    QLocalServer.removeServer(PIPE)
    if not selftest and server.listen(PIPE):
        def incoming():
            c = server.nextPendingConnection()

            def read():
                global LOCAL_URL, LOCAL_TOKEN
                link = bytes(c.readAll()).decode("utf-8", "ignore").strip()
                if link.startswith("{"):
                    try:
                        msg = json.loads(link)
                    except ValueError:
                        msg = {}
                    link = str(msg.get("link") or "")
                    if msg.get("local") and msg.get("token"):
                        LOCAL_URL, LOCAL_TOKEN = str(msg["local"]), str(msg["token"])
                win.new_tab(link or None) if link else None
                win.showNormal()
                win.raise_()
                win.activateWindow()
            c.readyRead.connect(read)
        server.newConnection.connect(incoming)
    win.show()
    if selftest:
        return run_selftest(app, win)
    return app.exec()


def run_selftest(app, win):
    """CI check (also of the packed .exe): a page loads, the login script reports, ads are blocked."""
    import http.server
    import socketserver

    page = (b"<html><head><title>SK test</title></head><body><form id=f onsubmit='return false'>"
            b"<input id=u type=text value='me@example.com'><input id=p type=password value='s3cret'>"
            b"<button id=b>Login</button></form><script src='https://doubleclick.net/x.js'></script><script src='https://ads.yahoo.com/x.js'></script></body></html>")

    class H(http.server.BaseHTTPRequestHandler):
        def do_GET(self):  # noqa: N802
            self.send_response(200)
            self.send_header("Content-Type", "text/html")
            self.end_headers()
            self.wfile.write(page)

        def log_message(self, *a):
            pass
    srv = socketserver.TCPServer(("127.0.0.1", 0), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    result = {"loaded": False, "title": "", "blocked": 0, "ua": win.profile.httpUserAgent(), "login": None}
    # the real login script only runs on https pages; the test page is http, so use a copy without that check
    test_script = QWebEngineScript()
    test_script.setSourceCode(LOGIN_JS.replace("location.protocol!=='https:'", "false"))
    test_script.setInjectionPoint(QWebEngineScript.InjectionPoint.DocumentReady)
    test_script.setWorldId(QWebEngineScript.ScriptWorldId.ApplicationWorld)
    win.profile.scripts().insert(test_script)
    win.offer_save = lambda host, user, pw: result.update(login=[host, user, pw])
    t = win.new_tab(f"http://127.0.0.1:{srv.server_address[1]}/")
    t.page().login_seen.disconnect()
    t.page().login_seen.connect(lambda h, u, p: win.offer_save(h, u, p))

    def done(ok):
        result["loaded"] = bool(ok)
        result["title"] = t.title()
        QTimer.singleShot(500, lambda: t.page().runJavaScript("document.getElementById('b').click()"))

        def check():
            result["blocked"] = win.blocker.count
            result["biglist"] = len(BIG_BLOCKED)
            out = Path(os.environ.get("SK_SELFTEST_OUT", DATA / "selftest.json"))
            out.parent.mkdir(parents=True, exist_ok=True)
            out.write_text(json.dumps(result), encoding="utf-8")
            print("BROWSER SELFTEST", json.dumps(result), flush=True)
            good = (result["loaded"] and result["title"] == "SK test" and "QtWebEngine" not in result["ua"]
                    and result["login"] == ["127.0.0.1", "me@example.com", "s3cret"] and result["blocked"] >= (2 if BIG_BLOCKED else 1))
            app.exit(0 if good else 1)
        QTimer.singleShot(1500, check)
    t.loadFinished.connect(done)
    QTimer.singleShot(60000, lambda: app.exit(2))
    return app.exec()


if __name__ == "__main__":
    sys.exit(main())
