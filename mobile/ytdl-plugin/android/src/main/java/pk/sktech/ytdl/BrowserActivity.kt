package pk.sktech.ytdl

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.speech.RecognizerIntent
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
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
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.ScriptHandler
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * SK Secure Browser.
 * - Tabs are remembered (also after the app restarts); incognito tabs keep nothing.
 * - History, bookmarks and saved logins stay only inside this app. Passwords are encrypted with a
 *   key in the phone's Keystore, are filled only on the same site, and the list opens only after
 *   the phone's screen lock is confirmed.
 * - Safe Browsing, ad/tracker blocking, no jumps to other apps, HTTPS upgrade, bad certificates
 *   refused, WebRTC IP-leak block, optional Tor (through Orbot), voice search, themes,
 *   desktop site per tab. "⬇ Download" sends the open page (or a file it offered) to SK Downloader.
 */
class BrowserActivity : Activity() {
    class Tab(val web: WebView, val incognito: Boolean, var desktop: Boolean) {
        var loaded = false
        var pending: String? = null
        var googleContinue: String? = null
        var googleTries = 0 // Google sign-in refused: 1 = retried with another browser name
        val url: String?
            get() = if (!loaded) pending?.takeIf { it.isNotBlank() }
            else web.url?.takeIf { it.startsWith("http") && !it.startsWith(HOME) }
    }

    private lateinit var root: LinearLayout
    private lateinit var top: LinearLayout
    private lateinit var bottom: LinearLayout
    private lateinit var holder: FrameLayout
    private lateinit var fullBox: FrameLayout
    private lateinit var address: EditText
    private lateinit var lock: TextView
    private lateinit var tabsButton: Button
    private lateinit var stripBar: LinearLayout
    private lateinit var strip: LinearLayout
    private lateinit var stripScroll: HorizontalScrollView
    private val stripRedraw = Runnable { renderStrip() }
    private lateinit var keyButton: Button
    private lateinit var progress: ProgressBar
    private val chrome = mutableListOf<TextView>()
    private val prefs by lazy { getSharedPreferences("sk_browser", Context.MODE_PRIVATE) }
    private val store by lazy { BrowserStore(this) }
    private val main = Handler(Looper.getMainLooper())
    private val onMain = Executor { r -> main.post(r) }
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var lastOffer = ""

    private val tab: Tab get() = Tabs.list[Tabs.current]
    private val web: WebView get() = tab.web

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Tabs.host = this
        loadBlocklist(applicationContext)
        buildUi()
        if (!Tabs.started) {
            Tabs.started = true
            if (setting("private")) wipeData()
            dropIncognitoProfile() // anything an incognito tab left behind
        }
        if (setting("tor") && !Tabs.torOn) applyTor(true, quiet = true)
        else if (!setting("tor") && Tabs.torOn) applyTor(false, quiet = true)
        val extra = intent.getStringExtra("url")
        if (Tabs.list.isEmpty()) {
            val (saved, index) = if (setting("private")) emptyList<BrowserStore.SavedTab>() to 0 else store.savedTabs()
            saved.forEach { s -> Tabs.list.add(makeTab(false, s.desktop).apply { pending = s.url }) }
            if (!extra.isNullOrBlank() || Tabs.list.isEmpty()) newTab(extra, false) else showTab(index)
        } else {
            Tabs.list.forEach { attachClients(it) }
            showTab(Tabs.current)
            if (!extra.isNullOrBlank()) newTab(extra, tab.incognito)
        }
    }

    // ---------- settings ----------
    private fun setting(key: String) = prefs.getBoolean(key, key in DEFAULT_ON)
    private fun put(key: String, v: Boolean) = prefs.edit().putBoolean(key, v).apply()
    private fun onOff(b: Boolean) = if (b) "ON" else "OFF"

    private fun dlg() = AlertDialog.Builder(
        this, if (isDark()) android.R.style.Theme_DeviceDefault_Dialog_Alert else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
    )

    private fun menu() {
        val t = tab
        val marked = store.isBookmarked(t.url)
        val items: List<Pair<String, () -> Unit>> = listOf(
            "＋ New tab" to { newTab(null, false) },
            "🕶 New incognito tab" to { newTab(null, true) },
            (if (marked) "★ Remove bookmark" else "☆ Bookmark this page") to { toggleBookmark() },
            "📑 Bookmarks" to { bookmarksDialog() },
            "🕘 History" to { historyDialog("") },
            "🔑 Saved passwords" to { openPasswords() },
            "🖥 Desktop site (this tab): ${onOff(t.desktop)}" to {
                t.desktop = !t.desktop; configure(t); t.web.reload(); saveTabs()
            },
            "🎨 Browser theme: ${THEMES[themeIndex()]}" to { themeDialog() },
            "🌙 Dark mode for websites: ${onOff(setting("darkweb"))}" to {
                put("darkweb", !setting("darkweb")); Tabs.list.forEach { configure(it) }
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) toast("Update “Android System WebView” in Play Store for this")
            },
            "🎤 Voice search" to { voice() },
            "⚙ Privacy & security settings" to { openSettings() },
        )
        dlg().setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.show()
    }

    private fun openSettings() {
        val keys = arrayOf("private", "tor", "webrtc", "adblock", "javascript", "passwords", "desktop")
        val labels = arrayOf(
            "🧹 Clear cookies & history every time the app closes",
            "🧅 Hide my IP with Tor (needs the free Orbot app)",
            "🛡 Block WebRTC IP leak",
            "🚫 Block ads, pop-ups & trackers (${Tabs.blocked} blocked so far)",
            "⚙ JavaScript (turn off only if a site misbehaves)",
            "🔑 Offer to save passwords",
            "🖥 Desktop site for new tabs",
        )
        val checked = BooleanArray(keys.size) { setting(keys[it]) }
        dlg().setTitle("Privacy & security")
            .setMultiChoiceItems(labels, checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Save") { _, _ ->
                val oldTor = setting("tor")
                keys.forEachIndexed { i, k -> put(k, checked[i]) }
                Tabs.list.forEach { configure(it) }
                saveTabs()
                if (checked[1] != oldTor || (checked[1] && !Tabs.torOn)) applyTor(checked[1]) else web.reload()
            }
            .setNeutralButton("More…") { _, _ -> moreSettings() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun moreSettings() {
        val engines = arrayOf("DuckDuckGo (private)", "Google", "Bing", "Brave Search")
        val linkModes = arrayOf("Ask every time", "Always in a new tab", "Always in the same tab")
        val voiceNames = VOICE_LANGS.map { it.first }.toTypedArray()
        val items = arrayOf(
            "🔎 Search engine: ${engines[searchIndex()]}",
            "🔗 Links that open a new window: ${linkModes[prefs.getInt("linkMode", 0)]}",
            "🎤 Voice language: ${voiceNames[voiceIndex()]}",
            "🧹 Clear browsing data…",
            "🧅 Is my IP hidden? (check)",
        )
        dlg().setTitle("More").setItems(items) { _, which ->
            when (which) {
                0 -> dlg().setTitle("Search engine")
                    .setSingleChoiceItems(engines, searchIndex()) { d, i -> prefs.edit().putInt("search", i).apply(); d.dismiss() }.show()
                1 -> dlg().setTitle("Open new-window links")
                    .setSingleChoiceItems(linkModes, prefs.getInt("linkMode", 0)) { d, i -> prefs.edit().putInt("linkMode", i).apply(); d.dismiss() }.show()
                2 -> dlg().setTitle("Voice language")
                    .setSingleChoiceItems(voiceNames, voiceIndex()) { d, i -> prefs.edit().putInt("voiceLang", i).apply(); d.dismiss() }.show()
                3 -> clearDataDialog()
                4 -> go("https://check.torproject.org/")
            }
        }.show()
    }

    private fun clearDataDialog() {
        val labels = arrayOf("🕘 History", "🍪 Cookies, site logins & cache", "🔑 Saved passwords", "📑 Bookmarks")
        val checked = booleanArrayOf(true, true, false, false)
        dlg().setTitle("Clear browsing data")
            .setMultiChoiceItems(labels, checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Clear") { _, _ ->
                if (checked[0]) store.clearHistory()
                if (checked[1]) wipeData()
                if (checked[2]) store.deleteAllLogins()
                if (checked[3]) store.clearBookmarks()
                updateKey(); toast("🧹 Cleared")
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun searchIndex() = prefs.getInt("search", 0)
    private fun searchUrl(q: String) = when (searchIndex()) {
        1 -> "https://www.google.com/search?q="
        2 -> "https://www.bing.com/search?q="
        3 -> "https://search.brave.com/search?q="
        else -> "https://duckduckgo.com/?q="
    } + Uri.encode(q)

    // ---------- theme ----------
    private fun themeIndex() = prefs.getInt("theme", 0)

    private fun isDark() = when (themeIndex()) {
        1 -> false
        2 -> true
        else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    private fun themeDialog() {
        dlg().setTitle("Browser theme").setSingleChoiceItems(THEMES, themeIndex()) { d, i ->
            prefs.edit().putInt("theme", i).apply(); d.dismiss()
            applyColors(); if (tab.url == null) home(tab)
        }.show()
    }

    private fun applyColors() {
        if (!::root.isInitialized) return
        val incog = Tabs.list.getOrNull(Tabs.current)?.incognito == true
        val dark = isDark()
        val bar = Color.parseColor(when { incog -> "#2e1065"; dark -> "#111827"; else -> "#f1f5f9" })
        val field = Color.parseColor(when { incog -> "#4c1d95"; dark -> "#1f2937"; else -> "#ffffff" })
        val fg = if (incog || dark) Color.WHITE else Color.parseColor("#0f172a")
        root.setBackgroundColor(bar); top.setBackgroundColor(bar); bottom.setBackgroundColor(bar); stripBar.setBackgroundColor(bar)
        renderStrip()
        address.setBackgroundColor(field); address.setTextColor(fg)
        address.hint = if (incog) "🕶 Incognito — search or type a website" else "Search or type a website"
        chrome.forEach { it.setTextColor(fg) }
        if (Build.VERSION.SDK_INT >= 30) {
            val light = !incog && !dark
            window.insetsController?.setSystemBarsAppearance(
                if (light) WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS else 0,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (themeIndex() == 0) { applyColors(); if (Tabs.list.isNotEmpty() && tab.url == null) home(tab) }
    }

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
        dlg()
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
    private fun multiProfile() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    private fun makeTab(incognito: Boolean, desktop: Boolean): Tab {
        val w = WebView(MutableContextWrapper(this))
        if (incognito && multiProfile()) {
            // its own cookie jar / storage / cache, deleted when the last incognito tab closes
            ProfileStore.getInstance().getOrCreateProfile(INCOGNITO)
            WebViewCompat.setProfile(w, INCOGNITO)
        }
        val t = Tab(w, incognito, desktop)
        configure(t)
        if (!incognito) watchLogins(w)
        attachClients(t)
        return t
    }

    private fun newTab(url: String?, incognito: Boolean) {
        if (incognito && !multiProfile() && !Tabs.warnedIncognito) {
            Tabs.warnedIncognito = true
            toast("Incognito tab: no history is kept. Update “Android System WebView” for fully separate cookies.")
        }
        val t = makeTab(incognito, setting("desktop"))
        t.loaded = true
        Tabs.list.add(t)
        showTab(Tabs.list.size - 1)
        if (url.isNullOrBlank()) home(t) else go(url)
        saveTabs()
    }

    private fun showTab(i: Int) {
        Tabs.current = i.coerceIn(0, Tabs.list.size - 1)
        val t = tab
        val w = t.web
        (w.context as? MutableContextWrapper)?.baseContext = this
        (w.parent as? ViewGroup)?.removeView(w)
        holder.removeAllViews()
        holder.addView(w, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        attachClients(t)
        if (!t.loaded) {
            t.loaded = true
            val p = t.pending
            t.pending = null
            if (p.isNullOrBlank()) home(t) else w.loadUrl(p)
        }
        applyColors()
        showUrl(w.url)
        tabsButton.text = "${Tabs.list.size}"
        renderStrip()
        saveTabs()
    }

    private fun closeTab(i: Int) {
        val t = Tabs.list.removeAt(i)
        destroyTab(t)
        if (t.incognito && Tabs.list.none { it.incognito }) main.postDelayed({ dropIncognitoProfile() }, 600)
        if (Tabs.list.isEmpty()) newTab(null, false)
        else showTab(if (i < Tabs.current) Tabs.current - 1 else minOf(Tabs.current, Tabs.list.size - 1))
    }

    private fun closeAllTabs() {
        Tabs.list.toList().forEach { destroyTab(it) }
        Tabs.list.clear()
        main.postDelayed({ dropIncognitoProfile() }, 600)
        if (setting("private")) wipeData()
        newTab(null, false)
    }

    private fun destroyTab(t: Tab) {
        (t.web.parent as? ViewGroup)?.removeView(t.web)
        Tabs.rtc.remove(t.web)
        Tabs.ads.remove(t.web)
        Tabs.fileUrl.remove(t.web)
        t.web.destroy()
    }

    private fun dropIncognitoProfile() {
        if (!multiProfile() || Tabs.list.any { it.incognito }) return
        try {
            val ps = ProfileStore.getInstance()
            ps.getProfile(INCOGNITO)?.let { p -> p.cookieManager.removeAllCookies(null); p.webStorage.deleteAllData() }
            ps.deleteProfile(INCOGNITO)
        } catch (e: Exception) { }
    }

    private fun tabTitle(t: Tab): String {
        if (!t.loaded) return t.pending?.takeIf { it.isNotBlank() }?.let { Uri.parse(it).host } ?: "Home"
        return t.web.title?.takeIf { it.isNotBlank() && !it.startsWith(HOME) && t.url != null } ?: "Home"
    }

    private fun refreshStrip() { main.removeCallbacks(stripRedraw); main.postDelayed(stripRedraw, 150) }

    /** Chrome-style row of tabs at the top: tap = open, ✕ = close, long-press = list of all tabs. */
    private fun renderStrip() {
        if (!::strip.isInitialized) return
        strip.removeAllViews()
        val dark = isDark()
        Tabs.list.forEachIndexed { i, t ->
            val cur = i == Tabs.current
            val bg = when {
                t.incognito && cur -> "#6d28d9"; t.incognito -> "#3b0764"
                cur && dark -> "#374151"; cur -> "#ffffff"; dark -> "#1f2937"; else -> "#e2e8f0"
            }
            val fg = if (t.incognito || dark) Color.WHITE else Color.parseColor("#0f172a")
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat(); setColor(Color.parseColor(bg))
                    if (cur) setStroke(dp(2), Color.parseColor("#0284c7"))
                }
                setPadding(dp(10), 0, 0, 0)
                setOnClickListener { val n = Tabs.list.indexOf(t); if (n >= 0 && n != Tabs.current) showTab(n) }
                setOnLongClickListener { tabsDialog(); true }
            }
            chip.addView(TextView(this).apply {
                text = (if (t.incognito) "🕶 " else "") + tabTitle(t)
                setSingleLine(); ellipsize = TextUtils.TruncateAt.END; maxWidth = dp(130); minWidth = dp(48)
                textSize = 13f; setTextColor(fg); if (cur) typeface = Typeface.DEFAULT_BOLD
            })
            chip.addView(TextView(this).apply {
                text = "✕"; textSize = 13f; setTextColor(fg); setPadding(dp(8), dp(6), dp(8), dp(6))
                contentDescription = "Close tab"
                setOnClickListener { val n = Tabs.list.indexOf(t); if (n >= 0) closeTab(n) }
            })
            strip.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, dp(34)).apply { marginEnd = dp(6) })
        }
        strip.post { strip.getChildAt(Tabs.current)?.let { c -> stripScroll.smoothScrollTo(maxOf(0, c.left - dp(40)), 0) } }
    }

    private fun tabsDialog() {
        val names = Tabs.list.mapIndexed { i, t ->
            (if (i == Tabs.current) "▶ " else "") + (if (t.incognito) "🕶 " else "") + tabTitle(t)
        } + "✖ Close all tabs"
        dlg().setTitle("Tabs (${Tabs.list.size})")
            .setItems(names.toTypedArray()) { _, i -> if (i == Tabs.list.size) closeAllTabs() else showTab(i) }
            .setPositiveButton("＋ New tab") { _, _ -> newTab(null, false) }
            .setNeutralButton("🕶 Incognito") { _, _ -> newTab(null, true) }
            .setNegativeButton("Close this tab") { _, _ -> closeTab(Tabs.current) }
            .show()
    }

    private fun saveTabs() {
        if (setting("private")) { store.saveTabs(emptyList(), 0); return }
        val normal = Tabs.list.filter { !it.incognito }
        val index = normal.indexOf(Tabs.list.getOrNull(Tabs.current)).coerceAtLeast(0)
        store.saveTabs(normal.map { BrowserStore.SavedTab(it.url ?: "", it.desktop) }, index)
    }

    // ---------- one WebView's settings ----------
    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(t: Tab) {
        val w = t.web
        w.settings.apply {
            javaScriptEnabled = setting("javascript")
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false // pop-ups without a tap are blocked
            setSupportMultipleWindows(true) // "open in new window" links come to onCreateWindow (we ask)
            mediaPlaybackRequiresUserGesture = true
            setGeolocationEnabled(false) // sites never get the GPS location
            builtInZoomControls = true; displayZoomControls = false
            loadWithOverviewMode = true; useWideViewPort = true
            if (Build.VERSION.SDK_INT >= 26) safeBrowsingEnabled = true // Google's phishing / malware check
            userAgentString = if (t.desktop) DESKTOP_UA else null // null = phone default
            if (!t.desktop) userAgentString = userAgentString.replace("; wv", "").replace("Version/4.0 ", "") // look like normal Chrome
            cacheMode = if (setting("private") || (t.incognito && !multiProfile())) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(w.settings, setting("darkweb"))
        }
        lookLikeChrome(w.settings)
        try {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(w, false) // stops most cross-site tracking
        } catch (e: Exception) { }
        // WebRTC can reveal the real IP even behind Tor/VPN: remove it before any page script runs
        Tabs.rtc.remove(w)?.remove()
        if (setting("webrtc") && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            Tabs.rtc[w] = WebViewCompat.addDocumentStartJavaScript(w, NO_WEBRTC, setOf("*"))
        }
        // ad boxes hidden, ad pop-ups stopped, YouTube ads skipped (before any page script runs)
        Tabs.ads.remove(w)?.remove()
        if (prefs.getBoolean("adblock", true) && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            Tabs.ads[w] = WebViewCompat.addDocumentStartJavaScript(w, AD_JS, setOf("*"))
        }
    }

    /** Google refuses sign-in from in-app browsers ("This browser or app may not be secure"). It spots
     *  them by the app-name header and the "Android WebView" brand, so both are hidden here. */
    private fun lookLikeChrome(s: WebSettings) {
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST))
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(s, emptySet())
            if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                val m = WebSettingsCompat.getUserAgentMetadata(s)
                val brands = m.brandVersionList.map { b ->
                    if (b.brand.contains("WebView", ignoreCase = true))
                        UserAgentMetadata.BrandVersion.Builder().setBrand("Google Chrome")
                            .setMajorVersion(b.majorVersion).setFullVersion(b.fullVersion).build()
                    else b
                }
                WebSettingsCompat.setUserAgentMetadata(s, UserAgentMetadata.Builder(m).setBrandVersionList(brands).build())
            }
        } catch (e: Throwable) { }
    }

    /** Google often refuses sign-in inside an app's own browser ("This browser or app may not be
     *  secure"). First try again presenting as Firefox; if Google still refuses, offer Chrome. */
    private fun checkGoogleRefused(view: WebView) {
        view.evaluateJavascript("(function(){var t=document.body?document.body.innerText:'';return /may not be secure|rejected/i.test(t+' '+location.pathname)})()") { r ->
            if (r != "true") return@evaluateJavascript
            val t = tabOf(view) ?: return@evaluateJavascript
            if (t.googleTries == 0 && !t.desktop) {
                t.googleTries = 1
                view.settings.userAgentString = FIREFOX_UA
                toast("Google refused — trying again…")
                view.loadUrl("https://accounts.google.com/ServiceLogin?continue=" + Uri.encode(t.googleContinue ?: "https://www.google.com/"))
            } else if (t.googleTries < 2) { // show it once per tab
                t.googleTries = 2
                dlg().setTitle("Google sign-in blocked")
                    .setMessage("Google does not allow signing in from browsers built into apps. Sign in with Chrome instead.\n\nFor downloading, sign-in is usually not needed.")
                    .setPositiveButton("Open in Chrome") { _, _ ->
                        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(t.googleContinue ?: "https://accounts.google.com/"))) } catch (e: Exception) { toast("No other browser found") }
                    }
                    .setNegativeButton("Close", null).show()
            }
        }
    }

    private fun tabOf(view: WebView) = Tabs.list.firstOrNull { it.web == view }

    private fun attachClients(t: Tab) {
        val w = t.web
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean = when (req.url.scheme) {
                "https", "http" -> false
                else -> { toast("Blocked: this page tried to open another app"); true }
            }

            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                val host = req.url.host?.lowercase() ?: return null
                if (prefs.getBoolean("adblock", true) && isBlocked(host)) { Tabs.blocked++; return EMPTY() }
                return null
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                Tabs.fileUrl.remove(view)
                refreshStrip()
                Uri.parse(url ?: "").let { u ->
                    if (u.host == "accounts.google.com") u.getQueryParameter("continue")?.let { c -> tabOf(view)?.googleContinue = c }
                }
                if (view != web) return
                showUrl(url)
                // older WebView without document-start scripts: best effort
                if (setting("webrtc") && !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) view.evaluateJavascript(NO_WEBRTC, null)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                remember(view, url)
                if (view == web) showUrl(url)
                if (Uri.parse(url ?: "").host == "accounts.google.com") checkGoogleRefused(view)
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel() // never continue on a bad certificate
                if (view == web) lock.text = "⚠️"
                toast("⚠️ This site's security certificate is not valid — page blocked")
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                if (view != web) return
                progress.progress = p
                progress.visibility = if (p in 1..99) View.VISIBLE else View.GONE
            }

            override fun onReceivedTitle(view: WebView, title: String?) { remember(view, view.url); refreshStrip() }

            override fun onPermissionRequest(request: PermissionRequest) { request.deny() } // no camera / mic

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                if (!isUserGesture) { toast("🚫 Pop-up blocked"); return false }
                val from = tabOf(view) ?: return false
                // a throw-away WebView only to learn the address, then we ask where to open it
                val temp = WebView(this@BrowserActivity)
                if (from.incognito && multiProfile()) WebViewCompat.setProfile(temp, INCOGNITO)
                temp.webViewClient = object : WebViewClient() {
                    var done = false
                    fun take(u: String?): Boolean {
                        if (done || u.isNullOrBlank() || u == "about:blank") return false
                        done = true
                        if (prefs.getBoolean("adblock", true) && isBlocked(Uri.parse(u).host?.lowercase() ?: "")) {
                            Tabs.blocked++
                            main.post { temp.stopLoading(); temp.destroy(); toast("🚫 Ad pop-up blocked") }
                            return true
                        }
                        main.post { temp.stopLoading(); temp.destroy(); askOpen(u, from) }
                        return true
                    }
                    override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean { take(req.url.toString()); return true }
                    override fun onPageStarted(v: WebView, url: String?, favicon: android.graphics.Bitmap?) { if (take(url)) v.stopLoading() }
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = temp
                resultMsg.sendToTarget()
                return true
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) { showFull(view, callback) }
            override fun onHideCustomView() { hideFull() }
        }
        // a page offered a file (video / audio): remember it so "Download" takes the file itself
        w.setDownloadListener { url, _, _, mime, _ ->
            Tabs.fileUrl[w] = url
            toast("File found ($mime) — tap ⬇ Download")
        }
        // long-press a link: open in new / incognito tab, copy, download
        w.setOnLongClickListener {
            val r = w.hitTestResult
            when (r.type) {
                WebView.HitTestResult.SRC_ANCHOR_TYPE -> { linkMenu(r.extra, t); true }
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                    val h = Handler(Looper.getMainLooper(), Handler.Callback { m -> linkMenu(m.data.getString("url"), t); true })
                    w.requestFocusNodeHref(h.obtainMessage()); true
                }
                else -> false
            }
        }
    }

    private fun remember(view: WebView, url: String?) {
        val t = tabOf(view) ?: return
        if (url == null || t.incognito || setting("private") || url.startsWith(HOME)) return
        store.addVisit(url, view.title)
        if (view == web) saveTabs()
    }

    private fun askOpen(url: String, from: Tab) {
        if (!url.startsWith("http")) { toast("Blocked: this link tried to open another app"); return }
        when (prefs.getInt("linkMode", 0)) {
            1 -> newTab(url, from.incognito)
            2 -> from.web.loadUrl(url)
            else -> dlg().setTitle("Open link").setMessage(url)
                .setPositiveButton("New tab") { _, _ -> newTab(url, from.incognito) }
                .setNeutralButton("This tab") { _, _ -> from.web.loadUrl(url) }
                .setNegativeButton("Cancel", null).show()
        }
    }

    private fun linkMenu(url: String?, from: Tab) {
        if (url.isNullOrBlank() || !url.startsWith("http")) return
        val items: List<Pair<String, () -> Unit>> = listOf(
            "Open in new tab" to { newTab(url, from.incognito) },
            "🕶 Open in incognito tab" to { newTab(url, true) },
            "Open here" to { from.web.loadUrl(url) },
            "📋 Copy link" to {
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("link", url))
                toast("Link copied")
            },
            "⬇ Download this link" to { finishWith(url) },
        )
        dlg().setTitle(url).setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.show()
    }

    // ---------- full-screen video ----------
    private fun showFull(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (customView != null) { callback.onCustomViewHidden(); return }
        customView = view; customCallback = callback
        fullBox.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        fullBox.visibility = View.VISIBLE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    private fun hideFull() {
        val v = customView ?: return
        fullBox.removeView(v); fullBox.visibility = View.GONE
        customView = null
        customCallback?.onCustomViewHidden(); customCallback = null
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.show(WindowInsets.Type.systemBars())
        else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = 0
        }
    }

    // ---------- saved logins ----------
    private fun watchLogins(w: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        // the page can only *offer* a login it just submitted; it can never read saved ones
        WebViewCompat.addWebMessageListener(w, "SKPass", setOf("*"), WebViewCompat.WebMessageListener { view, msg, origin, isMainFrame, _ ->
            Tabs.host?.offerSave(view, msg.data, origin, isMainFrame)
        })
        WebViewCompat.addDocumentStartJavaScript(w, LOGIN_JS, setOf("*"))
    }

    private fun offerSave(view: WebView, data: String?, origin: Uri, mainFrame: Boolean) {
        val t = tabOf(view) ?: return
        if (t.incognito || !mainFrame || origin.scheme != "https" || !setting("passwords") || data == null) return
        val host = origin.host ?: return
        val j = try { JSONObject(data) } catch (e: Exception) { return }
        val user = j.optString("u").trim().take(200)
        val pass = j.optString("p")
        if (pass.isEmpty() || pass.length > 500 || store.neverSave(host)) return
        val key = "$host\n$user\n${pass.hashCode()}"
        if (key == lastOffer) return
        lastOffer = key
        val saved = store.loginsFor(host)
        if (saved.any { it.user == user && it.pass == pass }) return
        val update = saved.any { it.user == user }
        dlg().setTitle(if (update) "🔑 Update saved password?" else "🔑 Save password?")
            .setMessage("$host\n${user.ifEmpty { "(no username)" }}\n\nKept only inside this app on this phone, encrypted. Never shared or uploaded.")
            .setPositiveButton(if (update) "Update" else "Save") { _, _ ->
                store.saveLogin(BrowserStore.Login(host, user, pass)); updateKey(); toast("🔑 Saved")
            }
            .setNeutralButton("Never for this site") { _, _ -> store.addNeverSave(host) }
            .setNegativeButton("Not now", null).show()
    }

    private fun pageHost(): String? {
        val u = Uri.parse(web.url ?: return null)
        return if (u.scheme == "https" && !tab.incognito) u.host else null
    }

    private fun updateKey() {
        if (!::keyButton.isInitialized || Tabs.list.isEmpty()) return
        val h = pageHost()
        keyButton.visibility = if (h != null && h in store.loginHosts()) View.VISIBLE else View.GONE
    }

    private fun fillDialog() {
        val host = pageHost() ?: return
        val list = store.loginsFor(host)
        if (list.isEmpty()) { updateKey(); return }
        if (list.size == 1) { fill(list[0]); return }
        dlg().setTitle("🔑 Log in as").setItems(list.map { it.user.ifEmpty { "(no username)" } }.toTypedArray()) { _, i -> fill(list[i]) }.show()
    }

    private fun fill(l: BrowserStore.Login) {
        if (pageHost() != l.host) return // only ever on the same site it was saved for
        web.evaluateJavascript("($FILL_JS)(${JSONObject.quote(l.user)},${JSONObject.quote(l.pass)})") { r ->
            if (r != "true") toast("No login box found on this page")
        }
    }

    private fun openPasswords() {
        val km = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        if (km.isDeviceSecure) {
            @Suppress("DEPRECATION")
            val i = km.createConfirmDeviceCredentialIntent("🔑 Saved passwords", "Unlock to see your saved passwords")
            if (i != null) { startActivityForResult(i, REQ_UNLOCK); return }
        }
        dlg().setTitle("🔑 Saved passwords")
            .setMessage("This phone has no screen lock, so anyone holding it could open these. Set a PIN / fingerprint in phone Settings for better safety.")
            .setPositiveButton("Show anyway") { _, _ -> passwordList() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun passwordList() {
        val list = store.logins()
        if (list.isEmpty()) { toast("No saved passwords yet — log in to a site and tap Save"); return }
        dlg().setTitle("🔑 Saved passwords (${list.size})")
            .setItems(list.map { "${it.host}\n${it.user.ifEmpty { "(no username)" }}" }.toTypedArray()) { _, i -> loginDetail(list[i]) }
            .setNeutralButton("Delete all") { _, _ ->
                dlg().setMessage("Delete all saved passwords?")
                    .setPositiveButton("Delete") { _, _ -> store.deleteAllLogins(); updateKey(); toast("Deleted") }
                    .setNegativeButton("Cancel", null).show()
            }
            .setNegativeButton("Close", null).show()
    }

    private fun loginDetail(l: BrowserStore.Login) {
        dlg().setTitle(l.host).setMessage("Username: ${l.user.ifEmpty { "(none)" }}\nPassword: ••••••••")
            .setPositiveButton("Show password") { _, _ ->
                dlg().setTitle(l.host).setMessage("Username: ${l.user.ifEmpty { "(none)" }}\nPassword: ${l.pass}")
                    .setPositiveButton("OK") { _, _ -> passwordList() }.show()
            }
            .setNeutralButton("Delete") { _, _ -> store.deleteLogin(l); updateKey(); toast("Deleted"); passwordList() }
            .setNegativeButton("Back") { _, _ -> passwordList() }.show()
    }

    // ---------- history & bookmarks ----------
    private fun historyDialog(filter: String) {
        val all = store.history()
        val items = (if (filter.isBlank()) all else all.filter { it.title.contains(filter, true) || it.url.contains(filter, true) }).take(300)
        val fmt = SimpleDateFormat("d MMM, h:mm a", Locale.getDefault())
        val b = dlg().setTitle(if (filter.isBlank()) "🕘 History" else "🕘 “$filter”")
        if (items.isEmpty()) b.setMessage(if (filter.isBlank()) "No history yet." else "Nothing found.")
        else b.setItems(items.map { "${it.title.take(70)}\n${Uri.parse(it.url).host} · ${fmt.format(Date(it.time))}" }.toTypedArray()) { _, i ->
            web.loadUrl(items[i].url)
        }
        b.setPositiveButton("🔍 Search") { _, _ -> prompt("Search history", filter) { historyDialog(it) } }
            .setNeutralButton("Clear history") { _, _ ->
                dlg().setMessage("Delete all browsing history?")
                    .setPositiveButton("Delete") { _, _ -> store.clearHistory(); toast("History cleared") }
                    .setNegativeButton("Cancel", null).show()
            }
            .setNegativeButton("Close", null).show()
    }

    private fun toggleBookmark() {
        val url = tab.url ?: run { toast("Open a website first"); return }
        val added = store.toggleBookmark(url, web.title?.takeIf { it.isNotBlank() } ?: url)
        toast(if (added) "★ Bookmarked" else "Bookmark removed")
    }

    private fun bookmarksDialog() {
        val list = store.bookmarks()
        if (list.isEmpty()) { toast("No bookmarks yet — ⋮ → ☆ Bookmark this page"); return }
        dlg().setTitle("📑 Bookmarks").setItems(list.map { "${it.title.take(70)}\n${Uri.parse(it.url).host}" }.toTypedArray()) { _, i ->
            val m = list[i]
            dlg().setTitle(m.title).setMessage(m.url)
                .setPositiveButton("Open") { _, _ -> web.loadUrl(m.url) }
                .setNeutralButton("Remove") { _, _ -> store.toggleBookmark(m.url, m.title); toast("Removed") }
                .setNegativeButton("New tab") { _, _ -> newTab(m.url, false) }.show()
        }.setNegativeButton("Close", null).show()
    }

    private fun prompt(title: String, value: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply { setSingleLine(); setText(value); setSelectAllOnFocus(true) }
        val box = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input) }
        dlg().setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> onOk(input.text.toString().trim()) }
            .setNegativeButton("Cancel", null).show()
        input.requestFocus()
    }

    // ---------- voice ----------
    private fun voiceIndex() = prefs.getInt("voiceLang", 0).coerceIn(0, VOICE_LANGS.size - 1)

    private fun voice() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Bolein: “YouTube kholo”, “naat search karo”, “peeche jao”")
            VOICE_LANGS[voiceIndex()].second.takeIf { it.isNotEmpty() }?.let {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, it); putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, it)
            }
        }
        try { startActivityForResult(i, REQ_VOICE) } catch (e: Exception) {
            toast("Voice search needs the Google app (speech services) on this phone")
        }
    }

    /** Simple spoken commands (Urdu / Roman Urdu / English); anything else is searched. */
    private fun voiceCommand(raw: String) {
        val said = raw.trim()
        if (said.isEmpty()) return
        toast("🎤 “$said”")
        val l = said.lowercase(Locale.ROOT).replace(Regex("[۔.!?؟،,]+$"), "").trim()
        fun cmd(vararg w: String) = l in w
        when {
            cmd("back", "go back", "peeche", "peeche jao", "wapas", "wapas jao", "پیچھے", "واپس", "پیچھے جاؤ", "واپس جاؤ") -> { if (web.canGoBack()) web.goBack(); return }
            cmd("forward", "aage", "aage jao", "آگے", "آگے جاؤ") -> { if (web.canGoForward()) web.goForward(); return }
            cmd("reload", "refresh", "ری لوڈ", "ریفریش", "ری فریش") -> { web.reload(); return }
            cmd("home", "home page", "ہوم", "ہوم پیج") -> { home(tab); return }
            cmd("new tab", "naya tab", "نیا ٹیب", "نیا ٹیب کھولو", "naya tab kholo") -> { newTab(null, false); return }
            cmd("incognito", "incognito tab", "private tab", "پرائیویٹ ٹیب", "انکوگنیٹو") -> { newTab(null, true); return }
            cmd("close tab", "tab band karo", "ٹیب بند کرو", "ٹیب بند کر دو") -> { closeTab(Tabs.current); return }
            cmd("download", "download karo", "ڈاؤن لوڈ", "ڈاؤنلوڈ", "ڈاؤن لوڈ کرو", "ڈاؤن لوڈ کر دو") -> { finishWith(Tabs.fileUrl[web] ?: web.url); return }
            cmd("history", "ہسٹری", "ہسٹری دکھاؤ") -> { historyDialog(""); return }
            cmd("bookmarks", "بک مارک", "بک مارکس") -> { bookmarksDialog(); return }
        }
        var target = " $l "
        var opening = false
        for (w in OPEN_WORDS) if (target.contains(w)) { target = target.replace(w, " "); opening = true }
        for (w in SEARCH_WORDS) if (target.contains(w)) target = target.replace(w, " ")
        target = target.replace(Regex("\\s+"), " ").trim()
        if (target.isEmpty()) return
        // "YouTube" / "یوٹیوب کھولو" -> the site; "YouTube pe naat" -> search on YouTube
        for (s in SITES) {
            val name = s.names.firstOrNull { target == it || target.startsWith("$it ") } ?: continue
            val rest = target.removePrefix(name).trim().removePrefix("pe ").removePrefix("par ").removePrefix("پر ").removePrefix("پہ ").trim()
            if (rest.isEmpty()) web.loadUrl(s.url)
            else if (s.search != null) web.loadUrl(s.search + Uri.encode(rest))
            else go(target)
            return
        }
        val domain = target.replace(" dot ", ".").replace(" ڈاٹ ", ".").replace(" ", "")
        if (opening && Regex("^[a-z0-9-]+(\\.[a-z0-9-]+)+$").matches(domain)) go(domain)
        else web.loadUrl(searchUrl(target))
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_UNLOCK -> if (resultCode == RESULT_OK) passwordList()
            REQ_VOICE -> if (resultCode == RESULT_OK) {
                data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { voiceCommand(it) }
            }
        }
    }

    // ---------- screen ----------
    private fun buildUi() {
        lock = TextView(this).apply { text = "🔒"; textSize = 18f; setPadding(dp(8), 0, dp(4), 0) }
        address = EditText(this).apply {
            setSingleLine(); textSize = 15f
            setHintTextColor(Color.GRAY)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            imeOptions = EditorInfo.IME_ACTION_GO
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setSelectAllOnFocus(true)
            setOnEditorActionListener { _, id, ev ->
                if (id == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { go(text.toString()); true } else false
            }
        }
        keyButton = button("🔑") { fillDialog() }.apply { visibility = View.GONE }
        tabsButton = button("1") { tabsDialog() }.apply { textSize = 14f; typeface = Typeface.DEFAULT_BOLD }
        top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
            addView(lock)
            addView(address, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(keyButton)
            addView(button("🎤") { voice() })
            addView(tabsButton)
            addView(button("⋮") { menu() })
        }
        strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), 0, dp(6), 0) }
        stripScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(strip) }
        val plus = button("＋") { newTab(null, false) }.apply {
            textSize = 22f; contentDescription = "New tab (hold for incognito)"
            setOnLongClickListener { newTab(null, true); toast("🕶 Incognito tab"); true }
        }
        stripBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), dp(2), 0)
            addView(stripScroll, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(plus, LinearLayout.LayoutParams(WRAP_CONTENT, dp(38)))
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = View.GONE }
        holder = FrameLayout(this)
        val download = Button(this).apply {
            text = "⬇ Download"; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(Color.parseColor("#0284c7"))
            setOnClickListener { finishWith(Tabs.fileUrl[web] ?: web.url) }
        }
        bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(button("✕") { finishWith(null) })
            addView(button("◀") { if (web.canGoBack()) web.goBack() })
            addView(button("▶") { if (web.canGoForward()) web.goForward() })
            addView(button("⟳") { web.reload() })
            addView(button("🏠") { home(tab) })
            addView(download, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(stripBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(this@BrowserActivity.top, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, dp(3)))
            addView(holder, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(this@BrowserActivity.bottom, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        // keep the bars clear of the status / navigation bar and keyboard
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        fullBox = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); visibility = View.GONE }
        val frame = FrameLayout(this).apply {
            addView(root, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(fullBox, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        setContentView(frame)
        applyColors()
    }

    private fun showUrl(url: String?) {
        if (url == null || url.startsWith("data:") || url == "about:blank" || url.startsWith(HOME)) {
            address.setText(""); updateLock(home = true); updateKey(); return
        }
        if (!address.hasFocus()) address.setText(url)
        updateLock(); updateKey()
    }

    private fun updateLock(home: Boolean = false) {
        if (!::lock.isInitialized) return
        val t = Tabs.list.getOrNull(Tabs.current)
        val url = t?.web?.url ?: ""
        lock.text = when {
            Tabs.torOn -> "🧅"
            t?.incognito == true -> "🕶"
            home || url.startsWith(HOME) || url.isEmpty() -> "🏠"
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

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun home(t: Tab) {
        val dark = isDark() || t.incognito
        val (bg, card, fg, sub) = if (dark) listOf("#0f172a", "#1e293b", "#e2e8f0", "#94a3b8") else listOf("#f8fafc", "#e2e8f0", "#0f172a", "#475569")
        val sites = listOf(
            "YouTube" to "https://m.youtube.com", "Facebook" to "https://m.facebook.com/watch",
            "Instagram" to "https://www.instagram.com", "TikTok" to "https://www.tiktok.com",
            "X / Twitter" to "https://x.com", "Vimeo" to "https://vimeo.com",
            "Dailymotion" to "https://www.dailymotion.com", "SoundCloud" to "https://m.soundcloud.com",
        )
        val links = sites.joinToString("") { (n, u) -> "<a href=\"$u\">$n</a>" }
        val marks = if (t.incognito) "" else store.bookmarks().filter { it.url.startsWith("http") }.take(12)
            .joinToString("") { "<a href=\"${esc(it.url)}\">★ ${esc(it.title.take(24))}</a>" }
            .let { if (it.isEmpty()) "" else "<h3>Bookmarks</h3>$it<h3>Sites</h3>" }
        val note = when {
            t.incognito -> "<p>🕶 <b>Incognito tab</b> — history, cookies and logins from this tab are not kept.</p>"
            Tabs.torOn -> "<p>🧅 <b>Tor is on</b> — websites cannot see your real IP.</p>"
            else -> ""
        }
        val html = """<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
            <style>body{background:$bg;color:$fg;font-family:sans-serif;padding:18px}
            h2{margin:6px 0}h3{margin:14px 0 4px;font-size:15px;color:$sub}p{color:$sub}b{color:$fg}
            a{display:inline-block;margin:6px;padding:14px 16px;border-radius:12px;
            background:$card;color:$fg;text-decoration:none;font-size:16px}</style>
            <h2>🔒 SK Secure Browser</h2>$note<p>Open a video, then tap <b>⬇ Download</b> at the bottom.
            Tap <b>🎤</b> and say “YouTube kholo” or what to search. Ads &amp; trackers are blocked, dangerous
            sites are stopped and your GPS location is never shared. Menu: <b>⋮</b> at the top.</p>$marks$links"""
        t.web.loadDataWithBaseURL(HOME, html, "text/html", "utf-8", null)
    }

    private fun finishWith(url: String?) {
        saveTabs()
        setResult(RESULT_OK, Intent().apply {
            if (url != null && url.startsWith("http") && !url.startsWith(HOME)) putExtra("url", url)
            putExtra("title", web.title)
        })
        finish()
    }

    private fun wipeData() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        // websites' stored data only — never SK Downloader's own page (localhost), which keeps the app's settings
        val ws = WebStorage.getInstance()
        ws.getOrigins { m ->
            (m as? Map<*, *>)?.keys?.forEach { o ->
                val origin = o?.toString() ?: return@forEach
                if (Uri.parse(origin).host != "localhost") ws.deleteOrigin(origin)
            }
        }
        Tabs.list.forEach { it.web.clearCache(true); @Suppress("DEPRECATION") it.web.clearFormData() }
        if (Tabs.list.isEmpty()) WebView(this).apply { clearCache(true); destroy() }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            customView != null -> hideFull()
            web.canGoBack() -> web.goBack()
            else -> finishWith(null)
        }
    }

    override fun onPause() {
        super.onPause()
        if (Tabs.list.isNotEmpty()) saveTabs()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        hideFull()
        // tabs live on (pages stay open) until the app itself is closed
        Tabs.list.forEach { t ->
            (t.web.parent as? ViewGroup)?.removeView(t.web)
            (t.web.context as? MutableContextWrapper)?.baseContext = applicationContext
        }
        if (Tabs.host == this) Tabs.host = null
        super.onDestroy()
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 17f; setBackgroundColor(Color.TRANSPARENT)
        minWidth = dp(38); minimumWidth = dp(38); setPadding(dp(4), 0, dp(4), 0)
        setOnClickListener { onClick() }
    }.also { chrome.add(it) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** Open tabs, kept while the app process lives (normal tabs are also saved to disk). */
    object Tabs {
        val list = mutableListOf<Tab>()
        var current = 0
        var started = false
        var torOn = false
        var warnedIncognito = false
        var host: BrowserActivity? = null
        val rtc = HashMap<WebView, ScriptHandler>()
        val ads = HashMap<WebView, ScriptHandler>()
        @Volatile var blocked = 0
        val fileUrl = HashMap<WebView, String>()
    }

    private class Site(val names: List<String>, val url: String, val search: String? = null)

    companion object {
        private const val HOME = "https://sk.home"
        private const val ORBOT = "org.torproject.android"
        private const val INCOGNITO = "sk_incognito"
        private const val REQ_UNLOCK = 52
        private const val REQ_VOICE = 51
        private val DEFAULT_ON = setOf("webrtc", "adblock", "javascript", "passwords")
        private val THEMES = arrayOf("Same as phone", "Light", "Dark")
        private val VOICE_LANGS = listOf("اردو (Urdu)" to "ur-PK", "English" to "en-US", "हिन्दी (Hindi)" to "hi-IN", "Phone default" to "")
        private const val FIREFOX_UA = "Mozilla/5.0 (Android 12; Mobile; rv:133.0) Gecko/133.0 Firefox/133.0"
        private const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private fun EMPTY() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

        private val OPEN_WORDS = listOf(
            " open karo ", " open kar do ", " open ", " go to ", " kholo ", " khol do ", " par jao ", " pe jao ", " chalao ",
            " کھولو ", " کھول دو ", " کھولیں ", " اوپن کرو ", " اوپن کر دو ", " اوپن ", " پر جاؤ ", " پہ جاؤ ", " چلاؤ ", " لگاؤ ",
        )
        private val SEARCH_WORDS = listOf(
            " search karo ", " search kar do ", " search ", " dhoondo ", " talash karo ", " find ",
            " سرچ کرو ", " سرچ کر دو ", " سرچ ", " ڈھونڈو ", " تلاش کرو ", " تلاش ", " کے بارے میں بتاؤ ",
        )
        private val SITES = listOf(
            Site(listOf("youtube", "you tube", "یوٹیوب", "یو ٹیوب"), "https://m.youtube.com", "https://m.youtube.com/results?search_query="),
            Site(listOf("google", "گوگل"), "https://www.google.com", "https://www.google.com/search?q="),
            Site(listOf("facebook", "فیس بک", "فیسبک"), "https://m.facebook.com"),
            Site(listOf("instagram", "انسٹاگرام", "انسٹا گرام"), "https://www.instagram.com"),
            Site(listOf("tiktok", "tik tok", "ٹک ٹاک", "ٹکٹاک"), "https://www.tiktok.com"),
            Site(listOf("twitter", "ٹویٹر", "ٹوئٹر"), "https://x.com"),
            Site(listOf("whatsapp", "whats app", "واٹس ایپ", "واٹس اپ"), "https://web.whatsapp.com"),
            Site(listOf("gmail", "جی میل"), "https://mail.google.com"),
            Site(listOf("wikipedia", "وکی پیڈیا", "ویکیپیڈیا"), "https://m.wikipedia.org", "https://en.m.wikipedia.org/w/index.php?search="),
            Site(listOf("daraz", "دراز"), "https://www.daraz.pk", "https://www.daraz.pk/catalog/?q="),
            Site(listOf("dailymotion", "ڈیلی موشن"), "https://www.dailymotion.com"),
        )

        private const val NO_WEBRTC = """(function(){try{
            ['RTCPeerConnection','webkitRTCPeerConnection','RTCDataChannel','RTCSessionDescription','RTCIceCandidate','RTCRtpSender','RTCRtpReceiver']
            .forEach(function(k){try{Object.defineProperty(window,k,{value:undefined,writable:false,configurable:false});}catch(e){}});
            if(navigator.mediaDevices){try{Object.defineProperty(navigator.mediaDevices,'getUserMedia',{value:function(){return Promise.reject(new Error('blocked'));}});}catch(e){}}
        }catch(e){}})();"""

        /** Notices a login being sent (form submit, login button, Enter in a password box). */
        private const val LOGIN_JS = """(function(){try{
            if(window.top!==window||location.protocol!=='https:'||!window.SKPass)return;
            var last='';
            function grab(){try{
              var ps=[].slice.call(document.querySelectorAll('input[type=password]')).filter(function(p){return p.value;});
              if(!ps.length)return;var p=ps[0];
              var ins=[].slice.call(document.querySelectorAll('input')),i=ins.indexOf(p),u='';
              for(var j=i-1;j>=0;j--){var t=(ins[j].type||'text').toLowerCase();
                if((t==='text'||t==='email'||t==='tel')&&ins[j].value){u=ins[j].value;break;}}
              var m=JSON.stringify({u:u,p:p.value});if(m===last)return;last=m;SKPass.postMessage(m);
            }catch(e){}}
            document.addEventListener('submit',grab,true);
            document.addEventListener('click',function(e){var b=e.target&&e.target.closest&&e.target.closest('button,input[type=submit],input[type=button],[role=button]');if(b)grab();},true);
            document.addEventListener('keydown',function(e){if(e.key==='Enter'&&e.target&&e.target.type==='password')grab();},true);
        }catch(e){}})();"""

        /** Puts a saved login into the page's boxes; returns true if a box was found. */
        private const val FILL_JS = """function(user,pass){
            var setter=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set;
            function put(e,v){e.focus();setter.call(e,v);e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));}
            function shown(e){return e.offsetParent!==null&&!e.disabled&&!e.readOnly;}
            function texty(e){var t=(e.type||'text').toLowerCase();return t==='text'||t==='email'||t==='tel';}
            var ins=[].slice.call(document.querySelectorAll('input'));
            var ps=ins.filter(function(e){return e.type==='password'&&shown(e);});
            var p=ps[0]||null,u=null;
            if(p){for(var j=ins.indexOf(p)-1;j>=0;j--){if(texty(ins[j])&&shown(ins[j])){u=ins[j];break;}}}
            else{u=ins.filter(function(e){return texty(e)&&shown(e);})[0]||null;}
            if(u&&user)put(u,user);if(p)put(p,pass);return !!(u||p);}"""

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

        /** The big ad / tracker / malware list (≈80 000 sites, packed into the app when it is built). */
        @Volatile private var big: Set<String> = emptySet()
        @Volatile private var bigLoading = false

        fun loadBlocklist(ctx: android.content.Context) {
            if (bigLoading) return
            bigLoading = true
            Thread {
                try {
                    val set = HashSet<String>(100_000)
                    ctx.assets.open("blocklist.txt").bufferedReader().useLines { lines ->
                        lines.forEach { l -> val d = l.trim(); if (d.isNotEmpty() && !d.startsWith("#")) set.add(d) }
                    }
                    big = set
                } catch (e: Exception) { /* not packed: the small built-in list still works */ }
            }.start()
        }

        private const val AD_JS = """(function(){try{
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

        fun isBlocked(host: String): Boolean {
            var h = host
            val list = big
            while (true) {
                if (h in BLOCKED || h in list) return true
                val dot = h.indexOf('.')
                if (dot < 0) return false
                h = h.substring(dot + 1)
            }
        }
    }
}
