package pk.sktech.ytdl

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.widget.ImageView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * 📞 SK Call — call your own other phones (office, home, …) by voice, and message them.
 * Everything is end-to-end encrypted over the SK relay, so it works from anywhere (no VPN needed on
 * most networks) and nobody in the middle can hear or read it. Video call is added in an update.
 */
class CallActivity : Activity(), CallUi {
    private val client by lazy { RemoteClient(this) }
    private val acct by lazy { SkAccount(this) }
    private val mgr by lazy { CallManager.get(this) }
    private val gc by lazy { GroupCall.get() }
    private val vm by lazy { VoiceMsg(this) }
    private var gcList: LinearLayout? = null
    private var confStatus: TextView? = null                  // conference status line ("joining…", member count)
    private var confWatchdog: Runnable? = null                // fires if nobody else joins the conference
    private var confBox: LinearLayout? = null                 // the vertical stack of conference video tiles
    private val confTiles = HashMap<Int, ImageView>()         // member id → its video tile
    private val confWrap = HashMap<Int, View>()               // member id → its tile container (for removal)
    private val confNames = HashMap<Int, String>()            // member id → name (for the tile label)
    private val REQ_LOCK = 9120
    private val REQ_REC = 7340
    private val REQ_AVATAR = 7355
    private var recBtn: Button? = null
    private val main = Handler(Looper.getMainLooper())
    // A pool (not a single thread): if one network call stalls on a flaky relay, it must not block the
    // next user action behind it — that head-of-line stall is what made login hang on "Login ho raha hai…".
    private val net = Executors.newCachedThreadPool()
    private val prefs by lazy { getSharedPreferences("sk_remote_host", Context.MODE_PRIVATE) }

    private var chatBox: LinearLayout? = null
    private var statusView: TextView? = null
    private var remoteVideo: ImageView? = null   // the big, full-screen view
    private var localVideo: ImageView? = null    // the small corner PiP view
    private var callRoot: android.view.ViewGroup? = null   // the call screen root (for Picture-in-Picture)
    private var videoWrapView: View? = null      // the video area kept visible in Picture-in-Picture
    private var recTimerView: TextView? = null   // on-screen "● REC 00:12" during a recording
    private var recStartMs = 0L
    private val recTicker = object : Runnable {
        override fun run() {
            if (!ScreenRecordService.recording) { recTimerView?.visibility = View.GONE; recBtn?.text = "⏺"; return }
            val s = ((System.currentTimeMillis() - recStartMs) / 1000).toInt()
            recTimerView?.apply { visibility = View.VISIBLE; text = "● REC  %02d:%02d".format(s / 60, s % 60) }
            main.postDelayed(this, 1000)
        }
    }
    private var remoteBig = true                 // false after a tap: our camera goes big, the peer small
    private var videoBtn: Button? = null         // the 🎥 toggle, kept in sync when video auto-starts
    private var inThread = false                 // true while viewing a contact's chat thread
    private var threadContact: Contact? = null
    private var inAdmin = false                  // true while the admin panel is open (so Back returns to the list)
    private var adminKey: String? = null         // cached admin key for this session so Refresh never re-asks
    private var busy: AlertDialog? = null
    private var callingDialog: AlertDialog? = null       // the "Calling… / Cancel" dialog for an outgoing call
    @Volatile private var outgoingCancelled = false      // user tapped Cancel while the call was ringing
    private var pendingVideo = false
    private var startedAt = 0L
    private val timer = object : Runnable {
        override fun run() {
            if (mgr.inCall) { statusView?.text = "In call · " + fmtDur(System.currentTimeMillis() - startedAt); main.postDelayed(this, 1000) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
            or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyBarInsets()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerBackHandler()
        mgr.ui = this
        askNotifPermission()   // Android 13+: without this, incoming/missed-call notifications never show
        val incoming = intent?.getBooleanExtra("incoming", false) == true
        // App lock: ask for the phone's unlock before showing anything (but never block an incoming call)
        if (!incoming && !mgr.inCall && AppLock.enabled(this) && !AppLock.unlocked) showLocked() else enterApp()
    }

    /** App-wide fix: targetSdk 36 draws edge-to-edge, so content slides UNDER the status bar
     *  (time/battery/wifi) and the notch. Pad the content container by the system-bar + cutout
     *  insets so every screen sits BELOW the notification line and ABOVE the nav bar. */
    private fun applyBarInsets() {
        val content = findViewById<View>(android.R.id.content)
        content.setBackgroundColor(Color.parseColor("#0B141A"))   // dark behind the status-bar strip
        content.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                // When the keyboard (IME) opens, pad the bottom by its height so the message-input line and
                // Send button rise ABOVE the keyboard instead of hiding behind it (edge-to-edge needs this;
                // adjustResize alone does nothing here). Use the larger of nav-bar and keyboard insets.
                val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
                v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        content.requestApplyInsets()
    }

    /** Keep "Available for calls" ON by default — on first install and after every update — so calls
     *  reach this phone without the user having to re-toggle it. Only a manual OFF keeps it off. */
    private fun autoGoOnline() {
        if (prefs.getBoolean("call_off_by_user", false)) return      // user chose OFF — respect it
        if (CallService.isOnline(this)) return                        // already on
        if (!hasMicPermission()) return                               // can't run the mic FGS without it yet
        net.execute { acct.publishPub(client.myPubHex()) }
        CallService.goOnline(this)
    }

    private fun enterApp() {
        val incoming = intent?.getBooleanExtra("incoming", false) == true
        // "Accept" tapped on the incoming-call notification → answer straight away
        if (incoming && mgr.inCall && mgr.isIncoming && intent?.getBooleanExtra("accept", false) == true) {
            intent?.putExtra("accept", false)
            if (ensureMicPermission()) { mgr.accept(); callScreen(); return }
        }
        if (incoming && mgr.inCall) ringScreen(mgr.peerName) else if (mgr.inCall) callScreen() else if (gc.inGroup) conferenceScreen() else listScreen()
    }

    // ---------- app lock (WhatsApp-style) ----------
    private var prompting = false
    private fun showLocked() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(Color.parseColor("#0B141A")); setPadding(dp(24), dp(24), dp(24), dp(24)) }
        root.addView(tv("🔒 SK Call", 24f, bold = true).apply { gravity = Gravity.CENTER })
        root.addView(tv("Kholne ke liye phone ka lock / fingerprint", 14f, Color.LTGRAY).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(20)) })
        root.addView(bigBtn("🔓 Unlock", "#00A884") { promptLock() })
        setContentView(ScrollView(this).apply { addView(root) })
        promptLock()
    }
    private fun promptLock() {
        if (prompting) return
        val i = AppLock.intent(this, "SK Call", "Kholne ke liye phone ka lock lagayein")
        if (i == null) { AppLock.unlocked = true; enterApp(); return }  // phone lock hata diya → andar jaane dein
        prompting = true
        try { startActivityForResult(i, REQ_LOCK) } catch (e: Exception) { prompting = false; AppLock.unlocked = true; enterApp() }
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        val it = intent ?: return
        setIntent(it)
        if (it.getBooleanExtra("incoming", false) && mgr.inCall) {
            if (mgr.isIncoming && it.getBooleanExtra("accept", false)) {
                it.putExtra("accept", false)
                if (ensureMicPermission()) { mgr.accept(); callScreen(); return }
            }
            ringScreen(mgr.peerName)
        }
    }

    // Phone's Back button / side-swipe gesture. On targetSdk 36 the system uses predictive back and
    // IGNORES onBackPressed() (it would just finish the activity → app closes). So on Android 13+ we
    // register an OnBackInvokedCallback (see registerBackHandler) that runs the SAME handleBack() logic;
    // on older phones onBackPressed() still delivers it.
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { handleBack() }

    /** Back navigation that keeps us INSIDE the app: a chat thread → contacts list; the main list or a
     *  call → background (never close), like WhatsApp, so "Available for calls" keeps running. */
    private fun handleBack() {
        if (inAdmin) { adminBack(); return }
        if (inThread && !mgr.inCall) { listScreen(); return }
        // During a call, Back must NOT end it: a video call shrinks to a floating window, any call
        // otherwise just goes to the background (it keeps running via the foreground service).
        if (mgr.inCall) {
            // video call → try the small floating window; if PiP is off for the app, just background it
            if (!(mgr.videoOn && Build.VERSION.SDK_INT >= 26 && enterCallPip())) moveTaskToBack(true)
            return
        }
        if (gc.inGroup) { moveTaskToBack(true); return }   // conference keeps running in the background
        if (inThread) { listScreen(); return }             // from a chat thread → contacts list
        // On the main list: Back (incl. side-swipe) must NOT close SK Call — background it like WhatsApp,
        // so "Available for calls" keeps running and incoming calls still reach this phone.
        moveTaskToBack(true)
    }

    /** API 33+: route the predictive-back gesture through handleBack() so Back navigates inside the app
     *  instead of the system finishing the activity (which closed the whole app on targetSdk 36). */
    @android.annotation.TargetApi(33)
    private fun registerBackHandler() {
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            android.window.OnBackInvokedCallback { handleBack() })
    }

    override fun onResume() {
        super.onResume(); mgr.ui = this
        if (!mgr.inCall && AppLock.enabled(this) && !AppLock.unlocked && !prompting) showLocked()
        guardActive()
    }

    /** Enforce an admin block the moment the app comes to the foreground: lock instantly if the last
     *  known state was "blocked", then confirm over the network and lock/unlock accordingly. */
    private fun guardActive() {
        if (!acct.isLoggedIn()) return
        if (acct.blockedCached() && !mgr.inCall) lockedScreen("Aapka account owner ne block kar diya hai. Owner se baat karein.")
        net.execute {
            val active = acct.myActive()
            main.post {
                if (isFinishing) return@post
                if (!active && !mgr.inCall) { CallService.goOffline(this); lockedScreen("Aapka account owner ne block kar diya hai. Owner se baat karein.") }
            }
        }
    }
    override fun onStop() { super.onStop(); if (AppLock.enabled(this)) AppLock.unlocked = false }
    override fun onDestroy() { if (mgr.ui === this) mgr.ui = null; super.onDestroy() }

    data class Contact(val handle: String, val name: String, val pub: String)

    // ============================================================== account gate
    private fun listScreen() {
        inThread = false; inAdmin = false
        if (!acct.isLoggedIn()) { accountGate(); return }
        autoGoOnline()   // "Available for calls" stays ON by default (across installs/updates) unless the user turned it off
        // Ask ONCE (automatically, not hidden behind the toggle) to allow background running. Without this
        // the phone's battery optimiser kills the call-listener in Doze and calls stop arriving when the
        // app is closed — this is the one setting the app genuinely cannot set by itself. Only shown if
        // the user is meant to be online and isn't already exempt, so there is no "setting ka chakkar".
        if (CallService.isOnline(this) && !prefs.getBoolean("call_off_by_user", false)) main.postDelayed({ askBatteryExemption() }, 600)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B141A")); setPadding(dp(14), dp(8), dp(14), dp(16)) }
        val who = acct.displayName().ifBlank { acct.handle() }
        root.addView(chatRow(who, "Meri SK ID: ${acct.handle()}  ·  tap: photo / naam / logout", acct.handle()) { profileMenu() })

        val sw = Switch(this).apply {
            text = "  Available for calls (is phone par call aa sakein)"; setTextColor(Color.WHITE); textSize = 15f
            isChecked = CallService.isOnline(this@CallActivity)
            setOnCheckedChangeListener { _, on ->
                if (on) {
                    prefs.edit().putBoolean("call_off_by_user", false).apply()
                    if (ensureMicPermission()) {
                        net.execute { acct.publishPub(client.myPubHex()) }
                        CallService.goOnline(this@CallActivity); toast("Ab aap ki SK ID par call aa sakti hai")
                        askBatteryExemption()   // so calls arrive even with the app closed (background)
                    } else isChecked = false
                } else {
                    prefs.edit().putBoolean("call_off_by_user", true).apply()   // remember the user's choice
                    CallService.goOffline(this@CallActivity); toast("Calls band")
                }
            }
        }
        root.addView(sw, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })

        // Dial / Call log / Voice ab upar WhatsApp-style tabs mein hain — yahan sirf Contacts tab ka content.
        root.addView(card("👥  Group call (2–8 bande ek saath)", if (gc.inGroup) "Jaari: ${gc.groupName} — tap karke khole" else "Ek group code se sab milkar baat karein") { groupCallScreen() })
        root.addView(card("❓  Istemal ka tareeqa (Guide)", "Sab kuch kaise chalana hai — Roman Urdu") { callGuide() })

        root.addView(tv("Contacts", 15f, waGreen(), bold = true).apply { setPadding(dp(4), dp(16), 0, dp(6)) })
        val contacts = loadContacts()
        presenceDots.clear()
        if (contacts.isEmpty())
            root.addView(tv("Abhi koi contact nahi. Neeche hare button se kisi ki SK ID add karein, phir call/message.", 13f, waSub()).apply { setPadding(dp(4), dp(8), 0, dp(8)) })
        for (c in contacts) root.addView(contactRow(c) { contactThread(c) })
        refreshPresence(contacts)   // light up a green dot for whoever is online right now

        // fixed green top bar + scrolling content + a WhatsApp-style green FAB for a new contact
        val sv = ScrollView(this).apply { addView(root); layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B141A"))
            addView(topBar("SK Call"))
            addView(tabBar(0))
            addView(sv)
        }
        val fab = TextView(this).apply {
            text = "＋"; textSize = 28f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(waGreen()) }
            setOnClickListener { addContact() }
        }
        val frame = FrameLayout(this).apply {
            addView(col, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(fab, FrameLayout.LayoutParams(dp(60), dp(60)).apply {
                gravity = Gravity.BOTTOM or Gravity.END; setMargins(0, 0, dp(20), dp(24))
            })
        }
        setContentView(frame)
        // keep the registry's public key matching THIS device, so contacts' sealed voice notes/calls
        // reach the real you (otherwise an old/other-device key would make messages undecryptable)
        net.execute { acct.publishPub(client.myPubHex()) }
        // admin may have BLOCKED this account — check quietly in the background (accounts are active by default)
        net.execute { if (!acct.myActive()) main.post { lockedScreen("Aapka account owner ne block kar diya hai. Owner se baat karein.") } }
        // pull any voice messages waiting in the relay mailbox (offline-safe delivery)
        pollInbox()
    }

    // ============================================================== group call
    private fun groupCallScreen() {
        if (!gc.inGroup) { groupJoinForm(); return }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B141A")); setPadding(dp(16), dp(16), dp(16), dp(16)) }
        root.addView(tv("👥 Group call", 22f, bold = true))
        root.addView(tv("Group: ${gc.groupName}", 15f, Color.parseColor("#93c5fd")).apply { setPadding(0, dp(4), 0, dp(2)) })
        root.addView(tv("Isi group ka naam + password doosre logon ko bhejein — woh SK Call → Group call mein wahi daal kar aa jayenge (2–8 tak). Sab ek dusre ko sun sakte hain. End-to-end encrypted.", 12f, Color.LTGRAY).apply { setPadding(0, 0, 0, dp(12)) })

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        gcList = list
        root.addView(list)

        val mute = Switch(this).apply {
            text = "  Apna mic band (mute)"; setTextColor(Color.WHITE); textSize = 15f; isChecked = gc.isMuted
            setOnCheckedChangeListener { _, on -> gc.setMuted(on) }
        }
        root.addView(mute, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        val spk = Switch(this).apply {
            text = "  Speaker (loud)"; setTextColor(Color.WHITE); textSize = 15f; isChecked = true
            setOnCheckedChangeListener { _, on -> gc.setSpeaker(this@CallActivity, on) }
        }
        root.addView(spk, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        root.addView(bigBtn("📴 Group call se niklein", "#dc2626") { gc.ui = null; gc.leave(this); listScreen() },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        root.addView(bigBtn("← Wapis (call jaari rahegi)", "#1F2C34") { listScreen() },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })

        setContentView(ScrollView(this).apply { addView(root) })
        gc.ui = object : GroupCall.Ui {
            override fun onMembers(l: List<GroupCall.Member>) { main.post { renderGroup(l) } }
            override fun onJoined() {}
            override fun onLeft() { main.post { if (gcList != null) listScreen() } }
        }
        renderGroup(emptyList())
    }

    private fun renderGroup(members: List<GroupCall.Member>) {
        val list = gcList ?: return
        list.removeAllViews()
        list.addView(tv("Members (${members.size})", 16f, bold = true).apply { setPadding(0, 0, 0, dp(6)) })
        if (members.isEmpty()) list.addView(tv("Judne ka intezaar… doosre log group code daal kar aayenge.", 13f, Color.LTGRAY))
        for (m in members) {
            val talk = if (m.talking) "🎙️" else "👤"
            list.addView(card("$talk  ${m.name}", "") {})
        }
    }

    // ============================================================== conference (video tiles, from a 1:1 call)
    /** Pick contacts to pull into a conference. Works both from a 1:1 call (startConference) and from
     *  inside a running conference (gc.invite). Up to 4 at a time. */
    private fun conferencePicker() {
        val contacts = loadContacts()
        if (contacts.isEmpty()) { toast("Pehle contact add karein"); return }
        val names = contacts.map { it.name.ifBlank { it.handle } }.toTypedArray()
        val picked = BooleanArray(contacts.size)
        dlg().setTitle("Conference mein add karein (max 4)")
            .setMultiChoiceItems(names, picked) { _, which, isChecked -> picked[which] = isChecked }
            .setPositiveButton("Add") { _, _ ->
                val chosen = contacts.filterIndexed { i, _ -> picked[i] }.take(4)
                if (chosen.isEmpty()) return@setPositiveButton
                if (!ensureMicPermission()) { toast("Microphone permission chahiye"); return@setPositiveButton }
                if (gc.inGroup) {
                    // already in a conference → ring each straight into this group
                    for (c in chosen) gc.invite(this, c.handle, c.pub, c.name.ifBlank { c.handle })
                    toast("Ring ho raha hai…")
                } else if (mgr.inCall) {
                    // upgrade the current 1:1 call into a conference with these contacts
                    mgr.startConference(this, chosen.map { Triple(it.handle, it.pub, it.name.ifBlank { it.handle }) })
                    toast("Conference shuru — ring ho raha hai…")
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    // ============================================================== call log (all calls, one tab)
    private fun callLog() {
        inThread = false; inAdmin = false
        val contacts = loadContacts()
        val calls = vm.listCalls()
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B141A")); setPadding(dp(8), dp(8), dp(8), dp(16)) }
        if (calls.length() == 0)
            list.addView(tv("Abhi koi call nahi. Jab aap call karenge ya aap ko call aayegi, yahan log banega.", 14f, waSub()).apply { setPadding(dp(10), dp(16), dp(10), dp(10)) })
        for (i in 0 until calls.length()) {
            val o = calls.getJSONObject(i)
            val handle = o.optString("to").ifBlank { o.optString("from") }
            val name = contacts.firstOrNull { it.handle == handle }?.name?.ifBlank { handle } ?: handle
            val out = o.optString("dir") == "out"
            val missed = o.optBoolean("missed")
            val video = o.optString("call") == "video"
            val dur = o.optInt("dur")
            val icon = if (video) "📹" else "📞"
            val arrow = if (out) "↗" else "↙"
            val head = when { missed -> if (video) "Missed video call" else "Missed call"; out -> "Outgoing"; else -> "Incoming" }
            val tail = if (dur > 0) "  ·  ${dur / 60}:${"%02d".format(dur % 60)}" else ""
            val color = if (missed) Color.parseColor("#F15C6D") else Color.parseColor("#E9EDEF")
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isClickable = true
                setPadding(dp(12), dp(12), dp(12), dp(12))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            }
            row.addView(avatar(name, 44, handle))
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(tv(name, 16f, color, bold = true))
            info.addView(tv("$icon $arrow  $head$tail  ·  ${timeShort(o.optLong("ts"))}", 12f, if (missed) color else waSub()))
            row.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            // call-back buttons (voice / video)
            row.addView(Button(this).apply { text = "📞"; textSize = 18f; isAllCaps = false; background = null
                setOnClickListener { val c = contacts.firstOrNull { it.handle == handle } ?: Contact(handle, name, ""); pendingVideo = false; startCall(c) } })
            row.addView(Button(this).apply { text = "🎥"; textSize = 18f; isAllCaps = false; background = null
                setOnClickListener { val c = contacts.firstOrNull { it.handle == handle } ?: Contact(handle, name, ""); pendingVideo = true; startCall(c) } })
            list.addView(row)
        }
        vm.markCallsSeen()   // opening the log clears the missed badge
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B141A"))
            addView(topBar("📞 Call log"))
            addView(tabBar(2))
            addView(ScrollView(this@CallActivity).apply { addView(list) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        setContentView(col)
    }

    private fun conferenceScreen() {
        inThread = false; inAdmin = false
        confTiles.clear(); confWrap.clear(); confNames.clear()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B141A")); setPadding(dp(14), dp(14), dp(14), dp(14)) }
        // header: a real Back arrow so the user can always leave the conference and return to the normal
        // (1:1 / list) screen — this is the "wapas normal calling par aa jaye" button.
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(Button(this@CallActivity).apply { text = "←"; textSize = 20f; setTextColor(Color.WHITE); isAllCaps = false; background = null
                setOnClickListener { leaveConference() } })
            addView(tv("👥 Conference", 22f, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        })
        confStatus = tv("Jurr rahe hain… doosre logon ka intezaar", 12f, Color.parseColor("#93c5fd")).apply { setPadding(0, dp(4), 0, dp(8)) }
        root.addView(confStatus)

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        confBox = box
        root.addView(ScrollView(this).apply { addView(box) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // controls: mute / speaker / video / switch / add / leave (icon-only, one row)
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(4)) }
        fun lp() = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(4); marginEnd = dp(4) }
        var muted = gc.isMuted; var speaker = true
        val muteBtn = iconBtn(if (muted) "🔇" else "🎤") { }
        muteBtn.setOnClickListener { muted = !muted; gc.setMuted(muted); muteBtn.text = if (muted) "🔇" else "🎤" }
        val spkBtn = iconBtn("🔊") { }
        spkBtn.setOnClickListener { speaker = !speaker; gc.setSpeaker(this, speaker); spkBtn.text = if (speaker) "🔊" else "🔈" }
        val vidBtn = iconBtn(if (gc.videoOn) "🎥" else "📷") { }
        vidBtn.setOnClickListener {
            if (gc.videoOn) { gc.stopVideo(); vidBtn.text = "📷" }
            else if (ensureCamPermission()) { gc.startVideo(this, front = true); vidBtn.text = "🎥" }
        }
        val swBtn = iconBtn("🔄") { gc.switchCamera() }
        val addBtn = iconBtn("👥") { conferencePicker() }
        val leaveBtn = iconBtn("📞", "#dc2626") { leaveConference() }
        controls.addView(muteBtn, lp()); controls.addView(spkBtn, lp()); controls.addView(vidBtn, lp())
        controls.addView(swBtn, lp()); controls.addView(addBtn, lp()); controls.addView(leaveBtn, lp())
        root.addView(controls)
        setContentView(root)

        gc.ui = object : GroupCall.Ui {
            override fun onMembers(l: List<GroupCall.Member>) { main.post { renderConfMembers(l) } }
            override fun onJoined() {}
            override fun onLeft() { main.post { if (confBox != null) listScreen() } }
            override fun onVideoTile(id: Int, jpeg: ByteArray) { main.post {
                val iv = ensureConfTile(id, confNames[id] ?: "Member")
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.let { iv.setImageBitmap(it) }
            } }
            override fun onVideoStopped(id: Int) { main.post { confTiles[id]?.setImageBitmap(null) } }
        }
        renderConfMembers(emptyList())
        // If nobody else joins within 30s the conference effectively didn't connect — tell the user and
        // let them go back to normal calling instead of being stuck on an empty "2nd screen".
        confWatchdog?.let { main.removeCallbacks(it) }
        val w = Runnable {
            if (confBox != null && confTiles.isEmpty())
                confStatus?.text = "Abhi koi aur nahi jura. ← se wapas aa kar normal call karein, ya 👥 se logon ko bulayein."
        }
        confWatchdog = w; main.postDelayed(w, 30_000)
    }

    /** Leave the conference cleanly and return to the normal contacts/list screen. */
    private fun leaveConference() {
        confWatchdog?.let { main.removeCallbacks(it) }; confWatchdog = null
        gc.ui = null
        try { gc.leave(this) } catch (e: Exception) {}
        listScreen()
    }

    private fun ensureConfTile(id: Int, name: String): ImageView {
        confNames[id] = name
        confTiles[id]?.let { return it }
        val box = confBox ?: return ImageView(this)
        val wrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(200)).apply { topMargin = dp(8) }
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.parseColor("#111B21")) }
            clipToOutline = true
        }
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        wrap.addView(iv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        wrap.addView(tv(name, 13f, Color.WHITE, bold = true).apply { setPadding(dp(8), dp(3), dp(8), dp(3)); setBackgroundColor(Color.argb(150, 0, 0, 0)) },
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
        box.addView(wrap)
        confTiles[id] = iv; confWrap[id] = wrap
        return iv
    }

    private fun renderConfMembers(l: List<GroupCall.Member>) {
        val box = confBox ?: return
        for (m in l) ensureConfTile(m.id, m.name)
        val present = l.map { it.id }.toSet()
        val gone = confTiles.keys.filter { it !in present }
        for (id in gone) { confWrap[id]?.let { box.removeView(it) }; confTiles.remove(id); confWrap.remove(id); confNames.remove(id) }
        // status line + watchdog: as soon as someone else is in, stop warning about an empty conference
        if (l.isNotEmpty()) {
            confWatchdog?.let { main.removeCallbacks(it) }; confWatchdog = null
            confStatus?.text = "Conference · ${l.size} + aap"
        }
    }

    private fun groupJoinForm() {
        if (!ensureMicPermission()) { toast("Group call ke liye microphone permission chahiye"); return }
        val nm = field("Group ka naam (e.g. ghar-wale)", false)
        val pw = field("Group password (sab same rakhein)", true)
        formDialog("Group call", listOf(tvHint("Jo bhi yehi naam + password daalega woh is call mein shaamil ho jayega (2–8 tak)."), nm, pw)) {
            val n = nm.text.toString().trim(); val p = pw.text.toString()
            if (n.length < 2 || p.length < 4) { toast("Group ka naam aur kam az kam 4 character ka password daalein"); return@formDialog }
            gc.join(this, n, p, acct.displayName().ifBlank { acct.handle() })
            groupCallScreen()
        }
    }

    private fun accountGate() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setBackgroundColor(Color.parseColor("#0B141A")); setPadding(dp(22), dp(40), dp(22), dp(22)) }
        root.addView(tv("📞 SK Call", 26f, bold = true).apply { gravity = Gravity.CENTER })
        root.addView(tv("Apni SK ID banayein — har banday ki alag, unique ID. Isi ID + password se kisi bhi phone par login. End-to-end encrypted.", 13f, Color.LTGRAY).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(26)) })
        root.addView(bigBtn("Nayi SK ID banayein", "#00A884") { signupForm() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })
        root.addView(bigBtn("Login (pehle se ID hai)", "#1F2C34") { loginForm() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })
        root.addView(bigBtn("❓ Istemal ka tareeqa (Guide)", "#1F2C34") { callGuide() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(ScrollView(this).apply { addView(root) })
    }

    // ============================================================== user guide (Roman Urdu)
    private fun callGuide() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B141A")); setPadding(dp(18), dp(18), dp(18), dp(28)) }
        root.addView(tv("📞 SK Call — Istemal ka tareeqa", 22f, bold = true))
        root.addView(bigBtn("← Wapis", "#1F2C34") { if (acct.isLoggedIn()) listScreen() else accountGate() },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(10); bottomMargin = dp(6) })
        fun sec(h: String, b: String) {
            root.addView(tv(h, 17f, Color.parseColor("#93c5fd"), bold = true).apply { setPadding(0, dp(16), 0, dp(4)) })
            root.addView(tv(b, 14f, Color.parseColor("#e5e7eb")))
        }
        sec("1) SK ID banayein / Login",
            "• Pehli dafa “Nayi SK ID banayein”. SK ID aap ki pasand ka username (jaise ali_khan) YA apna mobile number ho sakta hai — dono chalega aur har banday ki alag hoti hai.\n" +
            "• Password rakhein (kam az kam 4). Yehi SK ID + password kisi bhi phone par login ke liye.\n" +
            "• Nayi ID banane ke baad owner (admin) use activate karega, tab chalegi.")
        sec("2) Call lene ke liye “Available for calls” on karein",
            "• Upar wala switch on karein aur microphone ki ijazat de dein — tabhi aap ki ID par call aa sakti hai.\n" +
            "• App band hone par bhi call aaye (jaise WhatsApp): jab pehli baar switch on karenge to “battery optimisation se chhoot” maangi jayegi — “Ijazat dein” dabayein.\n" +
            "• Xiaomi/Redmi, Oppo, Vivo, Realme, Samsung, Infinix, Tecno par: Settings → Apps → SK Call → “Autostart” on karein aur battery ko “No restrictions/Unrestricted” rakhein. Warna phone band app ki service maar deta hai aur call nahi aati.")
        sec("3) Contact add karein",
            "• “Contact add karein” → us banday ki SK ID (username ya mobile number) likhein → naam de dein.")
        sec("4) Call / Video / Message / Voice message",
            "• Kisi contact par tap karein: Voice call, Video call, Message, ya “Voice message bhejein”.")
        sec("5) Group call (2–8 bande ek saath)",
            "• “Group call” → ek group ka naam + password (jo sab mil kar tay karein) → “Join”.\n" +
            "• Baaki log bhi apne SK Call mein → Group call → wahi naam+password daal kar aa jayein. Sab ek dusre ko sunenge.\n" +
            "• Mic mute, Speaker aur niklein ke buttons neeche hain.")
        sec("6) Voice message (ek ya kai logon ko)",
            "• Contact ke menu se “Voice message bhejein” → record karein → “Bhejein”. Banda offline bhi ho to bhi jab online aayega usay mil jayegi.\n" +
            "• “Voice message (kai logon ko)” se ek baar record karke kai contacts ko bhej sakte hain.\n" +
            "• Aane wali messages “Voice messages” screen mein — tap karke sunein, der tak daba kar delete.")
        sec("7) Owner / Admin panel",
            "• Sirf owner: profile (SK ID) par tap → “Admin panel” → admin key (pehli dafa jo daalein wahi set ho jati hai — yaad rakhein).\n" +
            "• Users ki list dikhegi — jise chahein Activate ya Block karein. Yehi control SK Find par bhi lagta hai.")
        sec("8) Privacy",
            "• Har call, message, group call aur voice note end-to-end encrypted hai — beech mein koi (relay bhi) nahi sun/parh sakta. Kuch bhi record ya save nahi hota.")
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun profileMenu() {
        val lockLabel = if (AppLock.enabled(this)) "🔒  App lock: ON (band karein)" else "🔒  App lock: OFF (chaloo karein)"
        val hasPhoto = avatarFile(acct.handle()).exists()
        val photoLabel = if (hasPhoto) "🖼  Meri profile photo (badlein / hatayein)" else "🖼  Meri profile photo lagayein"
        dlg().setTitle("SK ID: ${acct.handle()}")
            .setItems(arrayOf(photoLabel, "✏️  Naam badlein", lockLabel, "🛠  Admin panel (owner)", "🚪  Logout")) { _, i ->
                when (i) {
                    0 -> myAvatarMenu()
                    1 -> ask("Aapka naam", false, "Jo doosron ko dikhe") { n -> if (n.isNotBlank()) net.execute { acct.setDisplayName(n.trim()); main.post { listScreen() } } }
                    2 -> toggleAppLock()
                    3 -> adminPanel()
                    4 -> dlg().setTitle("Logout?").setMessage("Is phone se logout ho jayenge. Dobara isi SK ID + password se login kar sakte hain.")
                        .setPositiveButton("Logout") { _, _ -> acct.logout(); CallService.goOffline(this); listScreen() }.setNegativeButton("Cancel", null).show()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun toggleAppLock() {
        if (AppLock.enabled(this)) {
            AppLock.setEnabled(this, false); toast("App lock band kar diya")
        } else {
            if (!AppLock.deviceSecure(this)) { toast("Pehle phone par screen lock / fingerprint / PIN set karein, phir App lock chaloo karein"); return }
            AppLock.setEnabled(this, true); AppLock.unlocked = true
            toast("App lock chaloo — ab har dafa kholne par fingerprint/PIN maanga jayega")
        }
    }

    // ============================================================== admin panel (app owner only)
    private fun adminPanel() {
        // Refresh / re-entry within the same session reuses the key the owner already typed — so it does
        // NOT ask for the admin code again every time (the user's complaint). Back/logout clears it.
        adminKey?.let { openAdmin(it); return }
        ask("Admin key", true, "Sirf aap ke paas — pehli baar jo dalen wahi set ho jayegi") { key ->
            if (key.length < 6) { toast("Admin key kam az kam 6 characters"); return@ask }
            openAdmin(key)
        }
    }

    private fun openAdmin(key: String) {
        showBusy("Khol rahe hain…")
        net.execute {
            val users = acct.adminList(key)
            main.post {
                hideBusy()
                if (users == null) { adminKey = null; toast("Admin key galat ya relay se raabta nahi") }
                else { adminKey = key; adminListScreen(key, users) }
            }
        }
    }

    private fun adminListScreen(key: String, users: JSONArray) {
        inAdmin = true
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B141A")); setPadding(dp(16), dp(16), dp(16), dp(16)) }
        root.addView(bigBtn("← Wapis", "#1F2C34") { adminBack() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        root.addView(tv("🛠 Admin — SK Call users", 20f, bold = true))
        root.addView(tv("Kaun log aapki app use kar rahe hain. 🟢 online abhi · ⚪ offline. Activate/Block/Delete aapki permission se.", 12f, Color.LTGRAY).apply { setPadding(0, dp(4), 0, dp(10)) })
        root.addView(bigBtn("⟳ Refresh", "#1F2C34") { adminPanel() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        if (users.length() == 0) root.addView(tv("Abhi koi user nahi.", 14f, Color.LTGRAY))
        val now = System.currentTimeMillis()
        for (i in 0 until users.length()) {
            val u = users.getJSONObject(i)
            val h = u.optString("handle"); val nm = u.optString("name"); val active = u.optBoolean("active")
            val lastSeen = u.optLong("lastSeen", 0L)
            val ver = u.optString("ver")   // app version this ID is running ("" = old app that doesn't report it)
            val online = lastSeen > 0 && now - lastSeen < 150_000   // seen within ~2.5 min = online now
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.parseColor("#111B21")) }
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(tv("${if (online) "🟢" else "⚪"} ${nm.ifBlank { h }}  ·  ${if (active) "Active" else "🔴 Blocked"}", 16f))
            info.addView(tv("SK ID $h  ·  ${if (online) "online abhi" else if (lastSeen > 0) "aakhri bar " + agoShort(now - lastSeen) else "kabhi online nahi"}", 12f, Color.LTGRAY))
            info.addView(tv("App version: ${if (ver.isNotBlank()) "v$ver" else "purana (report nahi karta)"}", 12f, Color.parseColor("#7FB4A6")))
            row.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(chip(if (active) "Block" else "Activate") {
                showBusy("…")
                net.execute {
                    val ok = acct.adminSetActive(key, h, !active)
                    main.post { hideBusy(); if (!ok) toast("Nahi ho saka"); else { toast(if (!active) "Activate ho gaya" else "Block ho gaya"); openAdmin(key) } }
                }
            })
            row.addView(chip("Delete", "#dc2626") {
                AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Account delete?")
                    .setMessage("${nm.ifBlank { h }} (SK ID $h) ka account mukammal delete ho jayega — iski voice-note mailbox bhi. Yeh SK ID dobara li ja sakegi. Aage barhein?")
                    .setPositiveButton("Delete") { _, _ ->
                        showBusy("Delete kar rahe hain…")
                        net.execute {
                            val ok = acct.adminDelete(key, h)
                            main.post { hideBusy(); if (!ok) toast("Delete nahi ho saka"); else { toast("Account delete ho gaya"); openAdmin(key) } }
                        }
                    }
                    .setNegativeButton("Rehne dein", null).show()
            })
            root.addView(row)
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    /** Short "kitni der pehle" label for the admin online list. */
    private fun agoShort(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 90 -> "abhi abhi"
            s < 3600 -> "${s / 60} min pehle"
            s < 86400 -> "${s / 3600} ghante pehle"
            else -> "${s / 86400} din pehle"
        }
    }

    /** Leave the admin panel: back to the lock screen if this account itself is blocked, else the list.
     *  Clears the cached admin key so the next entry asks for it again (but Refresh while inside does not). */
    private fun adminBack() {
        inAdmin = false; adminKey = null
        if (acct.blockedCached()) lockedScreen("Aapka account owner ne block kar diya hai. Owner se baat karein.") else listScreen()
    }

    // ============================================================== locked (pending admin approval / blocked)
    private fun lockedScreen(msg: String) {
        inAdmin = false
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setBackgroundColor(Color.parseColor("#0B141A")); setPadding(dp(22), dp(50), dp(22), dp(22)) }
        root.addView(tv("🔒 SK Call", 24f, bold = true).apply { gravity = Gravity.CENTER })
        root.addView(tv(msg, 14f, Color.LTGRAY).apply { gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(26)) })
        root.addView(bigBtn("⟳ Dobara check karein", "#00A884") { recheckActive() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        root.addView(bigBtn("🛠 Admin panel (owner)", "#1F2C34") { adminPanel() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        root.addView(bigBtn("🚪 Logout", "#dc2626") { acct.logout(); CallService.goOffline(this); listScreen() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun recheckActive() {
        showBusy("Check kar rahe hain…")
        net.execute {
            val active = acct.myActive()
            main.post { hideBusy(); if (active) { toast("Activate ho gaya ✅"); listScreen() } else toast("Abhi bhi admin ki approval ka intezaar") }
        }
    }

    // ============================================================== signup / login
    private fun signupForm() {
        val id = field("SK ID — username YA mobile number", false)
        val nm = field("Aapka naam", false)
        val pw = field("Password", true)
        formDialog("Nayi SK ID", listOf(tvHint("Username (a–z, 0–9, _ . — 3 se 24) ya apna mobile number. Dono unique honge."), id, nm, pw)) {
            val h = SkAccount.canonId(id.text.toString()) ?: run { toast("SK ID theek nahi — username (a–z, 0–9, _ .) ya 10–15 digit ka mobile number"); return@formDialog }
            val p = pw.text.toString()
            if (p.length < 4) { toast("Password kam az kam 4 characters"); return@formDialog }
            showBusy("SK ID bana rahe hain…")
            net.execute {
                val r = acct.signup(h, p, nm.text.toString().trim(), client.myPubHex(), loadContactsJson())
                main.post {
                    hideBusy()
                    when {
                        r.ok -> { toast("SK ID ban gayi: $h"); listScreen() }
                        r.reason == "taken" -> toast("Yeh SK ID li ja chuki hai — koi doosri ID chunein")
                        r.reason == "net" -> toast("Internet/relay se raabta nahi ho saka")
                        else -> toast("Nahi ban saki (${r.reason})")
                    }
                }
            }
        }
    }

    private fun loginForm() {
        val id = field("SK ID (username ya mobile number)", false)
        val pw = field("Password", true)
        formDialog("Login", listOf(id, pw)) {
            val h = SkAccount.canonId(id.text.toString())
            val p = pw.text.toString()
            if (h == null || p.isEmpty()) { toast("SK ID (username ya mobile number) aur password likhein"); return@formDialog }
            showBusy("Login ho raha hai…")
            net.execute {
                val r = acct.login(h, p)
                main.post {
                    hideBusy()
                    when {
                        r.ok -> {
                            if (r.enc.isNotEmpty()) getSharedPreferences("sk_call_contacts", Context.MODE_PRIVATE).edit().putString("list", r.enc).apply()
                            if (r.active) { toast("Login ho gaya"); listScreen() }
                            else lockedScreen("Yeh SK ID owner ne block kar di hai. Owner se baat karein.")
                        }
                        r.reason == "badpass" -> toast("SK ID ya password galat")
                        r.reason == "notfound" -> toast("Yeh SK ID maujood nahi — pehle banayein")
                        else -> toast("Login nahi hua (${r.reason})")
                    }
                }
            }
        }
    }

    // ============================================================== contacts
    private fun addContact() {
        ask("Contact ki SK ID", false, "Username ya mobile number") { raw ->
            val h = SkAccount.canonId(raw) ?: run { toast("SK ID theek nahi (username ya mobile number)"); return@ask }
            if (h == acct.handle()) { toast("Ye to aap ki apni ID hai"); return@ask }
            showBusy("Dhoond rahe hain…")
            net.execute {
                val found = acct.lookup(h)
                main.post {
                    hideBusy()
                    if (found == null) { toast("Yeh SK ID abhi maujood nahi (us banday ne banai/online hui ho)"); return@post }
                    ask("Naam (optional)", false, "Is contact ka naam") { nm ->
                        val list = loadContacts().filter { it.handle != h }.toMutableList()
                        list.add(Contact(h, nm.trim().ifBlank { found.name.ifBlank { h } }, found.pub))
                        saveContacts(list)
                        toast("Contact add ho gaya"); listScreen()
                    }
                }
            }
        }
    }

    /** Dial pad: type / tap any SK ID or mobile number and call directly. If it's a saved contact the
     *  name shows; if not, a Save option appears so it can be added in one tap. */
    private fun dialPad() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B141A")); setPadding(dp(16), dp(10), dp(16), dp(16)) }
        root.addView(tv("SK ID mein number aur alphabet dono ho sakte hain — field par tap karke poora keyboard (abc + 123) khulta hai, ya niche ke number pad se digits.", 12f, waSub()).apply { setPadding(dp(2), dp(4), dp(2), 0) })

        val display = EditText(this).apply {
            hint = "SK ID ya number (abc + 123)"; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE); textSize = 24f
            gravity = Gravity.CENTER
            // full text keyboard: letters AND numbers (SK IDs can contain both)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.parseColor("#111B21")) }
            setPadding(dp(14), dp(16), dp(14), dp(16))
            isFocusableInTouchMode = true
        }
        root.addView(display, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10); bottomMargin = dp(6) })
        // a clear button to summon the full qwerty keyboard (letters + numbers)
        root.addView(bigBtn("⌨  Keyboard (abc + 123)", "#1F2C34") {
            display.requestFocus()
            try { (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .showSoftInput(display, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) } catch (e: Exception) {}
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })

        // live "saved name" / "not saved" hint under the display
        val hint = tv("", 14f, waSub()).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(8)) }
        root.addView(hint)
        fun matchContact(): Contact? {
            val id = SkAccount.canonId(display.text.toString()) ?: return null
            return loadContacts().firstOrNull { it.handle == id }
        }
        fun refreshHint() {
            val raw = display.text.toString().trim()
            if (raw.isBlank()) { hint.text = ""; return }
            val id = SkAccount.canonId(raw)
            if (id == null) { hint.text = "⚠️ SK ID theek nahi"; hint.setTextColor(Color.parseColor("#f87171")); return }
            val c = loadContacts().firstOrNull { it.handle == id }
            if (c != null) { hint.text = "✔ ${c.name.ifBlank { c.handle }} (saved)"; hint.setTextColor(waGreen()) }
            else { hint.text = "Yeh number save nahi — call ke baad Save kar sakte hain"; hint.setTextColor(waSub()) }
        }
        display.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) { refreshHint() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })

        // number keypad (1-9, *, 0, #) + backspace — for number-based IDs; username bhi type ho sakta hai
        val keys = listOf("1","2","3","4","5","6","7","8","9","*","0","#")
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var rowk: LinearLayout? = null
        keys.forEachIndexed { idx, k ->
            if (idx % 3 == 0) { rowk = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }; grid.addView(rowk, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }) }
            val b = TextView(this).apply {
                text = k; textSize = 24f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
                background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.parseColor("#1F2C34")) }
                setPadding(0, dp(16), 0, dp(16))
                setOnClickListener { display.append(k) }
            }
            rowk!!.addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
        }
        root.addView(grid, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        root.addView(bigBtn("⌫  Mitao", "#1F2C34") {
            val t = display.text.toString(); if (t.isNotEmpty()) display.setText(t.substring(0, t.length - 1)); display.setSelection(display.text.length)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })

        // helper: resolve the typed id into a Contact (saved or a fresh one) then act
        fun dialedContact(): Contact? {
            val id = SkAccount.canonId(display.text.toString()) ?: run { toast("SK ID theek nahi (username ya mobile number)"); return null }
            if (id == acct.handle()) { toast("Ye to aap ki apni ID hai"); return null }
            return matchContact() ?: Contact(id, "", "")
        }

        val callRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        callRow.addView(bigBtn("📞  Voice", "#16a34a") { dialedContact()?.let { pendingVideo = false; startCall(it) } },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        callRow.addView(bigBtn("🎥  Video", "#2563eb") { dialedContact()?.let { pendingVideo = true; startCall(it) } },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        root.addView(callRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })

        root.addView(bigBtn("💾  Save contact", "#1F2C34") {
            val id = SkAccount.canonId(display.text.toString()) ?: run { toast("SK ID theek nahi"); return@bigBtn }
            if (id == acct.handle()) { toast("Ye to aap ki apni ID hai"); return@bigBtn }
            if (loadContacts().any { it.handle == id }) { toast("Yeh pehle se saved hai"); return@bigBtn }
            showBusy("Dhoond rahe hain…")
            net.execute {
                val found = acct.lookup(id)
                main.post {
                    hideBusy()
                    ask("Naam (optional)", false, "Is contact ka naam") { nm ->
                        val list = loadContacts().filter { it.handle != id }.toMutableList()
                        list.add(Contact(id, nm.trim().ifBlank { found?.name?.ifBlank { id } ?: id }, found?.pub ?: ""))
                        saveContacts(list)
                        toast("Contact save ho gaya"); refreshHint()
                    }
                }
            }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B141A"))
            addView(topBar("🔢 Dial pad"))
            addView(tabBar(1))
            addView(ScrollView(this@CallActivity).apply { addView(root) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        setContentView(col)
    }

    /** WhatsApp-style per-contact conversation: this contact's voice messages, with call/record actions. */
    /** WhatsApp-style tick for one of MY outgoing messages: ✓ sent, ✓✓ delivered, blue ✓✓ read.
     *  Returns null for incoming messages, calls, or messages with no shared id (older/voice). */
    private fun tickView(n: JSONObject): TextView? {
        if (n.optString("dir") != "out" || n.optString("kind") == "call" || n.optString("mid").isBlank()) return null
        val stat = n.optInt("stat", 0)
        return TextView(this).apply {
            text = if (stat >= 1) "✓✓" else "✓"
            textSize = 11f
            setTextColor(Color.parseColor(if (stat >= 2) "#53BDEB" else "#8696A0"))  // blue = read, grey otherwise
            setPadding(dp(4), 0, dp(4), 0); gravity = Gravity.BOTTOM
        }
    }

    /** The chat is open, so every message that arrived from this contact has now been seen: send them a
     *  "read" receipt (blue ✓✓ on their side) for each one we haven't acked yet. */
    private fun markThreadRead(c: Contact) {
        val mids = vm.incomingNeedingReadReceipt(c.handle)
        for (mid in mids) { sendReceipt(c.handle, mid, 2); vm.markReadSent(mid) }
    }

    private fun contactThread(c: Contact, refresh: Boolean = true) {
        inThread = true; threadContact = c
        markThreadRead(c)
        pushMyAvatarOnceTo(c.handle)   // make sure this contact has my current profile photo

        val name = c.name.ifBlank { c.handle }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B141A"))
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)   // always fill the screen
        }
        // top bar: ONE compact line — back + avatar + name + voice/video call + menu.
        // Fixed height so it can never stretch into a big empty block; icon buttons are tight (no min width/height).
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1F2C34")); setPadding(dp(6), 0, dp(6), 0)
            fun barIcon(glyph: String, onTap: () -> Unit) = TextView(this@CallActivity).apply {
                text = glyph; textSize = 19f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(42), MATCH_PARENT)
                setOnClickListener { onTap() }
            }
            addView(barIcon("←") { listScreen() })
            addView(avatar(name, 38, c.handle).apply { isClickable = true; setOnClickListener { avatarMenu(c) } })
            addView(LinearLayout(this@CallActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
                addView(tv(name, 16f, Color.WHITE, bold = true).apply { maxLines = 1 })
                addView(tv("SK ID ${c.handle}", 11f, waSub()).apply { maxLines = 1 })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(barIcon("📞") { pendingVideo = false; startCall(c) })
            addView(barIcon("🎥") { pendingVideo = true; startCall(c) })
            addView(barIcon("⋮") { contactMenu(c) })
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(56)))   // single fixed-height line
        // conversation (voice messages exchanged with this contact)
        val thread = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), dp(10), dp(10), dp(10)) }
        val notes = vm.listFor(c.handle)
        if (notes.length() == 0)
            thread.addView(tv("Abhi is contact se koi message nahi. Neeche likh kar ➤ se message, 📎 se file/photo, 🎤 se voice message, ya upar 📞 se call karein.", 13f, waSub()).apply { setPadding(dp(6), dp(10), dp(6), dp(10)) })
        for (i in 0 until notes.length()) {
            val n = notes.getJSONObject(i)
            val id = n.optString("id"); val out = n.optString("dir") == "out"; val played = n.optBoolean("played")
            val kind = n.optString("kind")
            val isText = kind == "text"; val isCall = kind == "call"; val isFile = kind == "file"
            val fname = n.optString("fname"); val isPhoto = isFile && n.optBoolean("photo")
            // a photo attachment → show a tappable thumbnail bubble, then skip the text-bubble path
            if (isPhoto) {
                val bmp = try { BitmapFactory.decodeFile(vm.attFile(id).absolutePath) } catch (e: Exception) { null }
                if (bmp != null) {
                    val img = ImageView(this).apply {
                        setImageBitmap(bmp); adjustViewBounds = true
                        background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.parseColor(if (out) "#005C4B" else "#1F2C34")) }
                        setPadding(dp(3), dp(3), dp(3), dp(3))
                        layoutParams = LinearLayout.LayoutParams(dp(190), WRAP_CONTENT)
                        setOnClickListener { showPhotoFull(id) }                               // tap → open/view in-app
                        setOnLongClickListener { attachmentMenu(c, id, fname, true); true }    // long-press → menu
                    }
                    thread.addView(LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL; gravity = if (out) Gravity.END else Gravity.START
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) }
                        addView(img)
                        addView(dlArrow { attachmentMenu(c, id, fname, true) })                // ⬇ → Save/Delete
                        tickView(n)?.let { addView(it) }
                    })
                    continue
                }
            }
            // a call-log row (WhatsApp-style): missed in red; tap to call that contact back the same way
            val missed = isCall && n.optBoolean("missed")
            val video = isCall && n.optString("call") == "video"
            val label = when {
                isFile -> "📎  ${fname.ifBlank { "File" }}"
                isCall -> {
                    val icon = if (video) "📹" else "📞"
                    val arrow = if (out) "↗" else if (missed) "↙" else "↙"
                    val head = if (missed) (if (video) "Missed video call" else "Missed voice call")
                               else if (out) (if (video) "Video call" else "Voice call")
                               else (if (video) "Incoming video call" else "Incoming voice call")
                    val dur = n.optInt("dur")
                    val tail = if (dur > 0) "  ·  ${dur / 60}:${"%02d".format(dur % 60)}" else ""
                    "$icon $arrow  $head$tail"
                }
                isText -> n.optString("text")
                else   -> "${if (out) "🎤 Aap" else if (played) "🎧" else "🔵"}  Voice message"
            }
            val txtColor = if (missed) Color.parseColor("#F15C6D") else Color.parseColor("#E9EDEF")
            val bubble = tv("$label\n${timeShort(n.optLong("ts"))}", if (isText) 15f else 14f, txtColor).apply {
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.parseColor(if (out) "#005C4B" else "#1F2C34")) }
                when {
                    isCall -> setOnClickListener { pendingVideo = video; startCall(c) }    // tap a call row → call back
                    isFile -> setOnClickListener { attachmentMenu(c, id, fname, false) }    // tap a file → Save/Delete menu
                    !isText -> setOnClickListener { vm.play(id) { main.post { toast("Khatam") } }; toast("Chal raha hai…") }
                }
                setOnLongClickListener {
                    if (isFile) attachmentMenu(c, id, fname, false) else { vm.delete(id); contactThread(c, refresh = false) }
                    true
                }
            }
            thread.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = if (out) Gravity.END else Gravity.START
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) }
                addView(bubble, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                if (isFile) addView(dlArrow { attachmentMenu(c, id, fname, false) })        // ⬇ → Save/Delete
                tickView(n)?.let { addView(it) }
            })
        }
        col.addView(ScrollView(this).apply { addView(thread) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        // bottom input bar: type a message (➤) + send a voice message (🎤) — WhatsApp-style
        val input = EditText(this).apply {
            hint = "Message likhein…"; setHintTextColor(waSub()); setTextColor(Color.parseColor("#E9EDEF"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 4
            background = GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setColor(Color.parseColor("#1F2C34")) }
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#111B21")); setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(TextView(this@CallActivity).apply {
                text = "📎"; textSize = 20f; gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(48)).apply { marginEnd = dp(4) }
                setOnClickListener { pickAttachment() }   // koi bhi file / photo bhejein (offline bhi)
            })
            addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(TextView(this@CallActivity).apply {
                text = "➤"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(waGreen()) }
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) }
                setOnClickListener {
                    val t = input.text.toString().trim()
                    if (t.isEmpty()) { recordAndSend(listOf(c)); return@setOnClickListener }
                    input.setText(""); sendText(c, t)
                }
            })
            addView(TextView(this@CallActivity).apply {
                text = "🎤"; textSize = 20f; gravity = Gravity.CENTER
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#1F2C34")) }
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) }
                setOnClickListener { recordAndSend(listOf(c)) }
            })
        })
        setContentView(col)
        // fetch any waiting voice messages once, then refresh this thread (refresh=false → no re-poll loop)
        if (refresh) pollInbox { contactThread(c, refresh = false) }
    }

    private fun timeShort(ts: Long): String {
        if (ts <= 0) return ""
        return android.text.format.DateFormat.format("dd MMM, hh:mm a", ts).toString()
    }

    private fun contactMenu(c: Contact) {
        dlg().setTitle(c.name.ifBlank { c.handle })
            .setItems(arrayOf("📞  Voice call", "🎥  Video call", "💬  Message", "🎤  Voice message bhejein", "✏️  Naam edit karein", "🗑  Delete karein")) { _, i ->
                when (i) {
                    0 -> { pendingVideo = false; startCall(c) }
                    1 -> { pendingVideo = true; startCall(c) }
                    2 -> contactThread(c)          // 💬 Message → open the chat thread (not a call)
                    3 -> recordAndSend(listOf(c))
                    4 -> renameContact(c)
                    5 -> {
                        dlg().setTitle("Delete karein?")
                            .setMessage("“${c.name.ifBlank { c.handle }}” ko contacts se hata dein?")
                            .setPositiveButton("Delete") { _, _ -> saveContacts(loadContacts().filter { it.handle != c.handle }); listScreen() }
                            .setNegativeButton("Cancel", null).show()
                    }
                }
            }.setNegativeButton("Cancel", null).show()
    }

    /** Rename a saved contact (updates the stored name, keeps handle + key). */
    private fun renameContact(c: Contact) {
        val input = EditText(this).apply {
            setText(c.name); setSelection(c.name.length)
            hint = "Naya naam"; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        dlg().setTitle("Naam edit karein")
            .setView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(0)); addView(input) })
            .setPositiveButton("Save") { _, _ ->
                val newName = input.text.toString().trim()
                val updated = loadContacts().map { if (it.handle == c.handle) Contact(it.handle, newName, it.pub) else it }
                saveContacts(updated)
                toast("Naam save ho gaya")
                listScreen()
            }
            .setNegativeButton("Cancel", null).show()
    }

    // ============================================================== voice messages
    /** Pick several contacts, then record one note and send it to each (offline-safe mailbox). */
    private fun voiceToMany() {
        val all = loadContacts()
        if (all.isEmpty()) { toast("Pehle contact add karein"); return }
        val labels = all.map { it.name.ifBlank { it.handle } }.toTypedArray()
        val picked = BooleanArray(all.size)
        dlg().setTitle("Voice message — kin ko bhejein?")
            .setMultiChoiceItems(labels, picked) { _, which, isC -> picked[which] = isC }
            .setPositiveButton("Aage") { _, _ ->
                val targets = all.filterIndexed { idx, _ -> picked[idx] }
                if (targets.isEmpty()) { toast("Kam az kam ek banda chunein"); return@setPositiveButton }
                recordAndSend(targets)
            }.setNegativeButton("Cancel", null).show()
    }

    /** Record a voice note then encrypt + deposit it to each target's mailbox. */
    private fun recordAndSend(targets: List<Contact>) {
        if (!ensureMicPermission()) { toast("Voice message ke liye microphone permission chahiye"); return }
        if (!vm.startRecord()) { toast("Recording shuru na ho saki"); return }
        val who = if (targets.size == 1) (targets[0].name.ifBlank { targets[0].handle }) else "${targets.size} log"
        val status = tv("● Rec  0s", 18f, Color.parseColor("#f87171"), bold = true)
        val ticker = object : Runnable { override fun run() {
            if (vm.isRecording) { status.text = "● Rec  ${vm.recordingSeconds}s"; main.postDelayed(this, 500) }
        } }
        main.post(ticker)
        dlg().setTitle("🎤 $who ko voice message")
            .setView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(16), dp(24), dp(4))
                addView(status); addView(tv("Bolna shuru karein. ‘Bhejein’ dabayen jab ho jaye (max ${VoiceMsg.MAX_SECONDS}s).", 13f, Color.LTGRAY).apply { setPadding(0, dp(8), 0, 0) }) })
            .setCancelable(false)
            .setPositiveButton("Bhejein") { _, _ ->
                val bytes = vm.stopRecord()
                if (bytes == null) { toast("Recording buhat chhoti thi"); return@setPositiveButton }
                sendVoice(targets, bytes)
            }
            .setNegativeButton("Radd") { _, _ -> vm.cancelRecord() }.show()
    }

    private fun sendVoice(targets: List<Contact>, bytes: ByteArray) {
        showBusy("Bhej rahe hain…")
        net.execute {
            var ok = 0; var failNoKey = 0; var fail = 0
            for (c in targets) {
                val pub = acct.lookup(c.handle)?.pub?.ifBlank { c.pub } ?: c.pub
                if (pub.length != 130) { failNoKey++; continue }
                val sealed = client.sealTo(pub, bytes)
                if (sealed == null) { fail++; continue }
                val b64 = android.util.Base64.encodeToString(sealed, android.util.Base64.NO_WRAP)
                if (b64.length > 200000) { fail++; continue }
                val r = acct.deposit(c.handle, b64)
                if (r.ok) { ok++; try { vm.saveOutgoing(c.handle, bytes) } catch (e: Exception) {} } else fail++
            }
            main.post {
                hideBusy()
                val msg = buildString {
                    if (ok > 0) append("$ok ko bhej diya. ")
                    if (failNoKey > 0) append("$failNoKey abhi tak online nahi hue (un ka key nahi mila). ")
                    if (fail > 0) append("$fail nakaam.")
                }
                toast(msg.ifBlank { "Nahi bhej saka" })
            }
        }
    }

    /** Send a typed message to one contact (E2E, offline-safe via the same mailbox as voice notes). */
    /** An 8-char message id shared with the recipient so they can send delivery/read receipts back. */
    private fun newMid(): String {
        val cs = "0123456789abcdef"; val sb = StringBuilder(8)
        repeat(8) { sb.append(cs[(Math.random() * 16).toInt().coerceIn(0, 15)]) }
        return sb.toString()
    }

    /** Fire-and-forget a delivery/read receipt back to `handle` for message `mid`.
     *  status: 1 = delivered (they received it), 2 = read (they opened the chat). Sealed E2E like any
     *  message and dropped in their mailbox; costs them nothing and never shows as a chat bubble. */
    private fun sendReceipt(handle: String, mid: String, status: Int) {
        if (mid.isBlank()) return
        net.execute {
            try {
                val pub = acct.lookup(handle)?.pub ?: return@execute
                if (pub.length != 130) return@execute
                // envelope: "SKM1" + type(3=receipt) + status(1B) + mid(8 ASCII)
                val body = "SKM1".toByteArray(Charsets.US_ASCII) + byteArrayOf(3, status.toByte()) + mid.toByteArray(Charsets.US_ASCII)
                val sealed = client.sealTo(pub, body) ?: return@execute
                val b64 = android.util.Base64.encodeToString(sealed, android.util.Base64.NO_WRAP)
                acct.deposit(handle, b64)
            } catch (e: Exception) {}
        }
    }

    private fun sendText(c: Contact, text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        net.execute {
            val pub = acct.lookup(c.handle)?.pub?.ifBlank { c.pub } ?: c.pub
            if (pub.length != 130) { main.post { toast("${c.name.ifBlank { c.handle }} abhi tak online nahi hua (uski key nahi mili) — thodi der baad try karein") }; return@execute }
            // envelope: "SKM1" + type(1=text) + mid(8 ASCII) + UTF-8 text  (mid lets the receiver
            // send back delivery/read receipts for our ticks)
            val mid = newMid()
            val body = "SKM1".toByteArray(Charsets.US_ASCII) + byteArrayOf(1) + mid.toByteArray(Charsets.US_ASCII) + t.toByteArray(Charsets.UTF_8)
            val sealed = client.sealTo(pub, body)
            if (sealed == null) { main.post { toast("Bhej nahi saka") }; return@execute }
            val b64 = android.util.Base64.encodeToString(sealed, android.util.Base64.NO_WRAP)
            if (b64.length > 200000) { main.post { toast("Message bohot bara") }; return@execute }
            val r = acct.deposit(c.handle, b64)
            main.post {
                if (r.ok) { vm.saveOutgoingText(c.handle, t, mid); contactThread(c, refresh = false) }
                else toast(if (r.reason == "inactive") "Yeh account block hai" else "Bhej nahi saka")
            }
        }
    }

    /** Biggest raw attachment the E2E mailbox can hold (Cloudflare per-item limit, after base64). */
    private val MAILBOX_MAX = 90_000

    /** Shrink a photo (JPEG, step down quality/size) until it fits the mailbox; null if it can't. */
    private fun fitPhoto(bytes: ByteArray): ByteArray? {
        if (bytes.size <= MAILBOX_MAX) return bytes
        val bmp = try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) } catch (e: Exception) { null } ?: return null
        var w = bmp.width; var h = bmp.height
        var cur = bmp
        for (step in 0 until 6) {
            for (q in intArrayOf(80, 65, 50, 40)) {
                val out = java.io.ByteArrayOutputStream()
                cur.compress(android.graphics.Bitmap.CompressFormat.JPEG, q, out)
                val b = out.toByteArray()
                if (b.size <= MAILBOX_MAX) return b
            }
            w = (w * 0.75).toInt(); h = (h * 0.75).toInt()
            if (w < 200 || h < 200) break
            cur = try { android.graphics.Bitmap.createScaledBitmap(cur, w, h, true) } catch (e: Exception) { break }
        }
        return null
    }

    /** Send a file / photo to one contact through the E2E mailbox (delivers even if they're offline). */
    private fun sendFileOffline(c: Contact, name: String, photo: Boolean, raw: ByteArray) {
        showBusy("📎 Bhej rahe hain…")
        net.execute {
            val data = if (photo) fitPhoto(raw) else raw
            if (data == null || data.size > MAILBOX_MAX) {
                main.post { hideBusy(); toast(if (photo) "Photo bohot bari — bhejo nahi saka" else "File ${MAILBOX_MAX/1000}KB se bari hai. Itni bari file call ke dauran bhejein (dono online hon).") }
                return@execute
            }
            val pub = acct.lookup(c.handle)?.pub?.ifBlank { c.pub } ?: c.pub
            if (pub.length != 130) { main.post { hideBusy(); toast("${c.name.ifBlank { c.handle }} abhi tak online nahi hua (uski key nahi mili)") }; return@execute }
            // envelope: "SKM1" + type(2=file) + mid(8 ASCII) + nameLen(2B) + name(UTF-8) + photo(1B) + file bytes
            val mid = newMid()
            val nb = name.toByteArray(Charsets.UTF_8)
            val header = "SKM1".toByteArray(Charsets.US_ASCII) + byteArrayOf(2) + mid.toByteArray(Charsets.US_ASCII) +
                byteArrayOf(((nb.size shr 8) and 0xFF).toByte(), (nb.size and 0xFF).toByte()) + nb +
                byteArrayOf(if (photo) 1 else 0)
            val body = header + data
            val sealed = client.sealTo(pub, body)
            if (sealed == null) { main.post { hideBusy(); toast("Bhej nahi saka") }; return@execute }
            val b64 = android.util.Base64.encodeToString(sealed, android.util.Base64.NO_WRAP)
            if (b64.length > 128000) { main.post { hideBusy(); toast("File bohot bari") }; return@execute }
            val r = acct.deposit(c.handle, b64)
            main.post {
                hideBusy()
                if (r.ok) { try { vm.saveOutgoingFile(c.handle, name, photo, data, mid) } catch (e: Exception) {}; contactThread(c, refresh = false) }
                else toast(if (r.reason == "inactive") "Yeh account block hai" else "Bhej nahi saka")
            }
        }
    }

    private fun voiceInbox() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B141A")); setPadding(dp(16), dp(12), dp(16), dp(16)) }
        root.addView(bigBtn("⟳ Naye messages check karein", "#1F2C34") { pollInbox { voiceInbox() } }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        root.addView(chatRow("🎤 Voice broadcast", "Kai logon ko — ek baar record, sab ko bhejein") { voiceToMany() })
        val notes = vm.list()
        if (notes.length() == 0) root.addView(tv("Abhi koi voice message nahi.", 14f, Color.LTGRAY))
        for (i in notes.length() - 1 downTo 0) {
            val n = notes.getJSONObject(i)
            val id = n.optString("id"); val from = n.optString("from"); val played = n.optBoolean("played")
            val row = card("${if (played) "🎧" else "🔵"}  ${from}", "Tap: sunein · der tak dabayen: delete") {
                vm.play(id) { main.post { toast("Khatam") } }; toast("Chal raha hai…")
            }
            row.setOnLongClickListener { vm.delete(id); voiceInbox(); true }
            root.addView(row)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B141A"))
            addView(topBar("🎤 Voice messages"))
            addView(tabBar(3))
            addView(ScrollView(this@CallActivity).apply { addView(root) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        setContentView(col)
    }

    /** Fetch the relay mailbox, decrypt each note to a local file, then run onDone on the main thread. */
    private fun pollInbox(onDone: (() -> Unit)? = null) {
        net.execute {
            val arr = acct.inbox()
            var got = 0
            if (arr != null) for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                try {
                    val data = android.util.Base64.decode(m.optString("blob"), android.util.Base64.NO_WRAP)
                    val plain = client.openFrom(data)
                    if (plain != null) {
                        val from = m.optString("from", "?")
                        // typed/file messages carry a "SKM1"+type envelope; raw audio (no envelope) = voice note
                        val env = plain.size >= 5 && plain[0]==0x53.toByte() && plain[1]==0x4B.toByte() && plain[2]==0x4D.toByte() && plain[3]==0x31.toByte()
                        when {
                            env && plain[4]==1.toByte() && plain.size >= 13 -> {
                                // type 1 = text: mid(8 ASCII) + UTF-8 text
                                val mid = String(plain, 5, 8, Charsets.US_ASCII)
                                vm.saveIncomingText(from, String(plain, 13, plain.size - 13, Charsets.UTF_8), mid)
                                sendReceipt(from, mid, 1)   // tell the sender it was delivered (✓✓)
                                got++
                            }
                            env && plain[4]==2.toByte() && plain.size >= 16 -> {
                                // type 2 = file: mid(8 ASCII) + nameLen(2B) + name + photo(1B) + bytes
                                val mid = String(plain, 5, 8, Charsets.US_ASCII)
                                val nlen = ((plain[13].toInt() and 0xFF) shl 8) or (plain[14].toInt() and 0xFF)
                                if (15 + nlen + 1 <= plain.size) {
                                    val name = String(plain, 15, nlen, Charsets.UTF_8)
                                    val photo = plain[15 + nlen].toInt() != 0
                                    val fb = plain.copyOfRange(15 + nlen + 1, plain.size)
                                    vm.saveIncomingFile(from, name, photo, fb, mid)
                                    try { saveDownload(name, fb) } catch (e: Exception) {}   // also drop a copy in SK Downloader
                                    sendReceipt(from, mid, 1)   // delivered (✓✓)
                                }
                                got++
                            }
                            env && plain[4]==3.toByte() && plain.size >= 14 -> {
                                // type 3 = receipt: status(1B) + mid(8 ASCII). Updates OUR ticks; not a chat bubble.
                                val status = plain[5].toInt()
                                val mid = String(plain, 6, 8, Charsets.US_ASCII)
                                vm.markStatus(mid, status)
                                // (no got++ — a receipt is not a "nayi message")
                            }
                            env && plain[4]==4.toByte() -> {
                                // type 4 = sender's own profile photo (WhatsApp-style). Empty body = they removed it.
                                // Save it under THEIR handle so it shows as their picture everywhere; not a chat bubble.
                                try {
                                    if (plain.size > 5) avatarFile(from).outputStream().use { it.write(plain, 5, plain.size - 5) }
                                    else avatarFile(from).delete()
                                } catch (e: Exception) {}
                                // (no got++, no receipt — silent profile update)
                            }
                            else -> { vm.saveIncoming(from, plain); got++ }
                        }
                    }
                } catch (e: Exception) {}
            }
            main.post { if (got > 0) toast("$got nayi message aayi"); onDone?.invoke() }
        }
    }

    // ============================================================== dialling
    /** Show the "Calling …" dialog WITH a Cancel button so the user can drop an outgoing call that is
     *  still ringing (no need to wait for the timeout). */
    private fun showCalling(name: String) {
        hideCalling()
        outgoingCancelled = false
        callingDialog = dlg().setMessage("📞  Calling $name…  (ghanti ja rahi hai)")
            .setCancelable(false)
            .setNegativeButton("✖ Cancel") { _, _ -> cancelOutgoing() }
            .show()
    }
    private fun hideCalling() { try { callingDialog?.dismiss() } catch (e: Exception) {}; callingDialog = null }
    /** User cancelled the outgoing call while it was ringing: flag it (so if it connects a moment later we
     *  hang up at once), end any session, and go back to the chat. */
    private fun cancelOutgoing() {
        outgoingCancelled = true
        hideCalling()
        try { mgr.hangup("Cancelled") } catch (e: Exception) {}
        toast("Call cancel kar di")
        val tc = threadContact; if (tc != null) contactThread(tc, refresh = false)
    }

    private fun startCall(c: Contact, attempt: Int = 0) {
        if (acct.blockedCached()) { lockedScreen("Aapka account owner ne block kar diya hai. Owner se baat karein."); return }
        if (!ensureMicPermission()) return
        if (mgr.inCall) { toast("Pehle se ek call chal rahi hai"); return }
        showCalling(c.name.ifBlank { c.handle })
        net.execute {
            // use the contact's CURRENT public key (whichever phone they're online with), then pin it
            val pub = acct.lookup(c.handle)?.pub?.ifBlank { c.pub } ?: c.pub
            var last: String? = null
            var code: String? = null
            try {
                val (conn, _) = client.connectRelay(RemoteClient.callRoomFromHandle(c.handle), null, pub, intent = "call") { }
                main.post {
                    hideCalling()
                    if (outgoingCancelled) { try { conn.close() } catch (e: Exception) {}; return@post }  // user cancelled while it rang
                    mgr.ui = this; mgr.startOutgoing(this, wireOf(conn), c.name.ifBlank { c.handle }, c.handle); callScreen()
                }
                return@execute
            } catch (e: RemoteClient.RemoteError) {
                code = e.code
                // Tell apart "MERA apna net band" from "saamne wala offline / relay busy" so it isn't misleading.
                last = when {
                    !hasInternet() -> "Aap ke phone ka internet band lag raha hai.\n\nWi-Fi ya mobile data on karein, phir dobara call karein."
                    e.code == "offline" -> "${c.name.ifBlank { c.handle }} abhi call ke liye online nahi.\n\nUn ke phone par SK Call khula ho aur “Available for calls” ON ho — phir dobara call karein. (Voice message abhi bhi bhej sakte hain — woh baad mein mil jayega.)"
                    else -> e.message
                }
            } catch (e: Throwable) { last = if (!hasInternet()) "Aap ke phone ka internet band lag raha hai. Wi-Fi/data on karke dobara koshish karein." else (e.message ?: e.javaClass.simpleName) }
            if (outgoingCancelled) { main.post { hideCalling() }; return@execute }   // user already cancelled
            // Auto-retry transient failures SILENTLY a few times before bothering the user — so the user
            // never has to press "Dobara" again and again. "busy" = relay hiccup / host reconnecting;
            // "offline"/"unreachable"/relay drop can also be the far phone's background socket mid-reconnect
            // (it heals within a couple of seconds). We keep the "Calling…" dialog up and the far phone
            // keeps ringing across the retries, exactly like a normal phone that rings a few times.
            // Fast failures (relay hiccup, LAN unreachable, generic drop) retry several times quickly;
            // "offline" burns a full ring-window each try, so retry it only ONCE (catches a far phone
            // whose background socket is mid-reconnect) to avoid a long "Calling…" wait when truly off.
            val fastRetry = code == "busy" || code == "unreachable" || code == "relay" || code == null
            val slowRetry = code == "offline"
            val maxFor = if (slowRetry) 1 else 4
            if ((fastRetry || slowRetry) && attempt < maxFor && hasInternet()) {
                main.postDelayed({ if (!mgr.inCall && !outgoingCancelled) startCall(c, attempt + 1) }, if (slowRetry) 700 else 1500)
                return@execute
            }
            main.post {
                hideCalling()
                if (outgoingCancelled) return@post
                dlg().setTitle("Call na ho saki").setMessage(last ?: "Woh abhi call ke liye online nahi.\n\nUn ke phone par SK Call → “Available for calls” on hona chahiye.")
                    .setPositiveButton("Dobara") { _, _ -> startCall(c) }.setNegativeButton("Band karein", null).show()
            }
        }
    }

    // ---------- contact storage (encrypted backup via the account) ----------
    private fun loadContacts(): MutableList<Contact> {
        val out = mutableListOf<Contact>()
        try {
            val a = JSONArray(getSharedPreferences("sk_call_contacts", Context.MODE_PRIVATE).getString("list", "[]"))
            for (i in 0 until a.length()) a.getJSONObject(i).let { out.add(Contact(it.getString("handle"), it.optString("name"), it.optString("pub"))) }
        } catch (e: Exception) {}
        return out
    }
    private fun loadContactsJson(): String = getSharedPreferences("sk_call_contacts", Context.MODE_PRIVATE).getString("list", "[]") ?: "[]"
    private fun saveContacts(list: List<Contact>) {
        val a = JSONArray(); list.forEach { a.put(JSONObject().put("handle", it.handle).put("name", it.name).put("pub", it.pub)) }
        getSharedPreferences("sk_call_contacts", Context.MODE_PRIVATE).edit().putString("list", a.toString()).apply()
        net.execute { acct.backupContacts(a.toString()) }
    }

    // ============================================================== incoming ring
    private fun ringScreen(peer: String) {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(Color.parseColor("#0B141A")); setPadding(dp(24), dp(24), dp(24), dp(24)) }
        root.addView(tv("📞 Incoming call", 18f, Color.LTGRAY))
        root.addView(tv(peer, 28f, bold = true).apply { setPadding(0, dp(10), 0, dp(30)) })
        val rowb = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rowb.addView(bigBtn("Accept", "#16a34a") {
            if (ensureMicPermission()) { mgr.accept(); callScreen() }
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
        rowb.addView(bigBtn("Decline", "#dc2626") { mgr.hangup("Declined"); finish() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(10) })
        root.addView(rowb, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(root)
    }

    // ============================================================== in-call
    /** Small, icon-sized round control button for the call screen (chhote buttons, WhatsApp-style). */
    private fun smallCtl(icon: String, bg: String = "#2A3942"): Button = Button(this).apply {
        text = icon; textSize = 19f; isAllCaps = false; setTextColor(Color.WHITE)
        setPadding(0, 0, 0, 0); minWidth = 0; minHeight = 0
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor(bg)) }
    }

    private fun callScreen() {
        // FULL-SCREEN video like WhatsApp: the other person's video fills the whole phone screen; our own
        // camera is a small draggable window; small icon controls sit in a translucent bar at the bottom.
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0B141A")) }

        val rv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Color.BLACK); visibility = View.GONE }
        root.addView(rv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // our own camera — small, rounded, and DRAGGABLE anywhere on screen
        val lv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; visibility = View.GONE
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.parseColor("#0B141A")); setStroke(dp(2), Color.parseColor("#00A884")) }
            clipToOutline = true
        }
        remoteVideo = rv; localVideo = lv; remoteBig = true
        val lvLp = FrameLayout.LayoutParams(dp(100), dp(150)).apply { gravity = Gravity.TOP or Gravity.START; setMargins(dp(12), dp(72), 0, 0) }
        root.addView(lv, lvLp)
        // drag the small window to any side; a tiny move counts as a tap → swap who is big/small
        var downX = 0f; var downY = 0f; var origX = 0f; var origY = 0f; var dragged = false
        lv.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; origX = v.translationX; origY = v.translationY; dragged = false; true }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (kotlin.math.abs(dx) > dp(6) || kotlin.math.abs(dy) > dp(6)) dragged = true
                    v.translationX = origX + dx; v.translationY = origY + dy; true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    if (!dragged) { remoteBig = !remoteBig; rv.setImageBitmap(null); lv.setImageBitmap(null) }  // tap = swap
                    else {
                        // snap to nearest left/right edge so it tucks neatly like WhatsApp
                        val parentW = (v.parent as View).width
                        v.translationX = if (v.x + v.width / 2 < parentW / 2) -(v.left.toFloat()) + dp(12) else (parentW - v.right).toFloat() - dp(12)
                    }
                    true
                }
                else -> false
            }
        }

        // top overlay: who + status + live recording timer
        val top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(10)) }
        top.addView(tv(mgr.peerName.ifBlank { "Call" }, 22f, Color.WHITE, bold = true))
        statusView = tv(if (mgr.isIncoming) "Connecting…" else "Ringing…", 13f, Color.parseColor("#C7D0D6"))
        top.addView(statusView)
        recTimerView = tv("", 13f, Color.parseColor("#f87171"), bold = true).apply { visibility = View.GONE }
        top.addView(recTimerView)
        root.addView(top, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))

        // ---- chat (hidden by default on a call; toggled by 💬) ----
        val chat = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chatBox = chat
        val chatScroll = ScrollView(this).apply { addView(chat); visibility = View.GONE }
        val input = EditText(this).apply {
            hint = "Message…"; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT; background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.parseColor("#111B21")) }
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val inputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }
        inputRow.addView(chip("📎") { pickAttachment() })
        inputRow.addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        inputRow.addView(chip("Send") {
            val t = input.text.toString().trim()
            if (t.isNotEmpty()) { mgr.sendChat(t); addChat("Main: $t"); input.setText("") }
        })

        // ---- small icon controls (two tidy rows, translucent bar) ----
        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(12)) }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) }
        fun clp() = LinearLayout.LayoutParams(dp(50), dp(50)).apply { marginStart = dp(5); marginEnd = dp(5) }
        var muted = false
        val muteBtn = smallCtl(if (muted) "🔇" else "🎤"); muteBtn.setOnClickListener { muted = !muted; mgr.setMicMuted(muted); muteBtn.text = if (muted) "🔇" else "🎤" }
        // 3-way audio-output selector (WhatsApp-style): Loudspeaker / Earpiece / Bluetooth. Default follows
        // the call type (video → loudspeaker, voice → earpiece) and any connected headset, same as startMedia.
        // A connected Bluetooth earbud wins (auto-detect) — WhatsApp-style; else video → loudspeaker,
        // voice → earpiece. startMedia() already routed the audio; this just makes the icon match.
        var route = if (mgr.hasBluetooth(this)) 2 else if (mgr.videoOn) 1 else 0   // 0 = earpiece, 1 = loudspeaker, 2 = bluetooth
        fun routeIcon(r: Int) = when (r) { 1 -> "🔊"; 2 -> "🎧"; else -> "📞" }
        val spkBtn = smallCtl(routeIcon(route))
        spkBtn.setOnClickListener {
            val opts = ArrayList<Pair<String, Int>>()
            opts.add("🔊  Loudspeaker (loud)" to 1)
            opts.add("📞  Earpiece (kaan se)" to 0)
            if (mgr.hasBluetooth(this)) opts.add("🎧  Bluetooth" to 2)
            val labels = opts.map { it.first }.toTypedArray()
            dlg().setTitle("Awaaz kahan sunni hai?").setItems(labels) { _, i ->
                route = opts[i].second; mgr.setRoute(this, route); spkBtn.text = routeIcon(route)
            }.setNegativeButton("Band karein", null).show()
        }
        val vidBtn = smallCtl(if (mgr.videoOn) "🎥" else "📷"); videoBtn = vidBtn
        vidBtn.setOnClickListener {
            if (mgr.videoOn) { mgr.stopVideo(); localVideo?.visibility = View.GONE; vidBtn.text = "📷" }
            else if (ensureCamPermission()) { mgr.startVideo(this, front = true); vidBtn.text = "🎥"; route = if (mgr.hasBluetooth(this)) 2 else 1; spkBtn.text = routeIcon(route) }
        }
        var ncOn = mgr.noiseCancelOn
        val ncBtn = smallCtl(if (ncOn) "🎚️" else "🔉"); ncBtn.setOnClickListener { ncOn = !ncOn; mgr.setNoiseCancel(ncOn); ncBtn.text = if (ncOn) "🎚️" else "🔉"; toast(if (ncOn) "Noise cancel ON" else "Noise cancel OFF") }
        val msgBtn = smallCtl("💬"); msgBtn.setOnClickListener {
            val show = chatScroll.visibility != View.VISIBLE
            chatScroll.visibility = if (show) View.VISIBLE else View.GONE
            inputRow.visibility = if (show) View.VISIBLE else View.GONE
        }
        val swBtn = smallCtl("🔄"); swBtn.setOnClickListener { mgr.switchCamera() }
        val pipBtn = smallCtl("🗗"); pipBtn.setOnClickListener {
            if (mgr.videoOn && Build.VERSION.SDK_INT >= 26) { if (!enterCallPip()) toast("PiP is phone par off hai — Settings mein SK Call ke liye on karein") } else toast("PiP sirf video call mein")
        }
        val recB = smallCtl(if (ScreenRecordService.recording) "⏹" else "⏺", if (ScreenRecordService.recording) "#dc2626" else "#2A3942"); recBtn = recB
        recB.setOnClickListener { toggleRecord() }
        val addBtn = smallCtl("👥"); addBtn.setOnClickListener { conferencePicker() }
        val hangBtn = smallCtl("📞", "#dc2626"); hangBtn.setOnClickListener { mgr.hangup(null) }
        row1.addView(muteBtn, clp()); row1.addView(spkBtn, clp()); row1.addView(vidBtn, clp()); row1.addView(ncBtn, clp()); row1.addView(msgBtn, clp())
        row2.addView(swBtn, clp()); row2.addView(pipBtn, clp()); row2.addView(recB, clp()); row2.addView(addBtn, clp()); row2.addView(hangBtn, clp())
        controls.addView(row1); controls.addView(row2)

        // bottom overlay stack: chat (toggle) above the input, both above the control bar
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bottom.addView(chatScroll, LinearLayout.LayoutParams(MATCH_PARENT, dp(220)))
        bottom.addView(inputRow)
        bottom.addView(controls)
        root.addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))

        setContentView(root)
        callRoot = root; videoWrapView = rv
        if (ScreenRecordService.recording) { recB.text = "⏹"; main.removeCallbacks(recTicker); main.post(recTicker) }
    }

    // ---------- Picture-in-Picture: keep the video call in a small floating window on Home ----------
    /** When the user presses Home during a video call, shrink the call into a floating window so the
     *  video + audio keep going while they use other apps (like WhatsApp). */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (mgr.inCall && mgr.videoOn && Build.VERSION.SDK_INT >= 26) enterCallPip()
    }

    /** Returns true if the small floating window actually opened; false (e.g. PiP disabled for the app) to fall back. */
    private fun enterCallPip(): Boolean {
        return try {
            @Suppress("DEPRECATION")
            val p = android.app.PictureInPictureParams.Builder()
                .setAspectRatio(android.util.Rational(9, 16))
                .build()
            enterPictureInPictureMode(p)   // API26+ returns Boolean; false when PiP isn't allowed
        } catch (e: Exception) { false }
    }

    override fun onPictureInPictureModeChanged(isInPip: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPip, newConfig)
        val root = callRoot ?: return
        // In the small window show ONLY the video; restore the full screen (controls, chat) when back.
        for (i in 0 until root.childCount) {
            val v = root.getChildAt(i)
            v.visibility = if (isInPip && v !== videoWrapView) View.GONE else View.VISIBLE
        }
    }

    private fun addChat(line: String) {
        val box = chatBox ?: return
        // WhatsApp-style bubble: my messages (start with "Main") on the right in green, others on the left in grey.
        val mine = line.startsWith("Main ") || line.startsWith("Main:")
        val bubble = tv(line, 15f, Color.parseColor("#E9EDEF")).apply {
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor(if (mine) "#005C4B" else "#1F2C34"))
            }
        }
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (mine) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) }
            setPadding(dp(4), 0, dp(4), 0)
            addView(bubble, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        })
    }

    // ============================================================== CallUi
    override fun onRinging(peer: String, incoming: Boolean) { main.post { statusView?.text = if (incoming) "Incoming…" else "Ringing $peer…" } }
    override fun onConnected() { main.post {
        startedAt = System.currentTimeMillis(); main.post(timer); toast("Connected")
        if (pendingVideo) { pendingVideo = false; if (ensureCamPermission()) mgr.startVideo(this, front = true) }
    } }
    // Call ended/disconnected: DON'T close the app — go back to the contacts list so it stays open.
    // But if the 1:1 just turned into a conference (we joined the group), stay on the conference screen.
    override fun onEnded(reason: String?) { main.post {
        // recording is tied to the call: if it was running, stop it automatically when the call ends/disconnects
        if (ScreenRecordService.recording) { try { ScreenRecordService.stop(this); toast("Recording save ho gayi (call khatam)") } catch (e: Exception) {}; recBtn?.text = "⏺"; recTimerView?.visibility = View.GONE; main.removeCallbacks(recTicker) }
        if (gc.inGroup) return@post; reason?.let { toast(it) }; if (isFinishing) return@post; try { val tc = threadContact; if (tc != null) contactThread(tc) else listScreen() } catch (e: Exception) {} } }
    override fun onConference() { main.post { conferenceScreen() } }
    override fun onConferenceInvite(from: String) { main.post { statusView?.text = "Conference invite — $from" } }
    override fun onChat(text: String) { main.post { addChat("${mgr.peerName}: $text") } }
    override fun onPeerMedia(mic: Boolean, cam: Boolean) { main.post {
        statusView?.text = if (!mic) "${mgr.peerName} is muted" else "In call"
        if (!cam) (if (remoteBig) remoteVideo else localVideo)?.apply { visibility = View.GONE; setImageBitmap(null) }
        // It's a video call: the other side turned their camera on → turn ours on automatically too.
        if (cam && !mgr.videoOn && ensureCamPermission()) {
            mgr.startVideo(this, front = true)
            videoBtn?.text = "🎥 Video: On"
        }
    } }
    override fun onVideoFrame(jpeg: ByteArray) { main.post {   // the OTHER person's camera
        val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@post
        (if (remoteBig) remoteVideo else localVideo)?.apply { setImageBitmap(b); visibility = View.VISIBLE }
    } }
    override fun onLocalVideoFrame(jpeg: ByteArray) { main.post {   // our own camera
        val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@post
        (if (remoteBig) localVideo else remoteVideo)?.apply { setImageBitmap(b); visibility = View.VISIBLE }
    } }
    override fun onFile(name: String, photo: Boolean, bytes: ByteArray) { main.post {
        net.execute {
            val ok = saveDownload(name, bytes)
            main.post {
                addChat("${mgr.peerName} ne bheja: 📎 $name" + if (ok) "  (saved)" else "")
                if (photo) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { addChatImage(it) } }
            }
        }
    } }

    // ============================================================== attachments
    /** Start / stop recording the call screen (video of both cameras) + mic audio to an MP4. */
    private fun toggleRecord() {
        if (ScreenRecordService.recording) {
            ScreenRecordService.stop(this)
            recBtn?.text = "⏺"; recBtn?.let { try { it.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#1F2C34")) } catch (e: Exception) {} }
            toast("Recording ruk rahi hai…")
            return
        }
        // recording is tied to a live call — only let it start while a call is actually connected
        if (!mgr.inCall && !gc.inGroup) { toast("Recording sirf call ke dauran — pehle call connect karein"); return }
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_REC)
        } catch (e: Exception) { toast("Screen record is phone par available nahi") }
    }

    private fun pickAttachment() {
        try {
            startActivityForResult(android.content.Intent(android.content.Intent.ACTION_GET_CONTENT)
                .addCategory(android.content.Intent.CATEGORY_OPENABLE).setType("*/*"), 70)
        } catch (e: Exception) { toast("File picker nahi khula") }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_LOCK) {
            prompting = false
            if (resultCode == Activity.RESULT_OK) { AppLock.unlocked = true; enterApp() } else finish()
            return
        }
        if (requestCode == REQ_REC) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                ScreenRecordService.start(this, resultCode, data, withMic = true)
                recBtn?.text = "⏹"
                recStartMs = System.currentTimeMillis()
                main.removeCallbacks(recTicker); main.post(recTicker)   // show the on-screen timer
            } else toast("Recording permission nahi di")
            return
        }
        if (requestCode == REQ_AVATAR) {
            if (resultCode == RESULT_OK) {
                val u = data?.data
                val h = avatarForHandle
                if (u != null && h != null) saveAvatar(h, u, avatarIsMine)
            }
            avatarForHandle = null; avatarIsMine = false
            return
        }
        if (requestCode != 70 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        net.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@execute
                if (bytes.size > 64 * 1024 * 1024) { main.post { toast("File bohot bari (64 MB tak)") }; return@execute }
                val name = queryName(uri)
                val type = contentResolver.getType(uri) ?: ""
                val photo = type.startsWith("image/")
                if (mgr.inCall) {
                    // during a call → send straight to the other phone over the encrypted call link
                    main.post {
                        mgr.sendFile(name, photo, bytes)
                        addChat("Main ne bheja: 📎 $name")
                        if (photo) BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { addChatImage(it) }
                    }
                } else {
                    // from a contact's chat thread → send via the E2E mailbox (works even if they're offline).
                    // Must hop to the main thread: sendFileOffline() opens a progress dialog, and a dialog
                    // can only be shown from the UI thread (we are on the net executor here).
                    val c = threadContact
                    if (c != null) main.post { sendFileOffline(c, name, photo, bytes) }
                    else main.post { toast("Pehle contact ka chat kholein") }
                }
            } catch (e: Exception) { main.post { toast("File bhej nahi saka") } }
        }
    }

    /** Open a received/sent attachment: save it into the SK Downloader folder and tell the user. */
    /** Tap on a received/sent file → SAVE it to Downloads (used by the ⬇ arrow / menu "Save"). */
    private fun openAttachment(id: String, name: String) {
        net.execute {
            val f = vm.attFile(id)
            val bytes = try { if (f.exists()) f.readBytes() else null } catch (e: Exception) { null }
            if (bytes == null) { main.post { toast("File nahi mili") }; return@execute }
            val ok = saveDownload(name.ifBlank { "file_$id" }, bytes)
            main.post { toast(if (ok) "📎 ${name.ifBlank { "File" }} — SK Downloader folder mein save ho gaya" else "Save nahi ho saka") }
        }
    }

    /** Tap on a photo → OPEN it full-screen INSIDE the app (no download). Tap anywhere to close. */
    private fun showPhotoFull(id: String) {
        net.execute {
            val bmp = try { BitmapFactory.decodeFile(vm.attFile(id).absolutePath) } catch (e: Exception) { null }
            main.post {
                if (bmp == null) { toast("Photo nahi mili"); return@post }
                val iv = ImageView(this).apply {
                    setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(Color.BLACK)
                }
                val d = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
                d.setContentView(iv)
                iv.setOnClickListener { d.dismiss() }
                d.show()
            }
        }
    }

    /** The ⬇ arrow / long-press menu on an attachment: Open (photos), Save to Downloads, Delete. */
    private fun attachmentMenu(c: Contact, id: String, name: String, isPhoto: Boolean) {
        val items = if (isPhoto) arrayOf("👁  Open (dekhein)", "⬇  Save (Downloads)", "🗑  Delete")
                    else          arrayOf("⬇  Save (Downloads)", "🗑  Delete")
        AlertDialog.Builder(this)
            .setTitle(name.ifBlank { if (isPhoto) "Photo" else "File" })
            .setItems(items) { _, which ->
                val label = items[which]
                when {
                    label.contains("Open")   -> showPhotoFull(id)
                    label.contains("Save")   -> openAttachment(id, name)
                    label.contains("Delete") -> { vm.delete(id); contactThread(c, refresh = false) }
                }
            }.show()
    }

    /** Small ⬇ arrow shown beside an attachment bubble; tap it for the Save/Delete menu. */
    private fun dlArrow(onClick: () -> Unit) = TextView(this).apply {
        text = "⬇"; textSize = 15f; setTextColor(Color.parseColor("#8696A0"))
        setPadding(dp(8), dp(6), dp(8), dp(6))
        setOnClickListener { onClick() }
    }

    private fun queryName(uri: android.net.Uri): String {
        var name = "file"
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) c.getString(i)?.let { name = it }
            }
        } catch (e: Exception) {}
        return name
    }

    private fun addChatImage(b: android.graphics.Bitmap) {
        val box = chatBox ?: return
        val img = ImageView(this).apply {
            setImageBitmap(b); adjustViewBounds = true
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.parseColor("#1F2C34")) }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(dp(180), WRAP_CONTENT)
        }
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4); bottomMargin = dp(6) }
            setPadding(dp(4), 0, dp(4), 0)
            addView(img)
        })
    }

    private fun saveDownload(name: String, bytes: ByteArray): Boolean = try {
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/SK Downloader")
            }
            val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
            if (uri == null) false else { contentResolver.openOutputStream(uri)?.use { it.write(bytes) }; true }
        } else {
            val dir = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "SK Downloader")
            dir.mkdirs(); java.io.File(dir, name).writeBytes(bytes); true
        }
    } catch (e: Exception) { false }

    // ============================================================== helpers
    private fun hasMicPermission(): Boolean =
        Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun ensureMicPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 91)
        return false
    }

    private fun ensureCamPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) return true
        requestPermissions(arrayOf(Manifest.permission.CAMERA), 92)
        toast("Camera permission dein, phir Video dobara dabayein")
        return false
    }

    private fun ensurePassword() {
        if (prefs.contains("pw")) return
        ask("Set a call password", true, "Doosre phone yahi password se pehli baar judenge") { p ->
            if (p.length >= 3) { RemoteHost.setPassword(this, p); toast("Password set") }
            else toast("Kam az kam 3 characters")
        }
    }

    /** Android 13+ needs explicit permission to post notifications. Without it, the incoming-call and
     *  missed-call notices silently never appear ("kabhi aati hai kabhi nahi"). Ask once, up front. */
    private fun askNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            try { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 93) } catch (e: Exception) {}
        }
    }

    /** Ask once to be exempt from battery optimisation. This is what lets calls arrive with the app
     *  CLOSED (like WhatsApp): without it, many phones (Xiaomi/Redmi, Oppo, Vivo, Realme, Samsung,
     *  Infinix, Tecno) kill the background call-listener to save battery. Asked only when not already
     *  exempt, and at most once (so it isn't annoying). */
    private fun askBatteryExemption() {
        if (Build.VERSION.SDK_INT < 23) return
        if (prefs.getBoolean("askedBattOpt", false)) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) return
            prefs.edit().putBoolean("askedBattOpt", true).apply()
            dlg().setTitle("Band app par bhi call aaye")
                .setMessage("Taake SK Call band hone par bhi (background mein) call aaye — jaise WhatsApp — is phone par SK Call ko “battery optimisation” se chhoot de dein (Allow / Don't optimize).\n\nKuch phones (Xiaomi, Oppo, Vivo, Samsung…) mein “Autostart” bhi on karna parta hai Settings → Apps → SK Call mein.")
                .setPositiveButton("Ijazat dein") { _, _ ->
                    try {
                        @Suppress("BatteryLife")
                        startActivity(android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            android.net.Uri.parse("package:$packageName")))
                    } catch (e: Exception) {
                        try { startActivity(android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (e2: Exception) {}
                    }
                }
                .setNegativeButton("Baad mein", null).show()
        } catch (e: Exception) {}
    }

    /** Does this phone actually have internet right now? Used to show the right reason when a call fails. */
    private fun hasInternet(): Boolean = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        if (Build.VERSION.SDK_INT >= 23) {
            val n = cm.activeNetwork ?: return false
            val c = cm.getNetworkCapabilities(n) ?: return false
            c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else @Suppress("DEPRECATION") (cm.activeNetworkInfo?.isConnected == true)
    } catch (e: Exception) { true }   // unknown → don't wrongly blame the user's net

    private fun fmtDur(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()
    private fun dlg() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
    private var busyWatchdog: Runnable? = null
    private fun showBusy(msg: String, timeoutMs: Long = 22_000) {
        // A dialog can only be shown from the UI thread; hop there if a background caller slips through.
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { showBusy(msg, timeoutMs) }; return }
        hideBusy()
        // Cancelable so a hung network never traps the user; a watchdog also auto-closes it after the
        // timeout and tells them to try again — this is what stops "Login ho raha hai…" sticking on
        // screen forever when the connection stalls. Calls pass a longer timeout so the ring (which can
        // last ~30s while the other phone wakes up) is not cut short by this watchdog.
        busy = dlg().setMessage(msg).setCancelable(true).show()
        val w = Runnable { if (busy != null) { hideBusy(); toast("Net dheema/band lag raha hai — dobara koshish karein") } }
        busyWatchdog = w; main.postDelayed(w, timeoutMs)
    }
    private fun hideBusy() {
        busyWatchdog?.let { main.removeCallbacks(it) }; busyWatchdog = null
        try { busy?.dismiss() } catch (e: Exception) {}; busy = null
    }

    private fun tv(s: String, size: Float, color: Int = Color.parseColor("#E9EDEF"), bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    // --- WhatsApp-style helpers ---
    private fun waGreen() = Color.parseColor("#00A884")
    private fun waSub() = Color.parseColor("#8696A0")
    /** Green WhatsApp-style top app bar with a title; optional right-side action button. */
    private fun topBar(title: String, actionLabel: String? = null, action: (() -> Unit)? = null) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.parseColor("#1F2C34"))
        setPadding(dp(16), dp(14), dp(16), dp(14))
        addView(tv(title, 20f, Color.WHITE, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (actionLabel != null && action != null)
            addView(Button(this@CallActivity).apply {
                text = actionLabel; textSize = 14f; setTextColor(Color.WHITE); isAllCaps = false
                background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(waGreen()) }
                setPadding(dp(14), dp(6), dp(14), dp(6)); setOnClickListener { action() }
            })
    }
    /** WhatsApp-style top tab bar shared by the main sections. Tap a tab → that section opens, the
     *  current tab stays highlighted. active: 0=Contacts 1=Dial 2=Call log 3=Voice. */
    private fun tabBar(active: Int): LinearLayout {
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Color.parseColor("#1F2C34")) }
        val unread = vm.unplayedCount(); val missed = vm.missedCount()
        val tabs = listOf(
            Triple(0, "👥", "Contacts"),
            Triple(1, "🔢", "Dial"),
            Triple(2, "📞", "Call log" + if (missed > 0) " ($missed)" else ""),
            Triple(3, "🎤", "Voice" + if (unread > 0) " ($unread)" else "")
        )
        val onC = waGreen(); val offC = Color.parseColor("#8696A0")
        for ((idx, icon, label) in tabs) {
            val on = idx == active
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setPadding(dp(2), dp(8), dp(2), dp(0)); isClickable = !on
            }
            cell.addView(tv(icon, 18f, if (on) onC else offC).apply { gravity = Gravity.CENTER })
            cell.addView(tv(label, 11f, if (on) onC else offC, bold = on).apply { gravity = Gravity.CENTER })
            cell.addView(View(this).apply {
                setBackgroundColor(if (on) onC else Color.TRANSPARENT)
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(3)).apply { topMargin = dp(6) }
            })
            if (!on) cell.setOnClickListener { when (idx) { 0 -> listScreen(); 1 -> dialPad(); 2 -> callLog(); else -> voiceInbox() } }
            bar.addView(cell, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        return bar
    }
    /** Round colored avatar with the first letter of a name (like WhatsApp contact circles). */
    /** Where a contact's (or my own) profile photo is stored — fully local, never uploaded. */
    private fun avatarFile(handle: String) = java.io.File(java.io.File(filesDir, "avatars").apply { mkdirs() },
        handle.trim().lowercase().replace(Regex("[^a-z0-9]"), "_") + ".jpg")

    /** Crop a bitmap into a circle at the given pixel size (for round profile photos). */
    private fun circleBitmap(src: Bitmap, px: Int): Bitmap {
        val out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val scaled = Bitmap.createScaledBitmap(src, px, px, true)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        val r = px / 2f
        canvas.drawCircle(r, r, r, paint)
        return out
    }

    /** Avatar: a saved profile photo (round) if the contact has one, else the WhatsApp-style colour letter. */
    private fun avatar(name: String, size: Int = 44, handle: String? = null): View {
        val f = handle?.let { avatarFile(it) }
        if (f != null && f.exists()) {
            val bmp = try { BitmapFactory.decodeFile(f.absolutePath) } catch (e: Exception) { null }
            if (bmp != null) return ImageView(this).apply {
                setImageBitmap(circleBitmap(bmp, dp(size)))
                layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { marginEnd = dp(14) }
            }
        }
        val letter = name.trim().ifBlank { "?" }.substring(0, 1).uppercase()
        val colors = arrayOf("#00A884", "#53BDEB", "#6A7175", "#F15C6D", "#7F66FF", "#FFB300", "#F96500")
        val c = colors[Math.abs(name.hashCode()) % colors.size]
        return TextView(this).apply {
            text = letter; setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor(c)) }
            layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { marginEnd = dp(14) }
        }
    }

    private var avatarForHandle: String? = null   // which handle we are picking a photo for
    private var avatarIsMine = false               // true when the pick is for MY OWN profile photo

    /** MY OWN profile photo (WhatsApp-style): set / change / remove it. It is saved under my own SK ID
     *  and then sent (E2E, sealed per contact) to every contact, so it shows up as MY picture on their
     *  phones automatically — nothing is stored in the clear on any server. */
    private fun myAvatarMenu() {
        val me = acct.handle()
        val has = avatarFile(me).exists()
        val items = if (has) arrayOf("🖼 Nayi photo lagayein", "🗑 Photo hatayein") else arrayOf("🖼 Photo lagayein")
        AlertDialog.Builder(this).setTitle("Meri profile photo").setItems(items) { _, w ->
            when {
                items[w].contains("hatayein") -> {
                    try { avatarFile(me).delete() } catch (e: Exception) {}
                    toast("Photo hata di"); listScreen()
                    net.execute { shareMyAvatarToAll(null) }   // tell contacts to remove it too
                }
                else -> { avatarForHandle = me; avatarIsMine = true
                    try { startActivityForResult(android.content.Intent(android.content.Intent.ACTION_GET_CONTENT).setType("image/*"), REQ_AVATAR) }
                    catch (e: Exception) { toast("Gallery nahi khuli") } }
            }
        }.show()
    }

    /** Tap a contact's avatar: their own picture syncs by itself; this only sets a LOCAL custom photo
     *  (fallback for a contact who hasn't set one). Their own photo, when it arrives, will replace it. */
    private fun avatarMenu(c: Contact) {
        val has = avatarFile(c.handle).exists()
        val items = if (has) arrayOf("🖼 Local photo badlein", "🗑 Local photo hatayein") else arrayOf("🖼 Local photo lagayein")
        AlertDialog.Builder(this).setTitle(c.name.ifBlank { c.handle })
            .setMessage("Is contact ki apni profile photo khud-ba-khud sync hoti hai. Yahan sirf aap apne phone ke liye ek photo laga sakte hain.")
            .setItems(items) { _, w ->
            when {
                items[w].contains("hatayein") -> { try { avatarFile(c.handle).delete() } catch (e: Exception) {}; toast("Photo hata di"); contactThread(c, refresh = false) }
                else -> { avatarForHandle = c.handle; avatarIsMine = false
                    try { startActivityForResult(android.content.Intent(android.content.Intent.ACTION_GET_CONTENT).setType("image/*"), REQ_AVATAR) }
                    catch (e: Exception) { toast("Gallery nahi khuli") } }
            }
        }.show()
    }

    /** Save the picked image as a square JPEG profile photo under `handle`. When it is my own photo,
     *  also share it (E2E) to every contact. */
    private fun saveAvatar(handle: String, uri: android.net.Uri, mine: Boolean) {
        net.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@execute
                var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@execute
                val side = minOf(bmp.width, bmp.height)
                // centre-crop to a square, then downscale to keep the file small
                bmp = Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
                if (side > 512) bmp = Bitmap.createScaledBitmap(bmp, 512, 512, true)
                avatarFile(handle).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                if (mine) {
                    val shareBytes = avatarBytesForShare(avatarFile(handle))
                    main.post { toast("Profile photo laga di ✅ — contacts ko bheji ja rahi hai"); listScreen() }
                    if (shareBytes != null) shareMyAvatarToAll(shareBytes)
                } else {
                    main.post { toast("Photo laga di ✅"); loadContacts().firstOrNull { it.handle == handle }?.let { contactThread(it, refresh = false) } }
                }
            } catch (e: Exception) { main.post { toast("Photo save nahi hui") } }
        }
    }

    /** Read my saved avatar and shrink it (JPEG) so it fits the E2E mailbox per-item limit. */
    private fun avatarBytesForShare(f: java.io.File): ByteArray? {
        return try {
            val raw = f.readBytes()
            if (raw.size <= MAILBOX_MAX) raw else fitPhoto(raw)
        } catch (e: Exception) { null }
    }

    /** Send MY avatar (E2E, sealed per contact) to one contact's mailbox.
     *  envelope: "SKM1" + type(4=avatar) + photo bytes (empty bytes = "remove my photo"). */
    private fun shareMyAvatarTo(handle: String, pubHex: String, bytes: ByteArray?): Boolean {
        return try {
            if (pubHex.length != 130) return false
            val body = "SKM1".toByteArray(Charsets.US_ASCII) + byteArrayOf(4) + (bytes ?: ByteArray(0))
            val sealed = client.sealTo(pubHex, body) ?: return false
            val b64 = android.util.Base64.encodeToString(sealed, android.util.Base64.NO_WRAP)
            if (b64.length > 128000) return false
            acct.deposit(handle, b64); true
        } catch (e: Exception) { false }
    }

    /** Push MY avatar to every contact (on change / remove). bytes = null means "remove". */
    private fun shareMyAvatarToAll(bytes: ByteArray?) {
        val av = getSharedPreferences("sk_avatar", Context.MODE_PRIVATE).edit()
        for (c in loadContacts()) {
            val pub = (acct.lookup(c.handle)?.pub?.ifBlank { c.pub } ?: c.pub)
            val sent = shareMyAvatarTo(c.handle, pub, bytes)
            // only mark "pushed" when it actually went out; on removal clear the flag so a new photo re-pushes
            if (bytes == null) av.putBoolean("avpushed_${c.handle}", false)
            else if (sent) av.putBoolean("avpushed_${c.handle}", true)
        }
        av.apply()
    }

    /** First time I open a chat with a contact, make sure they have my current photo (covers contacts
     *  added after I last changed it, and reinstalls). Guarded so it is sent at most once per contact. */
    private fun pushMyAvatarOnceTo(handle: String) {
        val me = acct.handle()
        val f = avatarFile(me)
        if (!f.exists()) return
        val av = getSharedPreferences("sk_avatar", Context.MODE_PRIVATE)
        val key = "avpushed_$handle"
        if (av.getBoolean(key, false)) return
        net.execute {
            val pub = acct.lookup(handle)?.pub ?: loadContacts().firstOrNull { it.handle == handle }?.pub ?: return@execute
            val bytes = avatarBytesForShare(f) ?: return@execute
            shareMyAvatarTo(handle, pub, bytes)
            av.edit().putBoolean(key, true).apply()
        }
    }
    /** A WhatsApp-style chat-list row: avatar + name + subtitle. */
    // Contacts list rows register their green-dot view here so one background pass can light up
    // whoever is online right now (WhatsApp-style). Cleared and rebuilt each time listScreen() runs.
    private val presenceDots = HashMap<String, TextView>()

    /** A contact row with a WhatsApp-style online dot. The dot starts hidden; refreshPresence() turns
     *  it green for any contact the relay reports as online (lastSeen within ~75s). */
    private fun contactRow(c: Contact, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isClickable = true
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply { setColor(Color.parseColor("#0B141A")) }
        addView(avatar(c.name.ifBlank { c.handle }, 44, c.handle))
        addView(LinearLayout(this@CallActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(tv(c.name.ifBlank { c.handle }, 17f))
            addView(tv("SK ID ${c.handle}", 13f, waSub()))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val dot = TextView(this@CallActivity).apply {
            text = "●"; textSize = 14f; setTextColor(waGreen()); visibility = View.GONE
            setPadding(dp(8), 0, dp(4), 0)
        }
        presenceDots[c.handle] = dot
        addView(dot)
        setOnClickListener { onClick() }
    }

    /** One background sweep: ask the relay who is online and light their dot. Safe if the relay is an
     *  older build (no "online" field) — then nobody shows a dot, nothing breaks. */
    private fun refreshPresence(contacts: List<Contact>) {
        if (contacts.isEmpty()) return
        net.execute {
            for (c in contacts) {
                val on = try { acct.presence(c.handle) } catch (e: Exception) { false }
                if (on) main.post { presenceDots[c.handle]?.visibility = View.VISIBLE }
            }
        }
    }

    private fun chatRow(name: String, sub: String, handle: String? = null, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isClickable = true
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply { setColor(Color.parseColor("#0B141A")) }
        addView(avatar(name, 44, handle))
        addView(LinearLayout(this@CallActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(tv(name, 17f))
            addView(tv(sub, 13f, waSub()))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        setOnClickListener { onClick() }
    }

    private fun chip(label: String, color: String = "#1F2C34", onClick: (View) -> Unit) = Button(this).apply {
        text = label; textSize = 14f; setTextColor(Color.WHITE); isAllCaps = false
        background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.parseColor(color)) }
        setPadding(dp(14), dp(8), dp(14), dp(8)); setOnClickListener(onClick)
        (layoutParams as? LinearLayout.LayoutParams)?.marginEnd = dp(8)
    }

    private fun bigBtn(label: String, color: String, onClick: (View) -> Unit) = Button(this).apply {
        text = label; textSize = 17f; setTextColor(Color.WHITE); isAllCaps = false
        background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Color.parseColor(color)) }
        setPadding(dp(18), dp(14), dp(18), dp(14)); setOnClickListener(onClick)
    }

    /** Compact ICON-ONLY call button (no words), so every control fits on one screen without scrolling. */
    private fun iconBtn(icon: String, bg: String = "#1F2C34", onClick: (View) -> Unit) = Button(this).apply {
        text = icon; textSize = 22f; isAllCaps = false; setTextColor(Color.WHITE)
        background = GradientDrawable().apply { cornerRadius = dp(28).toFloat(); setColor(Color.parseColor(bg)) }
        setPadding(0, dp(12), 0, dp(12)); minWidth = 0; setOnClickListener(onClick)
    }

    private fun card(title: String, sub: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; isClickable = true
        background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.parseColor("#111B21")) }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
        setPadding(dp(16), dp(14), dp(16), dp(14))
        addView(tv(title, 17f)); addView(tv(sub, 12f, Color.LTGRAY))
        setOnClickListener { onClick() }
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
        val input = EditText(this).apply {
            this.hint = hint
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
        }
        dlg().setTitle(title).setView(input).setPositiveButton("OK") { _, _ -> onOk(input.text.toString()) }.setNegativeButton("Cancel", null).show()
    }
}
