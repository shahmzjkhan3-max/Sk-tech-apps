package pk.sktech.ytdl

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * 🖥 Remote: see and control your own computers (SK Downloader must be open on them with
 * "Let my phone see and control this computer" turned on). Several computers can be paired;
 * each one is paired once with its password + an "Allow" click on the computer.
 */
class RemoteActivity : Activity() {
    private val client by lazy { RemoteClient(this) }
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadExecutor()
    private val sender = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("sk_remote", Context.MODE_PRIVATE) }
    @Volatile private var conn: RemoteClient.Connection? = null
    @Volatile private var viewing = false
    @Volatile private var viewerPhoneHost = false   // true while viewing a phone (not a computer)
    private var computer: RemoteClient.Computer? = null
    private var busy: AlertDialog? = null
    private var monitor = 1
    private lateinit var screen: ScreenView
    private val sound = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
    @Volatile private var soundOn = false
    private var soundThread: Thread? = null
    // --- pulling files from a phone host (works even while that phone is locked) ---
    @Volatile private var onLs: ((JSONObject) -> Unit)? = null
    private var dlName = ""
    private var dlSize = 0L
    private var dlBuf: java.io.ByteArrayOutputStream? = null
    @Volatile private var onDlProgress: ((Long, Long) -> Unit)? = null
    @Volatile private var onDlDone: ((String?, ByteArray?, String) -> Unit)? = null  // (error, bytes, name)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showList()
    }

    // =============================================================== list of computers
    private fun showList() {
        viewing = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(16)) }
        list.addView(text("🖥 Remote — my computers", 22f, bold = true))
        list.addView(text("Tap a computer to see and control its screen. Everything is encrypted end-to-end.", 14f, Color.LTGRAY).apply { setPadding(0, dp(4), 0, dp(12)) })
        val computers = client.computers()
        if (computers.isEmpty()) {
            list.addView(text("No computer added yet.\n\nOn the computer: open SK Downloader → tick “Let my phone see and control this computer” → set a password. Then tap ➕ below.", 15f, Color.LTGRAY).apply { setPadding(0, dp(8), 0, dp(16)) })
        }
        for (c in computers) {
            val cardView = card("💻  ${c.name}", "SK ID ${RemoteClient.prettyId(RemoteClient.skId(c.id))}" + (if (c.addrs.isNotEmpty()) "  ·  " + c.addrs.take(2).joinToString(" · ") else ""), { open(c) }, { manage(c) })
            // a visible ✏ button to rename / remove this computer (so the user does not have to discover long-press)
            val editBtn = Button(this).apply {
                text = "✏"; textSize = 18f; setTextColor(Color.WHITE); isAllCaps = false
                background = GradientDrawable().apply { setColor(Color.parseColor("#334155")); cornerRadius = dp(14).toFloat() }
                setPadding(0, 0, 0, 0); minWidth = 0; minimumWidth = 0
                contentDescription = "Rename / Remove"
                setOnClickListener { manage(c) }
            }
            val rowL = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(cardView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(editBtn, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginStart = dp(8) })
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
            }
            list.addView(rowL)
        }
        list.addView(bigButton("➕  Add a computer") { addComputer() }.apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        })
        val hostOn = RemoteHost.isEnabled(this) && RemoteHostService.instance != null
        list.addView(card(if (hostOn) "📱  This phone is shareable (ON)" else "📱  Let another phone control this phone",
            "Your own other phone can then see and control this one. Tap to set up.", { hostDialog() }, { hostDialog() }).apply {
            (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(10)
        })
        list.addView(text("🌍 Works from anywhere: on the same Wi-Fi it connects directly; on mobile data or in another country it connects through the internet automatically (still encrypted end-to-end). No VPN, no other app, no IP address needed.\n\nThe computer only has to be on, awake, with SK Downloader open (it can stay in the tray).\n\n✏ ke button se kisi bhi computer ka naam badlein (jaise “Mera Laptop”, “Office PC”) ya use hata dein — taake pehchanna aasan ho.", 13f, Color.GRAY).apply { setPadding(0, dp(18), 0, 0) })
        list.addView(bigButton("Close", Color.parseColor("#334155")) { finish() }.apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(18)
        })
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0f172a")); addView(list) }
        applyInsets(scroll)
        setContentView(scroll)
        showSystemBars() // only after the screen exists (Samsung crashes otherwise)
    }

    // ------- host mode: this phone shows its screen to your other phone -------
    private fun hostDialog() {
        val on = RemoteHost.isEnabled(this) && RemoteHostService.instance != null
        val acc = RemoteInputService.available()
        val hasPw = RemoteHost.hasPassword(this)
        val sk = RemoteClient.prettyId(RemoteHost.skIdOf(this))
        // NOTE: a plain AlertDialog cannot show BOTH a message AND setItems() — the message hides the
        // list, so the action buttons used to vanish. Build the whole thing as a custom view instead.
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), dp(8)) }
        box.addView(text("This phone's SK ID:", 13f, Color.LTGRAY))
        box.addView(text(sk, 22f, Color.WHITE, bold = true).apply { setPadding(0, dp(2), 0, dp(10)) })
        val filesOk = if (Build.VERSION.SDK_INT >= 30) android.os.Environment.isExternalStorageManager() else true
        box.addView(text((if (hasPw) "✓ Password is set" else "✗ No password yet") + "\n" +
            (if (acc) "✓ Control is allowed (Accessibility on)" else "✗ Control not allowed yet — you can see the screen but not tap") + "\n" +
            (if (filesOk) "✓ File access allowed (your other phone can copy files)" else "✗ File access off — the other phone would see empty folders") + "\n" +
            (if (on) "✓ Sharing is ON" else "✗ Sharing is OFF"), 14f, Color.LTGRAY).apply { setPadding(0, 0, 0, dp(10)) })

        val holder = ScrollView(this).apply { addView(box) }
        val d = dlg().setTitle("📱 Let another phone control this one").setView(holder).setNegativeButton("Close", null).create()

        box.addView(row(if (hasPw) "✏  Change password" else "🔑  Set password", "Another phone needs this to connect") {
            d.dismiss()
            ask("Remote password for this phone", "", true, hint = "at least 4 characters") { pw ->
                if (pw.length < 4) toast("Password must be at least 4 characters") else { RemoteHost.setPassword(this, pw); toast("Password saved"); hostDialog() }
            }
        })
        box.addView(row("🖐  Allow control (Accessibility)", if (acc) "On" else "Needed only to let the other phone tap") {
            d.dismiss()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); toast("Find “SK Downloader” and turn it on")
        })
        box.addView(row("📂  Allow file access (All files)", if (filesOk) "On" else "So the other phone can browse & copy files") {
            d.dismiss()
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                toast("Turn ON “Allow access to manage all files” for SK Downloader")
            } else toast("Already allowed on this Android version")
        })
        box.addView(row(if (on) "⏹  Stop sharing this phone" else "▶  Start sharing this phone", if (on) "Sharing is ON now" else "Turn ON so the other phone can connect") {
            if (on) { RemoteHost.setEnabled(this, false); RemoteHostService.stop(this); toast("Sharing stopped"); d.dismiss(); showList() }
            else if (!hasPw) toast("Set a password first")
            else { d.dismiss(); startHost() }
        })
        box.addView(text("\nThe phone must be unlocked to be controlled. A notification always shows while it is shared.", 12f, Color.LTGRAY))
        d.show()
    }

    private fun startHost() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
        try { startActivityForResult(mgr.createScreenCaptureIntent(), REQ_PROJECTION) }
        catch (e: Exception) { toast("Could not start screen sharing: ${e.message}") }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PROJECTION) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                RemoteHost.setEnabled(this, true)
                RemoteHostService.start(this, resultCode, data)
                toast("This phone is now shareable. Keep it unlocked to allow control.")
                showList()
            } else toast("Screen sharing was not allowed.")
        }
    }

    private fun manage(c: RemoteClient.Computer) {
        dlg().setTitle(c.name).setItems(arrayOf("✏ Rename", "🗑 Remove from this phone")) { _, i ->
            if (i == 0) ask("Name", c.name, false) { n ->
                if (n.isNotBlank()) { c.name = n.take(40); client.remember(c); showList() }
            } else dlg().setMessage("Remove “${c.name}”? To use it again you will need its password and the Allow click on the computer.")
                .setPositiveButton("Remove") { _, _ -> client.forget(c.id); showList() }
                .setNegativeButton("Cancel", null).show()
        }.show()
    }

    private fun addComputer() {
        showBusy("Looking for computers on this Wi-Fi…")
        net.execute {
            val found = try { client.discover() } catch (e: Throwable) { emptyList() }
            main.post {
                hideBusy()
                val known = client.computers().map { it.id }.toSet()
                val labels = found.map { "💻 ${it.name}  (${it.host})" + if (it.id in known) "  ✓ added" else "" } + "🌍 Enter the computer's SK ID (from anywhere)" + "⌨ Type the address (e.g. 192.168.1.5)"
                dlg().setTitle(if (found.isEmpty()) "No computer found on this Wi-Fi" else "Computers found")
                    .setItems(labels.toTypedArray()) { _, i ->
                        if (i < found.size) {
                            val f = found[i]
                            val saved = client.computers().firstOrNull { it.id == f.id }
                            if (saved != null) open(saved, f.host) else askPassword { pw -> pair(f.host, f.port, pw, null) }
                        } else if (i == found.size) askSkId { id ->
                            val saved = client.computers().firstOrNull { RemoteClient.skId(it.id) == id }
                            if (saved != null) open(saved) else askPassword { pw -> pair(null, RemoteClient.PORT, pw, null, id) }
                        } else ask("Computer address", "", false, hint = "192.168.1.5") { host ->
                            if (host.isNotBlank()) askPassword { pw -> pair(host.trim(), RemoteClient.PORT, pw, null) }
                        }
                    }
                    .setNegativeButton("Cancel", null).show()
                if (found.isEmpty()) toast("Not on the same Wi-Fi? Use the computer's SK ID (shown in SK Downloader on the computer)")
            }
        }
    }

    private fun askSkId(onOk: (String) -> Unit) =
        ask("SK ID of the computer", "", false, hint = "123 456 789  (shown in SK Downloader on the computer)") { t ->
            val id = t.filter { it.isDigit() }
            if (id.length == 9) onOk(id) else if (t.isNotBlank()) toast("The SK ID has 9 digits")
        }

    private fun askPassword(onOk: (String) -> Unit) =
        ask("Remote password of the computer", "", true, hint = "The password set in SK Downloader on the computer") { if (it.isNotEmpty()) onOk(it) }

    /** First connection to a computer: password + Allow on the computer (same code on both). */
    private fun pair(host: String?, port: Int, pw: String, expectPub: String?, skId: String? = null) {
        showBusy(if (host == null) "Connecting through the internet…" else "Connecting…")
        net.execute {
            try {
                val waiting: (String) -> Unit = { code ->
                    main.post {
                        showBusy("Code:  $code\n\nNow press “Yes / Allow” on the computer.\nCheck that the computer shows the same code.")
                    }
                }
                val (c, info) = if (host == null) client.connectRelay(skId!!, pw, expectPub, onWaiting = waiting)
                    else client.connect(host, port, pw, expectPub, onWaiting = waiting)
                client.remember(info)
                main.post { hideBusy(); toast("✅ Paired with ${info.name}"); startViewer(c, info) }
            } catch (e: RemoteClient.RemoteError) {
                main.post {
                    hideBusy()
                    if (e.code == "password") dlg().setTitle("Wrong password").setMessage("Try again?")
                        .setPositiveButton("Try again") { _, _ -> askPassword { p -> pair(host, port, p, expectPub, skId) } }
                        .setNegativeButton("Cancel", null).show()
                    else error(e.message)
                }
            } catch (e: Throwable) {
                main.post { hideBusy(); error("Error: ${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    /** A paired computer: tries its Wi-Fi addresses first, then the internet (SK relay). */
    private fun open(c: RemoteClient.Computer, preferHost: String? = null) {
        showBusy("Connecting to ${c.name}…")
        net.execute {
            val local = RemoteClient.onLocalNetwork()
            val hosts: List<String?> = (if (local || preferHost != null) (listOfNotNull(preferHost) + c.addrs.take(3)).distinct() else emptyList()) + listOf(null)
            var last: RemoteClient.RemoteError? = null
            for (h in hosts) {
                try {
                    if (h == null) main.post { showBusy("Connecting to ${c.name} through the internet…") }
                    val (conn, info) = if (h == null) client.connectRelay(RemoteClient.skId(c.id), null, c.pub) { }
                        else client.connect(h, c.port, null, c.pub, connectMs = 2500) { }
                    info.name = c.name.takeIf { it.isNotBlank() } ?: info.name
                    client.remember(info)
                    main.post { hideBusy(); startViewer(conn, info) }
                    return@execute
                } catch (e: RemoteClient.RemoteError) {
                    last = e
                    if (e.code == "key") break
                    if (e.code == "password") { // the computer removed this phone: pair again (same computer key)
                        main.post { hideBusy(); toast("${c.name} needs pairing again"); askPassword { pw -> pair(h, c.port, pw, c.pub, RemoteClient.skId(c.id)) } }
                        return@execute
                    }
                } catch (e: Throwable) {
                    last = RemoteClient.RemoteError("Error: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            main.post {
                hideBusy()
                dlg().setTitle("Could not connect").setMessage(last?.message ?: "No address")
                    .setPositiveButton("Try again") { _, _ -> open(c) }
                    .setNeutralButton("Type address") { _, _ ->
                        ask("Computer address", "", false, hint = "192.168.1.5") { h -> if (h.isNotBlank()) open(c, h.trim()) }
                    }
                    .setNegativeButton("Cancel", null).show()
            }
        }
    }

    // =============================================================== the screen viewer
    // 0 = Auto (default), 1 = Fastest, 2 = Fast, 3 = Balanced, 4 = Sharp
    private fun quality(): Int = prefs.getInt("quality2", 0)

    private fun sendView() {
        val internet = conn?.viaInternet == true
        val (w, q) = when (quality()) {
            1 -> 1100 to 45; 2 -> 1366 to 58; 3 -> 1800 to 72; 4 -> 2560 to 88
            else -> if (internet) 1366 to 58 else 1800 to 72 // Auto: readable text, still smooth
        }
        send(JSONObject().put("t", "view").put("monitor", monitor).put("w", w).put("q", q))
    }

    private fun send(j: JSONObject) {
        val c = conn ?: return
        sender.execute { try { c.send(j) } catch (e: Exception) { } }
    }

    private fun startViewer(c: RemoteClient.Connection, info: RemoteClient.Computer) {
        conn = c; computer = info; viewing = true; monitor = 1
        if (c.viaInternet) toast("🌍 Connected through the internet — encrypted end-to-end")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        screen = ScreenView(this)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        // touchpad panel below the picture: move the mouse from outside the screen, Left / Right buttons
        val pad = PadArea(this)
        fun mouseButton(label: String, onTouch: (Boolean) -> Unit) = Button(this).apply {
            text = label; textSize = 13f; setTextColor(Color.WHITE); isAllCaps = false
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.parseColor("#334155")) }
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { v.isPressed = true; v.alpha = 0.6f; onTouch(true) }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; v.alpha = 1f; onTouch(false) }
                }
                true
            }
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(mouseButton("Left\n(hold = drag)") { down -> screen.leftButton(down) },
                LinearLayout.LayoutParams(dp(92), 0, 1f).apply { setMargins(dp(6), dp(4), dp(4), dp(3)) })
            addView(mouseButton("Right") { down -> if (down) screen.clickAtCursor("right", 1) },
                LinearLayout.LayoutParams(dp(92), 0, 1f).apply { setMargins(dp(6), dp(3), dp(4), dp(4)) })
        }
        val padPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Color.parseColor("#0f172a"))
            setPadding(dp(4), dp(4), dp(4), dp(4)); visibility = View.GONE
            addView(pad, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(buttons, LinearLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT))
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(screen, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(padPanel, LinearLayout.LayoutParams(MATCH_PARENT, dp(if (resources.configuration.orientation == 2) 110 else 150)))
        }
        root.addView(column, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        // padMode = the picture itself acts as a touchpad (slide = move cursor, tap = click, hold = right-click).
        // The button pad below is a separate, optional panel (toggle in the bar) — it stays hidden by default.
        fun applyPadMode(on: Boolean) { screen.padMode = on; screen.invalidate() }
        val phoneHost = c.kind == "phone"
        viewerPhoneHost = phoneHost
        applyPadMode(if (phoneHost) false else prefs.getBoolean("touchpad", true))

        // invisible text box that receives the phone keyboard
        val kb = EditText(this).apply {
            alpha = 0f; isCursorVisible = false; setBackgroundColor(Color.TRANSPARENT)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_SEND
        }
        var resetting = false
        fun reset() { resetting = true; kb.setText(SENTINEL); kb.setSelection(SENTINEL.length); resetting = false }
        reset()
        kb.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (resetting) return
                val t = s?.toString() ?: ""
                when {
                    t.length < SENTINEL.length -> repeat(SENTINEL.length - t.length) { key("backspace") }
                    t.startsWith(SENTINEL) -> t.substring(SENTINEL.length).takeIf { it.isNotEmpty() }?.let { typeText(it) }
                    else -> typeText(t)
                }
                main.post { reset() }
            }
        })
        kb.setOnEditorActionListener { _, _, _ -> key("enter"); true }
        kb.setOnKeyListener { _, code, ev ->
            if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                KeyEvent.KEYCODE_DEL -> { key("backspace"); true }
                KeyEvent.KEYCODE_ENTER -> { key("enter"); true }
                else -> false
            }
        }
        root.addView(kb, FrameLayout.LayoutParams(dp(2), dp(2), Gravity.BOTTOM))

        // special keys row
        val keys = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(4), dp(4), dp(4), dp(4)) }
        for ((label, k, mods) in KEYS) keys.addView(chip(label) { key(k, mods) })
        val keysBar = HorizontalScrollView(this).apply {
            setBackgroundColor(Color.argb(200, 15, 23, 42)); visibility = View.GONE; addView(keys)
        }
        // tool bar
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(200, 15, 23, 42)); setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        bar.addView(chip("✕") { disconnect(null) })
        bar.addView(chip("⌨ Keyboard") {
            kb.requestFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(kb, InputMethodManager.SHOW_IMPLICIT)
        })
        bar.addView(chip(if (prefs.getBoolean("touchpad", true)) "🖱 Touchpad: On" else "👆 Touch: Direct") {
            val on = !screen.padMode
            prefs.edit().putBoolean("touchpad", on).apply()
            applyPadMode(on)
            (it as Button).text = if (on) "🖱 Touchpad: On" else "👆 Touch: Direct"
            toast(if (on) "🖱 Touchpad: picture pe ungli slide = mouse, tap = click, daba kar rakhein = right-click" else "👆 Direct: jahan tap karein wahan click")
        })
        bar.addView(chip("⬛ Buttons") {
            val show = padPanel.visibility != View.VISIBLE
            padPanel.visibility = if (show) View.VISIBLE else View.GONE
            (it as Button).text = if (show) "⬛ Buttons: On" else "⬛ Buttons"
        })
        bar.addView(chip("Keys") { keysBar.visibility = if (keysBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
        if (c.monitors > 1) bar.addView(chip("🖥 Screen 1/${c.monitors}") {
            monitor = monitor % c.monitors + 1; (it as Button).text = "🖥 Screen $monitor/${c.monitors}"; screen.resetZoom(); sendView()
        })
        soundOn = prefs.getBoolean("sound", false)
        bar.addView(chip(if (soundOn) "🔊 Sound: On" else "🔈 Sound: Off") {
            soundOn = !soundOn
            prefs.edit().putBoolean("sound", soundOn).apply()
            (it as Button).text = if (soundOn) "🔊 Sound: On" else "🔈 Sound: Off"
            setSound(soundOn)
        })
        if (phoneHost) {
            bar.addView(chip("◀ Back") { key("back") })
            bar.addView(chip("⬤ Home") { key("home") })
            bar.addView(chip("▢ Apps") { key("recents") })
        }
        bar.addView(chip("📁 Files") { filesDialog() })   // browse + copy files from a phone OR a computer
        bar.addView(chip("⚙ Quality") { qualityDialog() })
        bar.addView(chip("❓") { gestureHelp() })
        bar.addView(text(info.name, 13f, Color.LTGRAY).apply { setPadding(dp(8), 0, dp(8), 0); maxLines = 1 })
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(HorizontalScrollView(this@RemoteActivity).apply { addView(bar) })
            addView(keysBar)
        }
        root.addView(top, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
        val toggle = chip("☰") { top.visibility = if (top.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        root.addView(toggle, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(10), dp(10)) })
        applyInsets(root)
        setContentView(root)
        hideSystemBars()
        if (!prefs.getBoolean("helpShown", false)) { prefs.edit().putBoolean("helpShown", true).apply(); gestureHelp() }

        sendView()
        if (soundOn) setSound(true)
        Thread {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
            try {
                while (viewing && conn === c) {
                    val p = c.recv()
                    if (p[0].toInt() == RemoteClient.T_JPEG) {
                        send(JSONObject().put("t", "ack")) // at once: the computer starts the next picture meanwhile
                        val bmp = BitmapFactory.decodeByteArray(p, 1, p.size - 1, opts)
                        if (bmp != null) main.post { if (conn === c) screen.setFrame(bmp) }
                    } else if (p[0].toInt() == RemoteClient.T_AUDIO) {
                        if (soundOn) {
                            if (sound.size > 12) sound.clear() // fell behind: skip ahead, keep it live
                            sound.offer(p)
                        }
                    } else if (p[0].toInt() == RemoteClient.T_FILE) {
                        val b = dlBuf
                        if (b != null) {
                            b.write(p, 1, p.size - 1)
                            val done = b.size().toLong(); val total = dlSize
                            onDlProgress?.let { cb -> main.post { cb(done, total) } }
                        }
                    } else if (p[0].toInt() == RemoteClient.T_JSON) {
                        val m = JSONObject(String(p, 1, p.size - 1, Charsets.UTF_8))
                        when (m.optString("t")) {
                            "info" -> main.post { toast(m.optString("msg")) }
                            "ls" -> onLs?.let { cb -> main.post { cb(m) } }
                            "file" -> { dlName = m.optString("name"); dlSize = m.optLong("size"); dlBuf = java.io.ByteArrayOutputStream() }
                            "fileEnd" -> {
                                val bytes = dlBuf?.toByteArray(); dlBuf = null; val nm = dlName
                                onDlDone?.let { cb -> main.post { cb(null, bytes, nm) } }
                            }
                            "err" -> {
                                if (dlBuf != null || onDlDone != null) {
                                    val nm = dlName; dlBuf = null
                                    onDlDone?.let { cb -> main.post { cb(m.optString("msg", "Error"), null, nm) } }
                                } else main.post { toast(m.optString("msg")) }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                main.post { if (conn === c && viewing) disconnect("Connection to ${info.name} was closed.") }
            }
        }.start()
    }

    /** Computer sound on the phone: asks the computer to start / stop sending it. */
    private fun setSound(on: Boolean) {
        send(JSONObject().put("t", "audio").put("on", on))
        sound.clear()
        if (on && soundThread == null) {
            soundThread = Thread {
                var track: AudioTrack? = null
                var rate = 0
                var ch = 0
                try {
                    while (soundThread === Thread.currentThread()) {
                        val p = sound.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                        if (p.size < 6) continue
                        val r = java.nio.ByteBuffer.wrap(p, 1, 4).int
                        val c = p[5].toInt()
                        if (track == null || r != rate || c != ch) {
                            track?.release()
                            rate = r; ch = c
                            val mask = if (c == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
                            val min = AudioTrack.getMinBufferSize(r, mask, AudioFormat.ENCODING_PCM_16BIT)
                            track = AudioTrack.Builder()
                                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                                .setAudioFormat(AudioFormat.Builder().setSampleRate(r).setChannelMask(mask)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                                .setBufferSizeInBytes(maxOf(min, r * c * 2 / 4)) // ~250 ms
                                .setTransferMode(AudioTrack.MODE_STREAM).build()
                            track!!.play()
                        }
                        track!!.write(p, 6, p.size - 6)
                    }
                } catch (e: Exception) { } finally { track?.release() }
            }.apply { isDaemon = true; start() }
        } else if (!on) soundThread = null
    }

    private fun disconnect(reason: String?) {
        soundThread = null
        sound.clear()
        onLs = null; onDlDone = null; onDlProgress = null; dlBuf = null
        val c = conn
        conn = null; viewing = false
        if (c != null) sender.execute { try { c.send(JSONObject().put("t", "bye")) } catch (e: Exception) { }; c.close() }
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(window.decorView.windowToken, 0)
        showList()
        reason?.let { toast(it) }
    }

    private fun qualityDialog() {
        val names = arrayOf("🚀 Auto (recommended — less lag)", "⚡⚡ Fastest (least lag, softer picture)",
            "⚡ Fast (slow internet)", "⚖ Balanced", "🔍 Sharp (fast Wi-Fi only)")
        dlg().setTitle("Picture quality / speed").setSingleChoiceItems(names, quality()) { d, i ->
            prefs.edit().putInt("quality2", i).apply(); sendView(); d.dismiss()
        }.show()
    }

    // =============================================================== 📁 Files on the phone host
    private fun fmtSize(n: Long): String = when {
        n <= 0 -> ""
        n >= 1L shl 30 -> "%.1f GB".format(n / (1L shl 30).toDouble())
        n >= 1L shl 20 -> "%.1f MB".format(n / (1L shl 20).toDouble())
        n >= 1L shl 10 -> "%d KB".format(n / (1L shl 10))
        else -> "$n B"
    }

    /** Browse the other phone's storage and pull a file down to this phone — works while it is locked. */
    private fun filesDialog() {
        val holder = ScrollView(this)
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(4), dp(4), dp(4)) }
        holder.addView(listBox)
        val title = TextView(this).apply { setPadding(dp(16), dp(14), dp(16), dp(8)); textSize = 18f; setTextColor(Color.WHITE); text = "📁 Files on ${computer?.name ?: "that phone"}" }
        val d = dlg().setCustomTitle(title).setView(holder).setNegativeButton("Close", null).create()
        d.setOnDismissListener { onLs = null }

        fun render(m: JSONObject) {
            listBox.removeAllViews()
            val roots = m.optBoolean("roots", false)
            val up = m.optString("up", "")
            val path = m.optString("path", "")
            if (!roots) {
                listBox.addView(row("⬆  ..", if (up.isBlank()) "Back to folders" else up) { browseTo(listBox, up) })
            }
            m.optString("error").takeIf { it.isNotBlank() }?.let {
                listBox.addView(text("⚠ $it", 14f, Color.parseColor("#f59e0b")).apply { setPadding(dp(10), dp(8), dp(10), dp(8)) })
            }
            val entries = m.optJSONArray("entries") ?: JSONArray()
            if (entries.length() == 0 && !roots) listBox.addView(text("(empty folder)", 14f, Color.LTGRAY).apply { setPadding(dp(10), dp(10), dp(10), dp(10)) })
            for (i in 0 until entries.length()) {
                val e = entries.getJSONObject(i)
                val name = e.optString("name"); val epath = e.optString("path")
                val dir = e.optBoolean("dir"); val size = e.optLong("size")
                if (dir) listBox.addView(row("📁  $name", if (roots) epath else "", { browseTo(listBox, epath) }))
                else listBox.addView(row("📄  $name", fmtSize(size), { confirmDownload(name, epath, size) }))
            }
        }
        onLs = { m -> render(m) }
        listBox.addView(text("Loading…", 14f, Color.LTGRAY).apply { setPadding(dp(10), dp(10), dp(10), dp(10)) })
        send(JSONObject().put("t", "ls").put("path", ""))
        d.show()
    }

    private fun browseTo(listBox: LinearLayout, path: String) {
        listBox.removeAllViews()
        listBox.addView(text("Loading…", 14f, Color.LTGRAY).apply { setPadding(dp(10), dp(10), dp(10), dp(10)) })
        send(JSONObject().put("t", "ls").put("path", path))
    }

    private fun row(title: String, sub: String, onClick: () -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; isClickable = true
        background = GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(Color.parseColor("#1e293b")) }
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(dp(6), dp(3), dp(6), dp(3)) }
        layoutParams = lp; setPadding(dp(12), dp(11), dp(12), dp(11))
        addView(text(title, 15f, Color.WHITE))
        if (sub.isNotBlank()) addView(text(sub, 12f, Color.LTGRAY))
        setOnClickListener { onClick() }
    }

    private fun confirmDownload(name: String, path: String, size: Long) {
        dlg().setTitle("Download this file?").setMessage("$name\n${fmtSize(size)}\n\nIt will be saved to Download/SK Downloader on this phone.")
            .setPositiveButton("Download") { _, _ -> startDownload(name, path, size) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun startDownload(name: String, path: String, size: Long) {
        val prog = TextView(this).apply { setPadding(dp(20), dp(20), dp(20), dp(20)); textSize = 15f; setTextColor(Color.WHITE); text = "Downloading $name…\n0%" }
        val pd = dlg().setView(prog).setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> onDlDone = null; onDlProgress = null; dlBuf = null }.create()
        onDlProgress = { done, total ->
            val pct = if (total > 0) (done * 100 / total).toInt() else 0
            prog.text = "Downloading $name…\n$pct%  (${fmtSize(done)} / ${fmtSize(total)})"
        }
        onDlDone = { err, bytes, nm ->
            onDlDone = null; onDlProgress = null
            try { pd.dismiss() } catch (e: Exception) {}
            if (err != null || bytes == null) toast("Could not download: ${err ?: "unknown error"}")
            else net.execute {
                val ok = saveDownload(nm.ifBlank { name }, bytes)
                main.post { toast(if (ok) "✅ Saved to Download/SK Downloader: ${nm.ifBlank { name }}" else "Could not save the file on this phone") }
            }
        }
        pd.show()
        send(JSONObject().put("t", "get").put("path", path))
    }

    /** Save pulled bytes into this phone's Download/SK Downloader folder. */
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

    private fun gestureHelp() {
        dlg().setTitle("How to control").setMessage(
            "👆 Direct mode:\n• Tap = click\n• Double-tap = double-click\n• Long-press = right-click\n" +
                "• Drag with one finger = hold the mouse button and move (select, move windows)\n\n" +
                "🖱 Touchpad mode (ON by default):\n• Slide one finger on the picture = move the mouse\n" +
                "• Tap = click where the mouse is; double-tap = double-click\n• Press & hold = right-click (menu)\n" +
                "• ⬛ Buttons = show the pad + Left/Right buttons below; Left (hold) + slide = drag / select\n\n" +
                "• Two fingers up/down = scroll\n• Pinch = zoom in/out; with zoom, two fingers move the picture\n" +
                "• ⌨ Keyboard = type on the computer; Keys = Ctrl+C, Ctrl+V, arrows, Esc, Alt+Tab…\n• ☰ shows/hides the bar"
        ).setPositiveButton("OK", null).show()
    }

    private fun key(k: String, mods: List<String> = emptyList()) = send(JSONObject().put("t", "key").put("k", k).put("mods", JSONArray(mods)))
    private fun typeText(s: String) = send(JSONObject().put("t", "text").put("s", s))

    /** Draws the computer's screen; turns touches into mouse actions. */
    inner class ScreenView(ctx: Context) : View(ctx) {
        private var bmp: Bitmap? = null
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val m = Matrix()
        private var zoom = 1f
        private var panX = 0f
        private var panY = 0f
        private var dragging = false
        private var multi = false
        private var scaling = false
        private var lastMid = floatArrayOf(0f, 0f)
        private var scrollAcc = 0f
        private var lastMove = 0L

        // ---- touchpad mode: our own mouse position (0..1), moved by sliding a finger
        var padMode = false
        private var cx = 0.5
        private var cy = 0.5
        private var held = false // left button held (Left button or long-press drag)
        private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun nudge(dxPx: Float, dyPx: Float, force: Boolean = false) {
            val b = bmp ?: return
            val (s, _, _) = layout() ?: return
            val speed = 1.5f
            cx = (cx + dxPx * speed / (b.width * s)).coerceIn(0.0, 1.0)
            cy = (cy + dyPx * speed / (b.height * s)).coerceIn(0.0, 1.0)
            invalidate()
            val now = System.currentTimeMillis()
            if (force || now - lastMove > 12) { lastMove = now; atCursor("move") }
        }
        private fun atCursor(t: String, extra: JSONObject.() -> Unit = {}) =
            send(JSONObject().put("t", t).put("x", cx).put("y", cy).apply(extra))
        fun clickAtCursor(b: String, n: Int) = atCursor("tap") { put("b", b); put("n", n) }
        fun leftButton(down: Boolean) {
            if (down == held) return
            held = down; invalidate()
            if (down) performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            atCursor(if (down) "down" else "up") { put("b", "left") }
        }

        /** One-finger touchpad input; used by the picture (in touchpad mode) and by the pad below it. */
        inner class Pad(ctx: Context, private val host: View) {
            private var lx = 0f
            private var ly = 0f
            private var moving = false
            private var lpDrag = false
            private val slop = android.view.ViewConfiguration.get(ctx).scaledTouchSlop
            private var sx = 0f
            private var sy = 0f
            private val g = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent) = true
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean { clickAtCursor("left", 1); return true }
                override fun onDoubleTap(e: MotionEvent): Boolean { clickAtCursor("left", 2); return true }
                override fun onLongPress(e: MotionEvent) {
                    if (!moving && !held) {
                        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                        clickAtCursor("right", 1) // press & hold = right-click (menu)
                    }
                }
            })
            fun touch(e: MotionEvent): Boolean {
                g.onTouchEvent(e)
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { lx = e.x; ly = e.y; sx = e.x; sy = e.y; moving = false; lpDrag = false }
                    MotionEvent.ACTION_MOVE -> {
                        if (!moving && (abs(e.x - sx) > slop || abs(e.y - sy) > slop)) moving = true
                        if (moving || lpDrag) nudge(e.x - lx, e.y - ly)
                        lx = e.x; ly = e.y
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (moving) nudge(0f, 0f, force = true)
                        if (lpDrag) { lpDrag = false; leftButton(false) }
                        moving = false
                    }
                }
                return true
            }
        }
        private val pad = Pad(ctx, this)

        fun setFrame(b: Bitmap) {
            val old = bmp
            bmp = b
            invalidate()
            if (old != null && old !== b && (old.width != b.width || old.height != b.height)) resetZoom()
        }

        fun resetZoom() { zoom = 1f; panX = 0f; panY = 0f; invalidate() }

        private fun layout(): FloatArray? {
            val b = bmp ?: return null
            val fit = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
            val s = fit * zoom
            val maxX = maxOf(0f, (b.width * s - width) / 2)
            val maxY = maxOf(0f, (b.height * s - height) / 2)
            panX = panX.coerceIn(-maxX, maxX); panY = panY.coerceIn(-maxY, maxY)
            return floatArrayOf(s, (width - b.width * s) / 2 + panX, (height - b.height * s) / 2 + panY)
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.BLACK)
            val b = bmp ?: run {
                paint.color = Color.LTGRAY; paint.textSize = dp(16).toFloat(); paint.textAlign = Paint.Align.CENTER
                canvas.drawText("Waiting for the screen…", width / 2f, height / 2f, paint); return
            }
            val (s, x, y) = layout() ?: return
            m.reset(); m.postScale(s, s); m.postTranslate(x, y)
            canvas.drawBitmap(b, m, paint)
            if (padMode) { // our mouse pointer
                val px = x + (cx * b.width * s).toFloat()
                val py = y + (cy * b.height * s).toFloat()
                val r = dp(9).toFloat()
                cursorPaint.style = Paint.Style.FILL
                cursorPaint.color = if (held) Color.argb(200, 2, 132, 199) else Color.argb(90, 255, 255, 255)
                canvas.drawCircle(px, py, r, cursorPaint)
                cursorPaint.style = Paint.Style.STROKE; cursorPaint.strokeWidth = dp(2).toFloat()
                cursorPaint.color = Color.BLACK; canvas.drawCircle(px, py, r + dp(1), cursorPaint)
                cursorPaint.color = Color.WHITE; canvas.drawCircle(px, py, r, cursorPaint)
            }
        }

        /** Phone point -> 0..1 position on the computer screen, or null outside the picture. */
        private fun remote(px: Float, py: Float): Pair<Double, Double>? {
            val b = bmp ?: return null
            val (s, x, y) = layout() ?: return null
            val fx = (px - x) / (b.width * s)
            val fy = (py - y) / (b.height * s)
            if (fx < -0.02f || fx > 1.02f || fy < -0.02f || fy > 1.02f) return null
            return fx.coerceIn(0f, 1f).toDouble() to fy.coerceIn(0f, 1f).toDouble()
        }

        private fun mouse(t: String, px: Float, py: Float, extra: JSONObject.() -> Unit = {}) {
            val (fx, fy) = remote(px, py) ?: return
            send(JSONObject().put("t", t).put("x", fx).put("y", fy).apply(extra))
        }

        private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { mouse("tap", e.x, e.y) { put("n", 1) }; return true }
            override fun onDoubleTap(e: MotionEvent): Boolean { mouse("tap", e.x, e.y) { put("n", 2) }; return true }
            override fun onLongPress(e: MotionEvent) {
                if (multi || scaling) return
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                mouse("tap", e.x, e.y) { put("b", "right"); put("n", 1) }
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (multi || scaling || e2.pointerCount > 1) return false
                if (!dragging && e1 != null) { dragging = true; mouse("down", e1.x, e1.y) }
                val now = System.currentTimeMillis()
                if (now - lastMove > 14) { lastMove = now; mouse("move", e2.x, e2.y) }
                return true
            }
        })

        private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean { scaling = true; return true }
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val f = d.scaleFactor
                if (abs(f - 1f) < 0.005f) return true
                val old = zoom
                zoom = (zoom * f).coerceIn(1f, 6f)
                // keep the point between the fingers in place
                val k = zoom / old
                panX = (panX - (d.focusX - width / 2f)) * k + (d.focusX - width / 2f)
                panY = (panY - (d.focusY - height / 2f)) * k + (d.focusY - height / 2f)
                invalidate(); return true
            }
            override fun onScaleEnd(d: ScaleGestureDetector) { scaling = false }
        })

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) { multi = false; scrollAcc = 0f }
            if (e.pointerCount > 1) {
                if (!multi) {
                    multi = true
                    if (dragging) { mouse("up", e.getX(0), e.getY(0)); dragging = false }
                    lastMid = floatArrayOf((e.getX(0) + e.getX(1)) / 2, (e.getY(0) + e.getY(1)) / 2)
                }
                scaler.onTouchEvent(e)
                if (e.actionMasked == MotionEvent.ACTION_MOVE) {
                    val mx = (e.getX(0) + e.getX(1)) / 2
                    val my = (e.getY(0) + e.getY(1)) / 2
                    val dx = mx - lastMid[0]
                    val dy = my - lastMid[1]
                    lastMid = floatArrayOf(mx, my)
                    if (zoom > 1.05f) { panX += dx; panY += dy; invalidate() }
                    else if (!scaling || abs(dy) > abs(dx)) {
                        scrollAcc += dy
                        val step = dp(40).toFloat()
                        val notches = (scrollAcc / step).toInt()
                        if (notches != 0) {
                            scrollAcc -= notches * step
                            mouse("wheel", mx, my) { put("d", notches) }
                        }
                    }
                }
                return true
            }
            scaler.onTouchEvent(e)
            if (padMode) return pad.touch(e)
            gestures.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (dragging) { mouse("up", e.x, e.y); dragging = false }
            }
            return true
        }
    }

    /** Empty touch area below the picture that works like a laptop touchpad. */
    inner class PadArea(ctx: Context) : View(ctx) {
        private var padInput: ScreenView.Pad? = null
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        override fun onDraw(canvas: Canvas) {
            p.style = Paint.Style.FILL; p.color = Color.parseColor("#1e293b")
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), dp(12).toFloat(), dp(12).toFloat(), p)
            p.color = Color.parseColor("#64748b"); p.textSize = dp(13).toFloat()
            canvas.drawText("🖱 Touchpad — slide to move, tap to click", width / 2f, height / 2f + dp(5), p)
        }
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val s = if (::screen.isInitialized) screen else return false
            val h = padInput ?: s.Pad(context, this).also { padInput = it }
            return h.touch(e)
        }
    }

    // =============================================================== small helpers
    private fun dlg() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)

    private fun ask(title: String, value: String, password: Boolean, hint: String = "", onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            setSingleLine(); setText(value); this.hint = hint
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val box = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input) }
        dlg().setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> onOk(input.text.toString()) }
            .setNegativeButton("Cancel", null).show()
        input.requestFocus()
    }

    private fun showBusy(msg: String) {
        busy?.dismiss()
        busy = dlg().setMessage(msg).setCancelable(false).setNegativeButton("Cancel") { _, _ ->
            net.shutdownNow(); recreate()
        }.show()
    }

    private fun hideBusy() { busy?.dismiss(); busy = null }

    private fun error(msg: String?) = dlg().setTitle("Remote").setMessage(msg ?: "Something went wrong").setPositiveButton("OK", null).show()

    private fun text(s: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun card(title: String, sub: String, onClick: () -> Unit, onLong: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply { setColor(Color.parseColor("#1e293b")); cornerRadius = dp(14).toFloat() }
        addView(text(title, 17f, bold = true))
        addView(text(sub, 13f, Color.GRAY))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
        isClickable = true
        setOnClickListener { onClick() }
        setOnLongClickListener { onLong(); true }
    }

    private fun bigButton(label: String, color: Int = Color.parseColor("#0284c7"), onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 16f; setTextColor(Color.WHITE)
        background = GradientDrawable().apply { setColor(color); cornerRadius = dp(12).toFloat() }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(52))
        setOnClickListener { onClick() }
    }

    private fun chip(label: String, onClick: (View) -> Unit) = Button(this).apply {
        text = label; textSize = 13f; isAllCaps = false; setTextColor(Color.WHITE)
        background = GradientDrawable().apply { setColor(Color.argb(140, 255, 255, 255)); cornerRadius = dp(16).toFloat() }
        minHeight = dp(34); minimumHeight = dp(34); minWidth = 0; minimumWidth = 0
        setPadding(dp(12), 0, dp(12), 0)
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, dp(34)).apply { marginEnd = dp(6) }
        setOnClickListener { onClick(it) }
    }

    private fun applyInsets(v: View) {
        v.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                view.setPadding(b.left, if (viewing) 0 else b.top, b.right, if (viewing) b.bottom.coerceAtLeast(0) else b.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(insets.systemWindowInsetLeft, if (viewing) 0 else insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
    }

    private fun hideSystemBars() = try {
        window.decorView // makes sure the window's view exists first
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars()); it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    } catch (e: Exception) { }

    private fun showSystemBars() = try {
        window.decorView
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.show(WindowInsets.Type.systemBars())
        else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = 0
        }
    } catch (e: Exception) { }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            // While controlling: Back must NOT drop the connection. On a phone it sends Back to the
            // remote phone (navigate it); on a computer it just hides the app, call stays connected.
            // Disconnect only from the ✕ button in the top bar.
            viewing && viewerPhoneHost -> key("back")
            viewing -> moveTaskToBack(true)
            else -> finish()
        }
    }

    override fun onDestroy() {
        viewing = false
        soundThread = null
        conn?.close(); conn = null
        net.shutdownNow(); sender.shutdown()
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        private const val SENTINEL = "  "
        private const val REQ_PROJECTION = 7801
        private val KEYS: List<Triple<String, String, List<String>>> = listOf(
            Triple("Esc", "esc", emptyList()), Triple("Tab", "tab", emptyList()), Triple("Enter", "enter", emptyList()),
            Triple("⌫", "backspace", emptyList()), Triple("Del", "delete", emptyList()),
            Triple("←", "left", emptyList()), Triple("↑", "up", emptyList()), Triple("↓", "down", emptyList()), Triple("→", "right", emptyList()),
            Triple("Ctrl+C", "c", listOf("ctrl")), Triple("Ctrl+V", "v", listOf("ctrl")), Triple("Ctrl+X", "x", listOf("ctrl")),
            Triple("Ctrl+Z", "z", listOf("ctrl")), Triple("Ctrl+A", "a", listOf("ctrl")), Triple("Ctrl+S", "s", listOf("ctrl")),
            Triple("Alt+Tab", "tab", listOf("alt")), Triple("Win", "win", emptyList()), Triple("Win+D", "d", listOf("win")),
            Triple("Alt+F4", "f4", listOf("alt")), Triple("F5", "f5", emptyList()),
            Triple("Home", "home", emptyList()), Triple("End", "end", emptyList()), Triple("PgUp", "pgup", emptyList()), Triple("PgDn", "pgdn", emptyList()),
            Triple("🔊+", "volup", emptyList()), Triple("🔊−", "voldown", emptyList()), Triple("🔇", "mute", emptyList()), Triple("⏯", "playpause", emptyList()),
        )
    }
}
