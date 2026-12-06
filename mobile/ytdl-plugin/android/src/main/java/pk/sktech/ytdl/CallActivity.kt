package pk.sktech.ytdl

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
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
import java.util.concurrent.Executors

/**
 * 📞 SK Call — call your own other phones (office, home, …) by voice, and message them.
 * Everything is end-to-end encrypted over the SK relay, so it works from anywhere (no VPN needed on
 * most networks) and nobody in the middle can hear or read it. Video call is added in an update.
 */
class CallActivity : Activity(), CallUi {
    private val client by lazy { RemoteClient(this) }
    private val mgr by lazy { CallManager.get(this) }
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("sk_remote_host", Context.MODE_PRIVATE) }

    private var chatBox: LinearLayout? = null
    private var statusView: TextView? = null
    private var remoteVideo: ImageView? = null
    private var localVideo: ImageView? = null
    private var busy: AlertDialog? = null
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
        mgr.ui = this
        val incoming = intent?.getBooleanExtra("incoming", false) == true
        if (incoming && mgr.inCall) ringScreen(mgr.peerName) else if (mgr.inCall) callScreen() else listScreen()
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra("incoming", false) == true && mgr.inCall) ringScreen(mgr.peerName)
    }

    override fun onResume() { super.onResume(); mgr.ui = this }
    override fun onDestroy() { if (mgr.ui === this) mgr.ui = null; super.onDestroy() }

    // ============================================================== contacts
    private fun listScreen() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0b1220")); setPadding(dp(16), dp(16), dp(16), dp(16)) }
        root.addView(tv("📞 SK Call", 22f, bold = true))
        root.addView(tv("Apne doosre phones ko call karein — voice aur message. End-to-end encrypted, kahin se bhi.", 13f, Color.LTGRAY).apply { setPadding(0, dp(4), 0, dp(10)) })

        val sw = Switch(this).apply {
            text = "  Available for calls (is phone par call aa sakein)"; setTextColor(Color.WHITE); textSize = 15f
            isChecked = CallService.isOnline(this@CallActivity)
            setOnCheckedChangeListener { _, on ->
                if (on) { if (ensureMicPermission()) { ensurePassword(); CallService.goOnline(this@CallActivity); toast("Ab doosre phone aapko call kar sakte hain") } else isChecked = false }
                else { CallService.goOffline(this@CallActivity); toast("Calls band") }
            }
        }
        root.addView(sw, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })

        root.addView(tv("Mere phones", 16f, bold = true).apply { setPadding(0, dp(14), 0, dp(6)) })
        val computers = client.computers()
        if (computers.isEmpty()) {
            root.addView(tv("Abhi koi phone add nahi.\n\nDoosre phone ko pehle 🖥 Remote tab se add/pair karein (SK ID + password). Wahi phone yahan call ke liye bhi aa jayega.", 14f, Color.LTGRAY).apply { setPadding(0, dp(8), 0, dp(8)) })
        }
        for (c in computers) {
            root.addView(card("📱  ${c.name}", "SK ID " + RemoteClient.prettyId(RemoteClient.skId(c.id))) { contactMenu(c) })
        }
        val sv = ScrollView(this).apply { addView(root) }
        setContentView(sv)
    }

    private fun contactMenu(c: RemoteClient.Computer) {
        dlg().setTitle(c.name)
            .setItems(arrayOf("📞  Voice call", "🎥  Video call", "💬  Message")) { _, i ->
                when (i) {
                    0 -> { pendingVideo = false; startCall(c) }
                    1 -> { pendingVideo = true; startCall(c) }
                    2 -> { pendingVideo = false; startCall(c) }   // chat opens inside the call screen
                }
            }.setNegativeButton("Cancel", null).show()
    }

    // ============================================================== dialling
    private fun startCall(c: RemoteClient.Computer) {
        if (!ensureMicPermission()) return
        if (mgr.inCall) { toast("Pehle se ek call chal rahi hai"); return }
        showBusy("Calling ${c.name}…")
        net.execute {
            val local = RemoteClient.onLocalNetwork()
            val hosts: List<String?> = (if (local) c.addrs.take(3) else emptyList()) + listOf(null)
            var last: String? = null
            for (h in hosts) {
                try {
                    if (h == null) main.post { showBusy("Calling ${c.name} through the internet…") }
                    val (conn, _) = if (h == null) client.connectRelay(RemoteClient.skIdCall(c.id), null, c.pub, intent = "call") { }
                        else client.connect(h, RemoteClient.CALL_PORT, null, c.pub, connectMs = 2500, intent = "call") { }
                    main.post { hideBusy(); mgr.ui = this; mgr.startOutgoing(this, wireOf(conn), c.name); callScreen() }
                    return@execute
                } catch (e: RemoteClient.RemoteError) {
                    last = e.message
                    if (e.code == "key") break
                    if (e.code == "password") {
                        main.post { hideBusy(); toast("${c.name} ko call ke liye pehli baar pair karna hai — Remote tab se pair karein") }
                        return@execute
                    }
                } catch (e: Throwable) { last = e.message ?: e.javaClass.simpleName }
            }
            main.post {
                hideBusy()
                dlg().setTitle("Call na ho saki").setMessage(last ?: "Woh phone call ke liye online nahi.\n\nUs phone par SK Call → “Available for calls” on karein.")
                    .setPositiveButton("Dobara") { _, _ -> startCall(c) }.setNegativeButton("Band karein", null).show()
            }
        }
    }

    // ============================================================== incoming ring
    private fun ringScreen(peer: String) {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(Color.parseColor("#0b1220")); setPadding(dp(24), dp(24), dp(24), dp(24)) }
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
    private fun callScreen() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0b1220")); setPadding(dp(16), dp(16), dp(16), dp(16)) }
        root.addView(tv(mgr.peerName.ifBlank { "Call" }, 24f, bold = true))
        statusView = tv(if (mgr.isIncoming) "Connecting…" else "Ringing…", 14f, Color.LTGRAY).apply { setPadding(0, dp(4), 0, dp(10)) }
        root.addView(statusView)

        // video area (shown only when a camera is on)
        val videoWrap = FrameLayout(this)
        val rv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK); visibility = View.GONE }
        val lv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.parseColor("#111827")); visibility = View.GONE }
        remoteVideo = rv; localVideo = lv
        videoWrap.addView(rv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        videoWrap.addView(lv, FrameLayout.LayoutParams(dp(96), dp(128)).apply { gravity = Gravity.BOTTOM or Gravity.END; setMargins(0, 0, dp(10), dp(10)) })
        root.addView(videoWrap, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1.4f))

        // chat
        val chat = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chatBox = chat
        val chatScroll = ScrollView(this).apply { addView(chat) }
        root.addView(chatScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val input = EditText(this).apply {
            hint = "Message…"; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT; background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.parseColor("#1e293b")) }
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        // quick emojis
        val emojiRow = LinearLayout(this)
        for (e in listOf("❤️","😂","👍","🥰","😘","😍","🙏","😢","😮","🎉","🔥","👌","😎","💯","🤝","😅")) {
            emojiRow.addView(TextView(this).apply {
                text = e; textSize = 22f; setPadding(dp(6), dp(2), dp(6), dp(2))
                setOnClickListener { input.append(e) }
            })
        }
        root.addView(HorizontalScrollView(this).apply { addView(emojiRow) })

        val inputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        inputRow.addView(chip("📎") { pickAttachment() })
        inputRow.addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        inputRow.addView(chip("Send") {
            val t = input.text.toString().trim()
            if (t.isNotEmpty()) { mgr.sendChat(t); addChat("Main: $t"); input.setText("") }
        })
        root.addView(inputRow)

        // controls
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(12), 0, 0) }
        var muted = false; var speaker = false
        val muteBtn = chip("🎤 Mute") { }
        muteBtn.setOnClickListener { muted = !muted; mgr.setMicMuted(muted); (muteBtn as Button).text = if (muted) "🔇 Unmute" else "🎤 Mute" }
        val spkBtn = chip("🔈 Speaker") { }
        spkBtn.setOnClickListener { speaker = !speaker; mgr.setSpeaker(this, speaker); (spkBtn as Button).text = if (speaker) "🔊 Speaker: On" else "🔈 Speaker" }
        val vidBtn = chip("🎥 Video") { }
        vidBtn.setOnClickListener {
            if (mgr.videoOn) { mgr.stopVideo(); localVideo?.visibility = View.GONE; (vidBtn as Button).text = "🎥 Video" }
            else if (ensureCamPermission()) { mgr.startVideo(this, front = true); (vidBtn as Button).text = "🎥 Video: On" }
        }
        val swBtn = chip("🔄 Flip") { mgr.switchCamera() }
        controls.addView(muteBtn); controls.addView(spkBtn); controls.addView(vidBtn); controls.addView(swBtn)
        controls.addView(bigBtn("☎ Hang up", "#dc2626") { mgr.hangup(null); finish() },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(10) })
        root.addView(controls)
        setContentView(root)
        if (mgr.inCall && !mgr.isIncoming) { /* waiting for accept */ }
    }

    private fun addChat(line: String) {
        val box = chatBox ?: return
        box.addView(tv(line, 15f).apply { setPadding(dp(4), dp(4), dp(4), dp(4)) })
    }

    // ============================================================== CallUi
    override fun onRinging(peer: String, incoming: Boolean) { main.post { statusView?.text = if (incoming) "Incoming…" else "Ringing $peer…" } }
    override fun onConnected() { main.post {
        startedAt = System.currentTimeMillis(); main.post(timer); toast("Connected")
        if (pendingVideo) { pendingVideo = false; if (ensureCamPermission()) mgr.startVideo(this, front = true) }
    } }
    override fun onEnded(reason: String?) { main.post { reason?.let { toast(it) }; finish() } }
    override fun onChat(text: String) { main.post { addChat("${mgr.peerName}: $text") } }
    override fun onPeerMedia(mic: Boolean, cam: Boolean) { main.post {
        statusView?.text = if (!mic) "${mgr.peerName} is muted" else "In call"
        if (!cam) remoteVideo?.visibility = View.GONE
    } }
    override fun onVideoFrame(jpeg: ByteArray) { main.post {
        val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@post
        remoteVideo?.apply { setImageBitmap(b); visibility = View.VISIBLE }
    } }
    override fun onLocalVideoFrame(jpeg: ByteArray) { main.post {
        val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@post
        localVideo?.apply { setImageBitmap(b); visibility = View.VISIBLE }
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
    private fun pickAttachment() {
        try {
            startActivityForResult(android.content.Intent(android.content.Intent.ACTION_GET_CONTENT)
                .addCategory(android.content.Intent.CATEGORY_OPENABLE).setType("*/*"), 70)
        } catch (e: Exception) { toast("File picker nahi khula") }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 70 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        net.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@execute
                if (bytes.size > 64 * 1024 * 1024) { main.post { toast("File bohot bari (64 MB tak)") }; return@execute }
                val name = queryName(uri)
                val type = contentResolver.getType(uri) ?: ""
                val photo = type.startsWith("image/")
                main.post {
                    mgr.sendFile(name, photo, bytes)
                    addChat("Main ne bheja: 📎 $name")
                    if (photo) BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { addChatImage(it) }
                }
            } catch (e: Exception) { main.post { toast("File bhej nahi saka") } }
        }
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
        box.addView(ImageView(this).apply {
            setImageBitmap(b); adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(dp(180), WRAP_CONTENT).apply { topMargin = dp(4); bottomMargin = dp(6) }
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

    private fun fmtDur(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()
    private fun dlg() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
    private fun showBusy(msg: String) { hideBusy(); busy = dlg().setMessage(msg).setCancelable(false).show() }
    private fun hideBusy() { try { busy?.dismiss() } catch (e: Exception) {}; busy = null }

    private fun tv(s: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun chip(label: String, onClick: (View) -> Unit) = Button(this).apply {
        text = label; textSize = 14f; setTextColor(Color.WHITE); isAllCaps = false
        background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.parseColor("#334155")) }
        setPadding(dp(14), dp(8), dp(14), dp(8)); setOnClickListener(onClick)
        (layoutParams as? LinearLayout.LayoutParams)?.marginEnd = dp(8)
    }

    private fun bigBtn(label: String, color: String, onClick: (View) -> Unit) = Button(this).apply {
        text = label; textSize = 17f; setTextColor(Color.WHITE); isAllCaps = false
        background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Color.parseColor(color)) }
        setPadding(dp(18), dp(14), dp(18), dp(14)); setOnClickListener(onClick)
    }

    private fun card(title: String, sub: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; isClickable = true
        background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.parseColor("#1e293b")) }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
        setPadding(dp(16), dp(14), dp(16), dp(14))
        addView(tv(title, 17f)); addView(tv(sub, 12f, Color.LTGRAY))
        setOnClickListener { onClick() }
    }

    private fun ask(title: String, password: Boolean, hint: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            this.hint = hint
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
        }
        dlg().setTitle(title).setView(input).setPositiveButton("OK") { _, _ -> onOk(input.text.toString()) }.setNegativeButton("Cancel", null).show()
    }
}
