package pk.sktech.ytdl

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * 📍 SK Find Me — a private, end-to-end-encrypted "find my family" map.
 *
 * You sign in with the SAME SK ID + password as SK Call (one account for both apps, approved by the
 * same owner/admin). After that you join a family group (a shared group name + password), and your
 * phones share live location with that group only, encrypted so the service cannot read it. Live
 * (pushed, never polled) so there is no lag. Consensual: a phone only appears when its owner turns
 * sharing on.
 */
class FindActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadExecutor()
    private val acct by lazy { SkAccount(this) }
    private val client by lazy { RemoteClient(this) }
    private var web: WebView? = null
    private var mapReady = false   // Leaflet loaded? guard JS calls until the page is ready
    private var listView: LinearLayout? = null
    private val selected = linkedSetOf<String>()   // SK IDs currently ticked to show on the map together
    private var busy: AlertDialog? = null
    private var prompting = false
    private val REQ_LOCK = 9120

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (AppLock.enabled(this) && !AppLock.unlocked) showLocked() else route()
    }

    override fun onResume() {
        super.onResume()
        if (AppLock.enabled(this) && !AppLock.unlocked && !prompting) showLocked()
    }
    override fun onStop() { super.onStop(); if (AppLock.enabled(this)) AppLock.unlocked = false }
    override fun onDestroy() { LocBus.listener = null; super.onDestroy() }

    // ---------- app lock (WhatsApp-style) ----------
    private fun showLocked() {
        LocBus.listener = null
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(Color.parseColor("#0b1220")); setPadding(dp(24), dp(24), dp(24), dp(24)) }
        root.addView(tv("🔒 SK Find Me", 24f, bold = true).apply { gravity = Gravity.CENTER })
        root.addView(tv("Kholne ke liye phone ka lock / fingerprint", 14f, Color.LTGRAY).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(20)) })
        root.addView(bigBtn("🔓 Unlock", "#2563eb") { promptLock() })
        setContentView(ScrollView(this).apply { addView(root) })
        promptLock()
    }
    private fun promptLock() {
        if (prompting) return
        val i = AppLock.intent(this, "SK Find Me", "Kholne ke liye phone ka lock lagayein")
        if (i == null) { AppLock.unlocked = true; route(); return }
        prompting = true
        try { startActivityForResult(i, REQ_LOCK) } catch (e: Exception) { prompting = false; AppLock.unlocked = true; route() }
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_LOCK) {
            prompting = false
            if (resultCode == Activity.RESULT_OK) { AppLock.unlocked = true; route() } else finish()
        }
    }

    private fun route() {
        if (!acct.isLoggedIn()) { accountGate(); return }
        // One SK ID powers everything: your SK Call contacts show up automatically. The family group
        // is now optional (set it from ⚙ if you want a shared circle), so go straight to the map.
        LocationService.prefs(this).edit().putString("my_name", acct.displayName().ifBlank { acct.handle() }).apply()
        mapScreen()
        net.execute { if (!acct.myActive()) main.post { lockedScreen("Aapka account owner ne block kar diya hai. Owner se baat karein.") } }
    }

    // =============================================================== account (same as SK Call)
    private fun accountGate() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setBackgroundColor(Color.parseColor("#0b1220")); setPadding(dp(22), dp(40), dp(22), dp(22)) }
        root.addView(tv("📍 SK Find Me", 26f, bold = true).apply { gravity = Gravity.CENTER })
        root.addView(tv("Wahi SK ID + password jo SK Call mein hai, usi se yahan bhi login karein. Nayi ID yahan bhi ban sakti hai — foran chalti hai.", 13f, Color.LTGRAY).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(26)) })
        root.addView(bigBtn("Login (SK ID)", "#2563eb") { loginForm() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })
        root.addView(bigBtn("Nayi SK ID banayein", "#334155") { signupForm() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })
        root.addView(bigBtn("❓ Istemal ka tareeqa (Guide)", "#334155") { findGuide() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun signupForm() {
        val id = field("SK ID — username YA mobile number", false)
        val nm = field("Aapka naam", false)
        val pw = field("Password", true)
        formDialog("Nayi SK ID", listOf(tvHint("Username (a–z, 0–9, _ .) ya mobile number"), id, nm, pw)) {
            val h = SkAccount.canonId(id.text.toString()) ?: run { toast("SK ID theek nahi (username ya mobile number)"); return@formDialog }
            val p = pw.text.toString()
            if (p.length < 4) { toast("Password kam az kam 4 characters"); return@formDialog }
            showBusy("SK ID bana rahe hain…")
            net.execute {
                val r = acct.signup(h, p, nm.text.toString().trim(), client.myPubHex(), "[]")
                main.post {
                    hideBusy()
                    when {
                        r.ok -> { toast("SK ID ban gayi: $h"); route() }
                        r.reason == "taken" -> toast("Yeh SK ID li ja chuki hai — doosri chunein")
                        r.reason == "net" -> toast("Relay se raabta nahi")
                        else -> toast("Nahi ban saki (${r.reason})")
                    }
                }
            }
        }
    }

    private fun loginForm() {
        val id = field("SK ID (username ya mobile number)", false); val pw = field("Password", true)
        formDialog("Login", listOf(id, pw)) {
            val h = SkAccount.canonId(id.text.toString()); val p = pw.text.toString()
            if (h == null || p.isEmpty()) { toast("SK ID aur password likhein"); return@formDialog }
            showBusy("Login ho raha hai…")
            net.execute {
                val r = acct.login(h, p)
                main.post {
                    hideBusy()
                    when {
                        r.ok -> {
                            // bring the SK Call contacts across so they can appear on the Find map
                            if (r.enc.isNotEmpty()) getSharedPreferences("sk_call_contacts", Context.MODE_PRIVATE).edit().putString("list", r.enc).apply()
                            if (r.active) route() else lockedScreen("Yeh SK ID owner ne block kar di hai. Owner se baat karein.")
                        }
                        r.reason == "badpass" -> toast("SK ID ya password galat")
                        r.reason == "notfound" -> toast("Yeh SK ID maujood nahi — pehle banayein")
                        else -> toast("Login nahi hua (${r.reason})")
                    }
                }
            }
        }
    }

    private fun lockedScreen(msg: String) {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setBackgroundColor(Color.parseColor("#0b1220")); setPadding(dp(22), dp(50), dp(22), dp(22)) }
        root.addView(tv("🔒 SK Find Me", 24f, bold = true).apply { gravity = Gravity.CENTER })
        root.addView(tv(msg, 14f, Color.LTGRAY).apply { gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(26)) })
        root.addView(bigBtn("⟳ Dobara check karein", "#2563eb") { recheckActive() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        root.addView(bigBtn("🛠 Admin panel (owner)", "#334155") { adminPanel() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        root.addView(bigBtn("🚪 Logout", "#dc2626") { acct.logout(); route() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun recheckActive() {
        showBusy("Check kar rahe hain…")
        net.execute { val a = acct.myActive(); main.post { hideBusy(); if (a) { toast("Activate ho gaya ✅"); route() } else toast("Abhi bhi owner ki approval ka intezaar") } }
    }

    // =============================================================== admin (same registry as SK Call)
    private fun adminPanel() {
        ask("Admin key", true, "Sirf aap ke paas") { key ->
            if (key.length < 6) { toast("Admin key kam az kam 6 characters"); return@ask }
            showBusy("Khol rahe hain…")
            net.execute { val u = acct.adminList(key); main.post { hideBusy(); if (u == null) toast("Admin key galat ya relay se raabta nahi") else adminListScreen(key, u) } }
        }
    }

    private fun adminListScreen(key: String, users: JSONArray) {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0b1220")); setPadding(dp(16), dp(16), dp(16), dp(16)) }
        root.addView(tv("🛠 Admin — SK users", 20f, bold = true))
        root.addView(tv("Yehi list SK Call aur SK Find dono ke liye hai. Activate/Block dono par lagta hai.", 12f, Color.LTGRAY).apply { setPadding(0, dp(4), 0, dp(10)) })
        root.addView(bigBtn("⟳ Refresh", "#334155") { adminPanel() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        root.addView(bigBtn("← Wapis", "#334155") { route() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        if (users.length() == 0) root.addView(tv("Abhi koi user nahi.", 14f, Color.LTGRAY))
        for (i in 0 until users.length()) {
            val u = users.getJSONObject(i)
            val h = u.optString("handle"); val nm = u.optString("name"); val active = u.optBoolean("active")
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.parseColor("#1e293b")) }
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(tv("${nm.ifBlank { h }}  ·  ${if (active) "🟢 Active" else "🔴 Blocked"}", 16f))
            info.addView(tv("SK ID $h", 12f, Color.LTGRAY))
            row.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(pill(if (active) "Block" else "Activate") {
                showBusy("…")
                net.execute { val ok = acct.adminSetActive(key, h, !active); main.post { hideBusy(); if (!ok) toast("Nahi ho saka") else net.execute { val u2 = acct.adminList(key); main.post { if (u2 != null) adminListScreen(key, u2) } } } }
            })
            root.addView(row)
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    // =============================================================== family group setup
    private fun groupSetup() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0b1220")); setPadding(dp(20), dp(24), dp(20), dp(20)) }
        // Back to the map — only when a group is already set up (so first-time setup isn't skippable)
        if (LocationService.isConfigured(this))
            root.addView(bigBtn("← Wapis (map)", "#334155") { mapScreen() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        root.addView(tv("📍 Family group", 22f, bold = true))
        root.addView(tv("Logged in as: ${acct.displayName().ifBlank { acct.handle() }}", 13f, Color.LTGRAY).apply { setPadding(0, dp(4), 0, dp(2)) })
        root.addView(tv("Ghar walon ke saath ek group banayein — sab yahi group name aur group password daalein, to ek dusre ki live location dekh sakenge. (Ye group password aap ke login password se alag hai — sirf family circle ke liye.)", 13f, Color.LTGRAY).apply { setPadding(0, dp(6), 0, dp(16)) })
        val grp = EditText(this).apply { hint = "Family group name (e.g. sk-family)"; setText(LocationService.prefs(this@FindActivity).getString("email", "")); inputType = InputType.TYPE_CLASS_TEXT; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE) }
        val pw = EditText(this).apply { hint = "Group password (sab same rakhein)"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE) }
        root.addView(grp); root.addView(pw)
        root.addView(bigBtn("Start", "#2563eb") {
            val e = grp.text.toString().trim(); val p = pw.text.toString()
            if (e.length < 3 || p.length < 4) { toast("Group name aur kam az kam 4 character ka password daalein"); return@bigBtn }
            LocationService.setCreds(this, e, p)
            LocationService.prefs(this).edit().putString("my_name", acct.displayName().ifBlank { acct.handle() }).apply()
            requestLocThenStart(); mapScreen()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        root.addView(bigBtn("🚪 Logout", "#dc2626") { acct.logout(); route() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(20) })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    // =============================================================== map
    private fun mapScreen() {
        requestLocThenStart()
        // Map sits in a SMALL window on top; the SK-ID contacts list fills the rest below — like the
        // user asked. Tap a contact to see their location; tick several to see them all together.
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0b1220")) }

        // ---- top bar: Back + title + Sharing + settings ----
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Color.parseColor("#111c33")); setPadding(dp(6), dp(6), dp(6), dp(6)) }
        bar.addView(Button(this).apply { text = "←"; textSize = 18f; setTextColor(Color.WHITE); isAllCaps = false; background = null; setOnClickListener { finish() } })
        bar.addView(tv("📍 Find Me", 18f, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val shareBtn = Button(this)
        fun paintShare() { shareBtn.text = if (LocationService.isSharing(this)) "📡 On" else "🚫 Off" }
        shareBtn.setTextColor(Color.WHITE); shareBtn.isAllCaps = false
        shareBtn.setOnClickListener {
            val on = !LocationService.isSharing(this); LocationService.setSharing(this, on); paintShare()
            toast(if (on) "Aapki location share ho rahi hai" else "Aapki location share band (doosre ab bhi nazar aayenge)")
            LocationService.start(this)
        }
        paintShare()
        bar.addView(shareBtn)
        bar.addView(Button(this).apply { text = "⚙"; setTextColor(Color.WHITE); isAllCaps = false; setOnClickListener { settingsMenu() } })
        col.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // ---- small map on top ----
        mapReady = false
        val w = WebView(this).apply {
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true
            setBackgroundColor(Color.parseColor("#0b1220"))
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    // Leaflet is loaded now — push whatever we already know so markers appear
                    mapReady = true
                    main.post { render(LocBus.snapshot()) }
                }
            }
            loadDataWithBaseURL("https://skfind.local/", MAP_HTML, "text/html", "utf-8", null)
        }
        web = w
        col.addView(w, LinearLayout.LayoutParams(MATCH_PARENT, 0, 0.52f))

        // ---- contacts list below ----
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0b1220")); setPadding(dp(8), dp(6), dp(8), dp(12)) }
        listView = list
        col.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 0.48f))

        setContentView(col)
        LocBus.listener = { members -> main.post { render(members) } }
        render(LocBus.snapshot())
    }

    private fun settingsMenu() {
        val lockLabel = if (AppLock.enabled(this)) "🔒 App lock: ON (band karein)" else "🔒 App lock: OFF (chaloo karein)"
        dlg().setTitle("SK Find Me")
            .setItems(arrayOf("👨‍👩‍👧 Family group badlein", lockLabel, "🛠 Admin panel (owner)", "❓ Istemal ka tareeqa (Guide)", "🚪 Logout")) { _, i ->
                when (i) {
                    0 -> groupSetup()
                    1 -> toggleAppLock()
                    2 -> adminPanel()
                    3 -> findGuide()
                    4 -> { acct.logout(); route() }
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun toggleAppLock() {
        if (AppLock.enabled(this)) { AppLock.setEnabled(this, false); toast("App lock band kar diya") }
        else {
            if (!AppLock.deviceSecure(this)) { toast("Pehle phone par screen lock / fingerprint / PIN set karein"); return }
            AppLock.setEnabled(this, true); AppLock.unlocked = true
            toast("App lock chaloo — ab har dafa kholne par fingerprint/PIN maanga jayega")
        }
    }

    // ============================================================== user guide (Roman Urdu)
    private fun findGuide() {
        LocBus.listener = null
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0b1220")); setPadding(dp(18), dp(18), dp(18), dp(28)) }
        root.addView(tv("📍 SK Find Me — Istemal ka tareeqa", 21f, bold = true))
        root.addView(bigBtn("← Wapis", "#334155") { route() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(10); bottomMargin = dp(6) })
        fun sec(h: String, b: String) {
            root.addView(tv(h, 17f, Color.parseColor("#93c5fd"), bold = true).apply { setPadding(0, dp(16), 0, dp(4)) })
            root.addView(tv(b, 14f, Color.parseColor("#e5e7eb")))
        }
        sec("1) Login (wahi SK ID jo SK Call ki hai)",
            "• SK Call wali SK ID + password yahan bhi chalti hai. ID = username ya mobile number.\n" +
            "• ID na ho to “Nayi SK ID banayein” — owner (admin) activate karega, phir chalegi.")
        sec("2) Family group banayein",
            "• Login ke baad ek family group ka naam + group password daalein (jaise naam: ghar-wale).\n" +
            "• Ghar ke sab log apne phone mein wahi naam + wahi group password daalein — tabhi ek dusre ki location dikhegi.\n" +
            "• Ye group password aap ke login password se alag hai — sirf family circle ke liye.")
        sec("3) Apni location share karein",
            "• Upar “Sharing: On/Off” se apni location share on/off karein.\n" +
            "• Pehli dafa location ki ijazat (hamesha/allow) de dein taake background mein bhi chale.\n" +
            "• Off rakhein to aap doosron ko dekh sakte hain magar aap ki location nahi jati (consent).")
        sec("4) Contacts khud aa jayenge",
            "• Aapke SK Call contacts jo SK Find par bhi Sharing on karte hain, map par khud nazar aayenge.\n" +
            "• Family group banane ki zaroorat nahi — bas dono taraf ek dusre ko SK Call mein contact add kiya ho.\n" +
            "• Jis contact par tap karein, us ki location map par zoom ho jayegi. Location end-to-end encrypted — sirf aap dono parh sakte hain.")
        sec("5) Map",
            "• Sab members (contacts + family group) map par nazar aayenge — kis ne kitni der pehle update kiya woh bhi.\n" +
            "• Kisi member par tap karke us par zoom; long-press se sirf usi ki location (single) dekhein.")
        sec("5) Owner / Admin panel",
            "• ⚙ → Admin panel (sirf owner) → admin key. Users Activate/Block kar sakte hain.\n" +
            "• Yehi list SK Call par bhi lagti hai — ek hi control dono apps ke liye.")
        sec("6) Privacy",
            "• Location end-to-end encrypted hai — relay sirf “noise” dekhta hai, kisi ko pata nahi chalta aap kaun hain ya kahan.\n" +
            "• Google Find My ke barkhilaf, yahan service bhi aap ki location nahi parh sakti.")
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun render(members: List<LocBus.Member>) {
        // push every known location to the map, then apply whatever the user has ticked
        val arr = JSONArray()
        for (m in members) arr.put(JSONObject().put("id", m.id).put("name", m.name).put("lat", m.lat).put("lon", m.lon).put("acc", m.acc).put("me", m.me).put("ts", m.ts))
        if (mapReady) {           // only touch the map once Leaflet has loaded (else it re-runs on onPageFinished)
            web?.evaluateJavascript("setMembers(${arr});", null)
            applyMapSelection()
        }

        val list = listView ?: return
        list.removeAllViews()

        // ---- you ----
        val me = members.firstOrNull { it.me }
        list.addView(sectionLabel("Aap"))
        val meBatt = if (me != null && me.batt in 0..100) "  ·  🔋${me.batt}%" else ""
        list.addView(tv("📱 ${acct.displayName().ifBlank { acct.handle() }}  ·  " +
            (if (LocationService.isSharing(this)) "Share: ON" else "Share: OFF") +
            (if (me != null) "  ·  ${ago(me.ts)}" else "") + meBatt, 14f).apply {
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { if (me != null) web?.evaluateJavascript("focusOn('${me.id}');", null) else toast("Apni location ke liye Share ON karein aur location on karein") }
        })

        // ---- SK-ID contacts (tick several to see together) ----
        list.addView(sectionLabel("Contacts  ·  tick karke 2-3 ko ek saath dekhein"))
        val contacts = loadFindContacts()
        if (contacts.isEmpty()) {
            list.addView(tv("Abhi koi contact nahi. SK Call mein jo SK ID contacts add kiye hue hain wahi yahan aate hain — SK Call khol kar contact add karein.", 13f, Color.LTGRAY).apply { setPadding(dp(8), dp(8), dp(8), dp(8)) })
            return
        }
        for ((h, nm) in contacts) list.addView(contactRow(h, nm, members.firstOrNull { it.id == "ct:$h" }))

        // quick reset to clear the ticks and show everyone again
        list.addView(tv("👥 Sab dekhein (ticks hatayein)", 14f, Color.parseColor("#93c5fd")).apply {
            setPadding(dp(8), dp(12), dp(8), dp(6))
            setOnClickListener { selected.clear(); render(LocBus.snapshot()) }
        })
    }

    private fun sectionLabel(s: String) = tv(s, 13f, Color.parseColor("#93c5fd"), bold = true).apply { setPadding(dp(8), dp(12), dp(8), dp(4)) }

    /** The SK-ID contacts (same ones added in SK Call), minus ourselves. */
    private fun loadFindContacts(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        try {
            val my = acct.handle().trim().lowercase()
            val a = JSONArray(getSharedPreferences("sk_call_contacts", Context.MODE_PRIVATE).getString("list", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i); val h = o.optString("handle").trim().lowercase()
                if (h.isNotBlank() && h != my) out.add(h to o.optString("name").ifBlank { h })
            }
        } catch (e: Exception) {}
        return out.distinctBy { it.first }
    }

    /** One device row (Find-My-Device style): tick (multi-select) + name + model/battery/last-seen.
     *  Tap it to open the details screen (Play sound, Get directions, map). */
    private fun contactRow(h: String, nm: String, m: LocBus.Member?): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2), dp(4), dp(2), dp(4)) }
        row.addView(CheckBox(this).apply {
            isChecked = selected.contains(h)
            setOnCheckedChangeListener { _, on -> if (on) selected.add(h) else selected.remove(h); applyMapSelection() }
        })
        val live = m != null && System.currentTimeMillis() - m.ts < 60_000
        val model = m?.model?.takeIf { it.isNotBlank() }
        val battTxt = if (m != null && m.batt in 0..100) "  ·  🔋${m.batt}%" else ""
        val status = when {
            m == null -> "SK ID $h  ·  ⚪ Location abhi nahi — unka SK Find on nahi"
            live -> "${model ?: "SK ID $h"}  ·  🟢 Live$battTxt"
            else -> "${model ?: "SK ID $h"}  ·  ⚪ ${ago(m.ts)}$battTxt"
        }
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; isClickable = true
            setOnClickListener { deviceDetails(h, nm, LocBus.snapshot().firstOrNull { it.id == "ct:$h" }) }
        }
        info.addView(tv("📱 ${nm.ifBlank { h }}", 15f))
        info.addView(tv(status, 12f, if (live) Color.parseColor("#34d399") else Color.LTGRAY))
        row.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(Button(this).apply {
            text = "›"; textSize = 22f; isAllCaps = false; background = null; setTextColor(Color.LTGRAY)
            setOnClickListener { deviceDetails(h, nm, LocBus.snapshot().firstOrNull { it.id == "ct:$h" }) }
        })
        return row
    }

    /** Find-My-Device style details for one contact's phone: model, last seen, battery, and actions
     *  (Play sound even on silent, Get directions, show on map). */
    private fun deviceDetails(h: String, nm: String, m: LocBus.Member?) {
        LocBus.listener = null   // leave the map screen; re-attached when we return
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0b1220")); setPadding(dp(18), dp(16), dp(18), dp(24)) }
        root.addView(bigBtn("← Wapis", "#334155") { mapScreen() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })

        val model = m?.model?.takeIf { it.isNotBlank() }
        root.addView(tv("📱 ${nm.ifBlank { h }}", 24f, bold = true))
        if (model != null) root.addView(tv(model, 15f, Color.parseColor("#93c5fd")).apply { setPadding(0, dp(2), 0, 0) })
        root.addView(tv("SK ID $h", 13f, Color.LTGRAY).apply { setPadding(0, dp(2), 0, dp(10)) })

        // last seen + battery + carrier-style line
        val live = m != null && System.currentTimeMillis() - m.ts < 60_000
        val seen = when { m == null -> "Location abhi nahi aayi — unka SK Find on nahi"; live -> "Abhi live (${ago(m.ts)})"; else -> "Aakhri bar ${ago(m.ts)}" }
        root.addView(tv("🕒 $seen", 14f, Color.WHITE).apply { setPadding(0, dp(2), 0, dp(4)) })
        if (m != null && m.batt in 0..100) {
            val icon = if (m.batt <= 15) "🪫" else "🔋"
            root.addView(tv("$icon Battery: ${m.batt}%", 14f, if (m.batt <= 15) Color.parseColor("#f87171") else Color.WHITE).apply { setPadding(0, dp(2), 0, dp(10)) })
        }

        // --- actions ---
        root.addView(bigBtn("🔊 Play sound (silent par bhi bajegi)", "#2563eb") {
            LocationService.ring(this, h)
            toast("🔊 ${nm.ifBlank { h }} ke phone par awaaz bheji — agar unka SK Find on hai to silent mode mein bhi 45s tak bajegi")
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        root.addView(bigBtn("📍 Map par dekhein", "#334155") {
            mapScreen(); main.postDelayed({ web?.evaluateJavascript("focusOn('ct:$h');", null) }, 700)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })

        root.addView(bigBtn("🧭 Get directions (raasta)", "#334155") {
            if (m == null) { toast("Location abhi nahi aayi"); return@bigBtn }
            try {
                val label = Uri.encode(nm.ifBlank { h })
                startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                    Uri.parse("geo:${m.lat},${m.lon}?q=${m.lat},${m.lon}($label)")))
            } catch (e: Exception) {
                try { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/maps/search/?api=1&query=${m.lat},${m.lon}"))) }
                catch (e2: Exception) { toast("Koi map app nahi mili") }
            }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    /** Show on the map only the ticked contacts (plus you); nothing ticked = show everyone. */
    private fun applyMapSelection() {
        if (!mapReady) return    // will be applied by render() once the map is ready
        if (selected.isEmpty()) { web?.evaluateJavascript("showAll();", null); return }
        val ids = JSONArray(); for (h in selected) ids.put("ct:$h")
        web?.evaluateJavascript("showSet(${ids});", null)
    }

    private fun ago(ts: Long): String {
        val s = (System.currentTimeMillis() - ts) / 1000
        return when { s < 15 -> "abhi"; s < 60 -> "${s}s pehle"; s < 3600 -> "${s / 60} min pehle"; else -> "${s / 3600} ghante pehle" }
    }

    // =============================================================== permissions
    private fun requestLocThenStart() {
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 81)
            return
        }
        maybeBackground()
        LocationService.start(this)
    }

    private fun maybeBackground() {
        if (Build.VERSION.SDK_INT in 29..98 && checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            try { requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 82) } catch (e: Exception) {}
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 81) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) { maybeBackground(); LocationService.start(this) }
            else toast("Location permission ke baghair Find Me nahi chalega")
        } else if (requestCode == 82) {
            LocationService.start(this)
        }
    }

    // =============================================================== helpers
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()
    private fun dlg() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
    private fun showBusy(msg: String) { hideBusy(); busy = dlg().setMessage(msg).setCancelable(false).show() }
    private fun hideBusy() { try { busy?.dismiss() } catch (e: Exception) {}; busy = null }
    private fun tv(s: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    private fun bigBtn(label: String, color: String, onClick: (View) -> Unit) = Button(this).apply {
        text = label; textSize = 17f; setTextColor(Color.WHITE); isAllCaps = false
        background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Color.parseColor(color)) }
        setPadding(dp(18), dp(14), dp(18), dp(14)); setOnClickListener(onClick)
    }
    private fun pill(label: String, onClick: (View) -> Unit) = Button(this).apply {
        text = label; textSize = 14f; setTextColor(Color.WHITE); isAllCaps = false
        background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.parseColor("#334155")) }
        setPadding(dp(14), dp(8), dp(14), dp(8)); setOnClickListener(onClick)
    }
    private fun field(hint: String, password: Boolean) = EditText(this).apply {
        this.hint = hint; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE)
        inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
    }
    private fun tvHint(s: String) = tv(s, 12f, Color.GRAY).apply { setPadding(0, 0, 0, dp(6)) }
    private fun formDialog(title: String, views: List<View>, onOk: () -> Unit) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        views.forEach { box.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }) }
        dlg().setTitle(title).setView(box).setPositiveButton("OK") { _, _ -> onOk() }.setNegativeButton("Cancel", null).show()
    }
    private fun ask(title: String, password: Boolean, hint: String, onOk: (String) -> Unit) {
        val input = field(hint, password)
        dlg().setTitle(title).setView(input).setPositiveButton("OK") { _, _ -> onOk(input.text.toString()) }.setNegativeButton("Cancel", null).show()
    }

    companion object {
        private val MAP_HTML = """
<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css"/>
<style>html,body,#map{height:100%;margin:0;background:#0b1220}</style>
<script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script></head>
<body><div id="map"></div><script>
var map=L.map('map',{zoomControl:true}).setView([24.86,67.0],11);
L.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png',{maxZoom:19,attribution:'© OpenStreetMap'}).addTo(map);
var markers={}, firstFit=true, onlyId=null, onlySet=null, lastList=[];
function setMembers(list){
  lastList=list;
  // onlyId = single person; onlySet = a chosen group of ticked contacts (you are always kept); else all
  var shown = onlyId ? list.filter(function(m){return m.id==onlyId;})
            : (onlySet ? list.filter(function(m){return m.me || onlySet.indexOf(m.id)>=0;}) : list);
  var ids={};
  shown.forEach(function(m){
    ids[m.id]=1;
    var ll=[m.lat,m.lon];
    if(markers[m.id]){markers[m.id].setLatLng(ll);}
    else{markers[m.id]=L.marker(ll).addTo(map);}
    markers[m.id].bindPopup('<b>'+(m.me?'📱 ':'')+escapeHtml(m.name)+'</b>');
  });
  for(var id in markers){ if(!ids[id]){ map.removeLayer(markers[id]); delete markers[id]; } }
  if(firstFit && shown.length){ firstFit=false;
    if(shown.length==1){ map.setView([shown[0].lat,shown[0].lon],16); }
    else{ map.fitBounds(shown.map(function(m){return [m.lat,m.lon];}),{padding:[40,40]}); }
  }
}
function focusOn(id){ if(markers[id]){ map.setView(markers[id].getLatLng(),16); markers[id].openPopup(); } }
// single-location mode: show only this person
function showOnly(id){ onlyId=id; onlySet=null; firstFit=true; setMembers(lastList); }
// show a chosen set of ticked contacts together (plus you)
function showSet(ids){ onlySet=(ids&&ids.length)?ids:null; onlyId=null; firstFit=true; setMembers(lastList); }
// back to everyone
function showAll(){ onlyId=null; onlySet=null; firstFit=true; setMembers(lastList); }
function escapeHtml(s){ return (s||'').replace(/[&<>"']/g,function(c){return {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c];}); }
</script></body></html>
""".trimIndent()
    }
}
