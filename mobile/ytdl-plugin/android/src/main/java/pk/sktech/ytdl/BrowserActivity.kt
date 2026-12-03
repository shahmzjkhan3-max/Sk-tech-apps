package pk.sktech.ytdl

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * SK Secure Browser. Tabs stay open (with their pages) until the app is closed.
 * Safe Browsing, ad/tracker blocking, no pop-ups or jumps to other apps, HTTPS upgrade,
 * bad certificates refused, WebRTC IP-leak block, optional Tor (through the Orbot app)
 * to hide the phone's IP address, and a private mode. "⬇ Download" sends the open page
 * (or a file the page offered) to SK Downloader.
 */
class BrowserActivity : Activity() {
    private lateinit var holder: FrameLayout
    private lateinit var address: EditText
    private lateinit var lock: TextView
    private lateinit var tabsButton: Button
    private lateinit var progress: ProgressBar
    private val prefs by lazy { getSharedPreferences("sk_browser", Context.MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private val onMain = Executor { r -> main.post(r) }

    private val web: WebView get() = Tabs.list[Tabs.current]

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        // Private mode: what the last app session left behind is wiped once per app start
        if (!Tabs.started) {
            Tabs.started = true
            if (setting("private")) wipeData()
        }
        if (setting("tor") && !Tabs.torOn) applyTor(true, quiet = true)
        else if (!setting("tor") && Tabs.torOn) applyTor(false, quiet = true)
        if (Tabs.list.isEmpty()) newTab(intent.getStringExtra("url")) else {
            showTab(Tabs.current)
            intent.getStringExtra("url")?.let { if (it.isNotBlank()) newTab(it) }
        }
    }

    // ---------- settings ----------
    private fun setting(key: String) = prefs.getBoolean(key, key in DEFAULT_ON)
    private fun put(key: String, v: Boolean) = prefs.edit().putBoolean(key, v).apply()

    private fun openSettings() {
        val keys = arrayOf("private", "tor", "webrtc", "adblock", "javascript", "desktop")
        val labels = arrayOf(
            "🕶 Private mode (history & logins wiped when the app closes)",
            "🧅 Hide my IP with Tor (needs the free Orbot app)",
            "🛡 Block WebRTC IP leak",
            "🚫 Block ads & trackers",
            "⚙ JavaScript (turn off only if a site misbehaves)",
            "🖥 Desktop site",
        )
        val checked = BooleanArray(keys.size) { setting(keys[it]) }
        AlertDialog.Builder(this)
            .setTitle("Browser settings")
            .setMultiChoiceItems(labels, checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Save") { _, _ ->
                val oldTor = setting("tor")
                keys.forEachIndexed { i, k -> put(k, checked[i]) }
                Tabs.list.forEach { configure(it) }
                if (checked[1] != oldTor || (checked[1] && !Tabs.torOn)) applyTor(checked[1]) else web.reload()
            }
            .setNeutralButton("More…") { _, _ -> moreSettings() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun moreSettings() {
        val engines = arrayOf("DuckDuckGo (private)", "Google", "Bing", "Brave Search")
        val items = arrayOf("🔎 Search engine: ${engines[searchIndex()]}", "🧹 Clear all browsing data now", "🧅 Is my IP hidden? (check)")
        AlertDialog.Builder(this).setTitle("More").setItems(items) { _, which ->
            when (which) {
                0 -> AlertDialog.Builder(this).setTitle("Search engine")
                    .setSingleChoiceItems(engines, searchIndex()) { d, i -> prefs.edit().putInt("search", i).apply(); d.dismiss() }
                    .show()
                1 -> { wipeData(); toast("🧹 Cookies, history, cache and saved site data cleared") }
                2 -> go("https://check.torproject.org/")
            }
        }.show()
    }

    private fun searchIndex() = prefs.getInt("search", 0)
    private fun searchUrl(q: String) = when (searchIndex()) {
        1 -> "https://www.google.com/search?q="
        2 -> "https://www.bing.com/search?q="
        3 -> "https://search.brave.com/search?q="
        else -> "https://duckduckgo.com/?q="
    } + Uri.encode(q)

    // ---------- Tor (Orbot) ----------
    /** Sends every browser request through Orbot (Tor) so sites see a Tor address, not the phone's. */
    private fun applyTor(on: Boolean, quiet: Boolean = false) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            if (on) toast("This phone's WebView is too old for Tor — update “Android System WebView” in Play Store")
            Tabs.torOn = false; updateLock(); return
        }
        val pc = ProxyController.getInstance()
        if (!on) {
            pc.clearProxyOverride(onMain, Runnable { Tabs.torOn = false; updateLock(); if (!quiet) { toast("Tor off — sites see your normal IP"); web.reload() } })
            return
        }
        blockAllNetwork() // nothing loads with the real IP while Tor is starting
        // ask Orbot to start, then wait (up to ~25 s) for its proxy
        try {
            sendBroadcast(Intent("org.torproject.android.intent.action.START").setPackage(ORBOT).putExtra("org.torproject.android.intent.extra.PACKAGE_NAME", packageName))
        } catch (e: Exception) { }
        if (!quiet) toast("🧅 Connecting to Tor…")
        Executors.newSingleThreadExecutor().execute {
            var socks = false
            var http = false
            for (i in 0 until 25) {
                socks = portOpen(9050); http = portOpen(8118)
                if (socks || http) break
                Thread.sleep(1000)
            }
            main.post {
                if (isFinishing || isDestroyed) return@post
                if (!socks && !http) {
                    Tabs.torOn = false; updateLock()
                    orbotMissingDialog() // the block above stays: never fall back to the real IP
                    return@post
                }
                val cfg = ProxyConfig.Builder().apply {
                    if (socks) addProxyRule("socks://127.0.0.1:9050")
                    if (http) addProxyRule("127.0.0.1:8118")
                }.build()
                pc.setProxyOverride(cfg, onMain, Runnable {
                    Tabs.torOn = true; updateLock()
                    if (!quiet) { toast("🧅 Tor on — your IP is hidden"); web.reload() }
                })
            }
        }
    }

    /** Points the browser at a closed port so nothing loads (used when Tor is wanted but not running). */
    private fun blockAllNetwork() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return
        ProxyController.getInstance().setProxyOverride(ProxyConfig.Builder().addProxyRule("127.0.0.1:9").build(), onMain, Runnable {})
    }

    private fun orbotMissingDialog() {
        val installed = packageManager.getLaunchIntentForPackage(ORBOT) != null
        AlertDialog.Builder(this)
            .setTitle("🧅 Tor is not running")
            .setMessage(
                (if (installed) "Open Orbot, tap START and wait until it says connected, then come back."
                else "Install the free Orbot app (made by the Tor Project), open it and tap START.") +
                    "\n\nUntil then pages will not load, so your real IP is never shown. Turn Tor off in ⋮ settings to browse normally."
            )
            .setPositiveButton(if (installed) "Open Orbot" else "Install Orbot") { _, _ ->
                try {
                    startActivity(packageManager.getLaunchIntentForPackage(ORBOT)
                        ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$ORBOT")))
                } catch (e: Exception) { toast("Could not open Play Store") }
            }
            .setNeutralButton("Try again") { _, _ -> applyTor(true) }
            .setNegativeButton("Turn Tor off") { _, _ -> put("tor", false); applyTor(false) }
            .show()
    }

    private fun portOpen(port: Int) = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 400); true }
    } catch (e: Exception) { false }

    // ---------- tabs ----------
    private fun newTab(url: String?) {
        val w = WebView(MutableContextWrapper(this))
        configure(w)
        Tabs.list.add(w)
        showTab(Tabs.list.size - 1)
        if (url.isNullOrBlank()) home() else go(url)
    }

    private fun showTab(i: Int) {
        Tabs.current = i.coerceIn(0, Tabs.list.size - 1)
        val w = web
        (w.context as? MutableContextWrapper)?.baseContext = this
        (w.parent as? ViewGroup)?.removeView(w)
        holder.removeAllViews()
        holder.addView(w, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        attachClients(w)
        showUrl(w.url)
        tabsButton.text = "${Tabs.list.size}"
    }

    private fun closeTab(i: Int) {
        val w = Tabs.list.removeAt(i)
        (w.parent as? ViewGroup)?.removeView(w)
        w.destroy()
        if (Tabs.list.isEmpty()) newTab(null) else showTab(minOf(Tabs.current, Tabs.list.size - 1))
    }

    private fun tabsDialog() {
        val names = Tabs.list.mapIndexed { i, w ->
            (if (i == Tabs.current) "▶ " else "") + (w.title?.takeIf { it.isNotBlank() && !it.startsWith("https://sk.home") } ?: "Home")
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Tabs (${Tabs.list.size})")
            .setItems(names) { _, i -> showTab(i) }
            .setPositiveButton("＋ New tab") { _, _ -> newTab(null) }
            .setNeutralButton("Close this tab") { _, _ -> closeTab(Tabs.current) }
            .setNegativeButton("Close all") { _, _ ->
                while (Tabs.list.size > 1) closeTab(Tabs.list.size - 1)
                closeTab(0)
                if (setting("private")) wipeData()
            }
            .show()
    }

    // ---------- one WebView's security settings ----------
    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(w: WebView) {
        w.settings.apply {
            javaScriptEnabled = setting("javascript")
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false // no pop-up windows
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = true
            setGeolocationEnabled(false) // sites never get the GPS location
            builtInZoomControls = true; displayZoomControls = false
            loadWithOverviewMode = true; useWideViewPort = true
            if (Build.VERSION.SDK_INT >= 26) safeBrowsingEnabled = true // Google's phishing / malware check
            userAgentString = if (setting("desktop")) DESKTOP_UA else null // null = phone default
            if (!setting("desktop")) userAgentString = userAgentString.replace("; wv", "") // look like normal Chrome
            cacheMode = if (setting("private")) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(w, false) // stops most cross-site tracking
        }
        // WebRTC can reveal the real IP even behind Tor/VPN: remove it before any page script runs
        Tabs.rtc.remove(w)?.remove()
        if (setting("webrtc") && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            Tabs.rtc[w] = WebViewCompat.addDocumentStartJavaScript(w, NO_WEBRTC, setOf("*"))
        }
    }

    private fun attachClients(w: WebView) {
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean = when (req.url.scheme) {
                "https", "http" -> false
                else -> { toast("Blocked: this page tried to open another app"); true }
            }

            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                val host = req.url.host?.lowercase() ?: return null
                if (prefs.getBoolean("adblock", true) && isBlocked(host)) return EMPTY()
                return null
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                if (view != web) return
                Tabs.fileUrl.remove(view)
                showUrl(url)
                // older WebView without document-start scripts: best effort
                if (setting("webrtc") && !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) view.evaluateJavascript(NO_WEBRTC, null)
            }

            override fun onPageFinished(view: WebView, url: String?) { if (view == web) showUrl(url) }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel() // never continue on a bad certificate
                lock.text = "⚠️"
                toast("⚠️ This site's security certificate is not valid — page blocked")
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                if (view != web) return
                progress.progress = p
                progress.visibility = if (p in 1..99) View.VISIBLE else View.GONE
            }
            override fun onPermissionRequest(request: PermissionRequest) { request.deny() } // no camera / mic
        }
        // a page offered a file (video / audio): remember it so "Download" takes the file itself
        w.setDownloadListener { url, _, _, mime, _ ->
            Tabs.fileUrl[w] = url
            toast("File found ($mime) — tap ⬇ Download")
        }
    }

    // ---------- screen ----------
    private fun buildUi() {
        val dark = Color.parseColor("#111827")
        lock = TextView(this).apply { text = "🔒"; textSize = 18f; setPadding(dp(8), 0, dp(4), 0) }
        address = EditText(this).apply {
            setSingleLine(); textSize = 15f; hint = "Search or type a website"
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            setBackgroundColor(Color.parseColor("#1f2937")); setPadding(dp(10), dp(8), dp(10), dp(8))
            imeOptions = EditorInfo.IME_ACTION_GO
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSelectAllOnFocus(true)
            setOnEditorActionListener { _, id, ev ->
                if (id == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { go(text.toString()); true } else false
            }
        }
        tabsButton = button("1") { tabsDialog() }.apply { textSize = 14f; typeface = Typeface.DEFAULT_BOLD }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(dark); setPadding(dp(4), dp(6), dp(4), dp(6))
            addView(lock)
            addView(address, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(tabsButton)
            addView(button("⋮") { openSettings() })
            addView(button("✕") { finishWith(null) })
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = View.GONE }
        holder = FrameLayout(this)
        val download = Button(this).apply {
            text = "⬇ Download"; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(Color.parseColor("#0284c7"))
            setOnClickListener { finishWith(Tabs.fileUrl[web] ?: web.url) }
        }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(dark); setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(button("◀") { if (web.canGoBack()) web.goBack() })
            addView(button("▶") { if (web.canGoForward()) web.goForward() })
            addView(button("⟳") { web.reload() })
            addView(button("🏠") { home() })
            addView(download, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(dark)
            addView(top, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, dp(3)))
            addView(holder, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(bottom, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        // keep the bars clear of the status / navigation bar and keyboard
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        setContentView(root)
    }

    private fun showUrl(url: String?) {
        if (url == null || url.startsWith("data:") || url == "about:blank" || url.startsWith("https://sk.home")) {
            address.setText(""); updateLock(home = true); return
        }
        if (!address.hasFocus()) address.setText(url)
        updateLock()
    }

    private fun updateLock(home: Boolean = false) {
        if (!::lock.isInitialized) return
        val url = Tabs.list.getOrNull(Tabs.current)?.url ?: ""
        lock.text = when {
            Tabs.torOn -> "🧅"
            home || url.startsWith("https://sk.home") || url.isEmpty() -> "🏠"
            url.startsWith("https://") -> "🔒"
            else -> "⚠️"
        }
    }

    private fun go(input: String) {
        val t = input.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("https://") -> t
            t.startsWith("http://") -> "https://" + t.removePrefix("http://") // always try the secure version
            !t.contains(' ') && t.contains('.') -> "https://$t"
            else -> searchUrl(t)
        }
        address.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(address.windowToken, 0)
        web.loadUrl(url)
    }

    private fun home() {
        val sites = listOf(
            "YouTube" to "https://m.youtube.com", "Facebook" to "https://m.facebook.com/watch",
            "Instagram" to "https://www.instagram.com", "TikTok" to "https://www.tiktok.com",
            "X / Twitter" to "https://x.com", "Vimeo" to "https://vimeo.com",
            "Dailymotion" to "https://www.dailymotion.com", "SoundCloud" to "https://m.soundcloud.com",
        )
        val links = sites.joinToString("") { (n, u) -> "<a href=\"$u\">$n</a>" }
        val tor = if (Tabs.torOn) "<p>🧅 <b>Tor is on</b> — websites cannot see your real IP.</p>" else ""
        val html = """<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
            <style>body{background:#0f172a;color:#e2e8f0;font-family:sans-serif;padding:18px}
            h2{margin:6px 0}p{color:#94a3b8}b{color:#e2e8f0}a{display:inline-block;margin:6px;padding:14px 16px;border-radius:12px;
            background:#1e293b;color:#e2e8f0;text-decoration:none;font-size:16px}</style>
            <h2>🔒 SK Secure Browser</h2>$tor<p>Open a video, then tap <b>⬇ Download</b> at the bottom.
            Ads &amp; trackers are blocked, dangerous sites are stopped and your GPS location is never shared.
            Settings: <b>⋮</b> at the top.</p>$links"""
        web.loadDataWithBaseURL("https://sk.home/", html, "text/html", "utf-8", null)
    }

    private fun finishWith(url: String?) {
        setResult(RESULT_OK, Intent().apply {
            if (url != null && url.startsWith("http") && !url.startsWith("https://sk.home")) putExtra("url", url)
            putExtra("title", web.title)
        })
        finish()
    }

    private fun wipeData() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        Tabs.list.forEach { it.clearCache(true); it.clearFormData() }
        if (Tabs.list.isEmpty()) WebView(this).apply { clearCache(true); destroy() }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else finishWith(null)
    }

    override fun onDestroy() {
        // tabs live on (pages stay open) until the app itself is closed
        Tabs.list.forEach { w ->
            (w.parent as? ViewGroup)?.removeView(w)
            (w.context as? MutableContextWrapper)?.baseContext = applicationContext
        }
        super.onDestroy()
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 17f; setTextColor(Color.WHITE); setBackgroundColor(Color.TRANSPARENT)
        minWidth = dp(42); minimumWidth = dp(42); setPadding(dp(6), 0, dp(6), 0)
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** Open tabs, kept while the app process lives. */
    object Tabs {
        val list = mutableListOf<WebView>()
        var current = 0
        var started = false
        var torOn = false
        val rtc = HashMap<WebView, ScriptHandler>()
        val fileUrl = HashMap<WebView, String>()
    }

    companion object {
        private const val ORBOT = "org.torproject.android"
        private val DEFAULT_ON = setOf("private", "webrtc", "adblock", "javascript")
        private const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private fun EMPTY() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

        private const val NO_WEBRTC = """(function(){try{
            ['RTCPeerConnection','webkitRTCPeerConnection','RTCDataChannel','RTCSessionDescription','RTCIceCandidate','RTCRtpSender','RTCRtpReceiver']
            .forEach(function(k){try{Object.defineProperty(window,k,{value:undefined,writable:false,configurable:false});}catch(e){}});
            if(navigator.mediaDevices){try{Object.defineProperty(navigator.mediaDevices,'getUserMedia',{value:function(){return Promise.reject(new Error('blocked'));}});}catch(e){}}
        }catch(e){}})();"""

        // well-known ad, pop-up and tracking networks (the host itself or any sub-domain)
        private val BLOCKED = setOf(
            "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
            "google-analytics.com", "googletagservices.com", "amazon-adsystem.com", "adnxs.com", "criteo.com",
            "criteo.net", "taboola.com", "outbrain.com", "scorecardresearch.com", "quantserve.com", "moatads.com",
            "pubmatic.com", "rubiconproject.com", "openx.net", "casalemedia.com", "advertising.com", "zedo.com",
            "popads.net", "popcash.net", "propellerads.com", "exoclick.com", "adsterra.com", "mgid.com",
            "revcontent.com", "yieldmo.com", "adform.net", "smartadserver.com", "bidswitch.net", "33across.com",
            "hotjar.com", "mouseflow.com", "onclickads.net", "adcash.com", "trafficjunky.net", "juicyads.com",
            "clickadu.com", "hilltopads.net",
        )

        fun isBlocked(host: String): Boolean {
            var h = host
            while (true) {
                if (h in BLOCKED) return true
                val dot = h.indexOf('.')
                if (dot < 0) return false
                h = h.substring(dot + 1)
            }
        }
    }
}
