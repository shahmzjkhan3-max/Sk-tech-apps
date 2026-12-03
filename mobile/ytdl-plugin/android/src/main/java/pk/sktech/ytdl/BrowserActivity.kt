package pk.sktech.ytdl

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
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
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayInputStream

/**
 * Small, locked-down browser. Find a video, tap "⬇ Download" and the page link goes back to
 * SK Downloader. Safe Browsing on, ads/trackers blocked, no pop-ups, no opening other apps,
 * no insecure (http inside https) content, optional private mode that forgets everything.
 */
class BrowserActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var address: EditText
    private lateinit var lock: TextView
    private lateinit var progress: ProgressBar
    private var privateMode = true
    private var lastFileUrl: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        privateMode = intent.getBooleanExtra("private", true)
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
        val close = button("✕") { finishWith(null) }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(dark); setPadding(dp(4), dp(6), dp(4), dp(6))
            addView(lock)
            addView(address, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(close)
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = View.GONE }

        web = WebView(this)
        setupWeb()

        val download = Button(this).apply {
            text = "⬇ Download"; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(Color.parseColor("#0284c7"))
            setOnClickListener { finishWith(lastFileUrl ?: web.url) }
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
            addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(bottom, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        // keep the bars clear of the status / navigation bar (Android 15 draws edge to edge)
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

        val start = intent.getStringExtra("url")
        if (start.isNullOrBlank()) home() else go(start)
        if (privateMode) toast("🕶 Private mode: history and logins are wiped when you close the browser")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWeb() {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false // no pop-up windows
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = true
            setGeolocationEnabled(false)
            builtInZoomControls = true; displayZoomControls = false
            loadWithOverviewMode = true; useWideViewPort = true
            if (Build.VERSION.SDK_INT >= 26) safeBrowsingEnabled = true // Google's phishing / malware check
            // look like normal Chrome so sites show their full mobile pages
            userAgentString = userAgentString.replace("; wv", "")
            if (privateMode) cacheMode = WebSettings.LOAD_NO_CACHE
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, false) // stops most cross-site tracking
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val u = req.url
                return when (u.scheme) {
                    "https", "http" -> false
                    else -> { toast("Blocked: this page tried to open another app"); true }
                }
            }

            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                val host = req.url.host?.lowercase() ?: return null
                if (isBlocked(host)) return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                return null
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                lastFileUrl = null
                showUrl(url)
            }

            override fun onPageFinished(view: WebView, url: String?) { showUrl(url) }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel() // never continue on a bad certificate
                lock.text = "⚠️"
                toast("⚠️ This site's security certificate is not valid — page blocked")
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                progress.progress = p
                progress.visibility = if (p in 1..99) View.VISIBLE else View.GONE
            }
            override fun onPermissionRequest(request: PermissionRequest) { request.deny() } // no camera / mic
        }
        // a page offered a file (video / audio): remember it so "Download" takes the file itself
        web.setDownloadListener { url, _, _, mime, _ ->
            lastFileUrl = url
            toast("File found ($mime) — tap ⬇ Download")
        }
    }

    private fun showUrl(url: String?) {
        if (url == null || url.startsWith("data:") || url == "about:blank" || url.startsWith("https://sk.home")) { address.setText(""); lock.text = "🏠"; return }
        if (!address.hasFocus()) address.setText(url)
        lock.text = if (url.startsWith("https://")) "🔒" else "⚠️"
    }

    private fun go(input: String) {
        val t = input.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("https://") -> t
            t.startsWith("http://") -> "https://" + t.removePrefix("http://") // always try the secure version
            !t.contains(' ') && t.contains('.') -> "https://$t"
            else -> "https://duckduckgo.com/?q=" + Uri.encode(t) // private search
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
        val html = """<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
            <style>body{background:#0f172a;color:#e2e8f0;font-family:sans-serif;padding:18px}
            h2{margin:6px 0}p{color:#94a3b8}a{display:inline-block;margin:6px;padding:14px 16px;border-radius:12px;
            background:#1e293b;color:#e2e8f0;text-decoration:none;font-size:16px}</style>
            <h2>🔒 SK Secure Browser</h2><p>Open a video, then tap <b>⬇ Download</b> at the bottom.
            Ads &amp; trackers are blocked and dangerous sites are stopped.</p>$links"""
        web.loadDataWithBaseURL("https://sk.home/", html, "text/html", "utf-8", null)
    }

    private fun finishWith(url: String?) {
        setResult(RESULT_OK, Intent().apply { if (url != null && url.startsWith("http") && !url.startsWith("https://sk.home")) putExtra("url", url); putExtra("title", web.title) })
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else finishWith(null)
    }

    override fun onDestroy() {
        if (privateMode) {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
            web.clearCache(true); web.clearHistory(); web.clearFormData()
        }
        web.destroy()
        super.onDestroy()
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 17f; setTextColor(Color.WHITE); setBackgroundColor(Color.TRANSPARENT)
        minWidth = dp(44); minimumWidth = dp(44); setPadding(dp(6), 0, dp(6), 0)
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        // well-known ad, pop-up and tracking networks (the host itself or any sub-domain)
        private val BLOCKED = setOf(
            "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
            "google-analytics.com", "googletagservices.com", "pagead2.googlesyndication.com",
            "amazon-adsystem.com", "adnxs.com", "criteo.com", "criteo.net", "taboola.com", "outbrain.com",
            "scorecardresearch.com", "quantserve.com", "moatads.com", "pubmatic.com", "rubiconproject.com",
            "openx.net", "casalemedia.com", "advertising.com", "zedo.com", "popads.net", "popcash.net",
            "propellerads.com", "exoclick.com", "adsterra.com", "mgid.com", "revcontent.com", "yieldmo.com",
            "adform.net", "smartadserver.com", "bidswitch.net", "33across.com", "hotjar.com", "mouseflow.com",
            "onclickads.net", "adcash.com", "trafficjunky.net", "juicyads.com", "clickadu.com", "hilltopads.net",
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
