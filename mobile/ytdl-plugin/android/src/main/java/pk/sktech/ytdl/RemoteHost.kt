package pk.sktech.ytdl

import android.content.Context
import android.os.Build
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.nio.ByteBuffer

/**
 * Host side of SK Remote on the phone: lets your own OTHER phone see and control this one.
 * Same wire protocol and end-to-end encryption as the computer host (windows/remote.py): the relay
 * only ever sees encrypted bytes. Screen frames come from RemoteHostService; taps/typing go through
 * RemoteInputService (which the user turns on once in Accessibility settings).
 *
 * A viewer must know this phone's remote password the first time (then it is remembered). The phone
 * must be unlocked to be controlled — Android blocks all input on the lock screen.
 */
class RemoteHost(
    private val ctx: Context,
    private val svc: RemoteHostService?,
    private val port: Int = RemoteClient.PORT,
    private val callMode: Boolean = false,   // true = voice/video calls instead of screen control
    private val discover: Boolean = true,
) {
    private val client = RemoteClient(ctx)
    private val prefs = ctx.getSharedPreferences("sk_remote_host", Context.MODE_PRIVATE)
    // In call mode the room is the logged-in person's chosen SK ID (handle); this lets any of their
    // own phones host it (the key below is derived from the account, so they all match at the relay).
    private fun room() = if (callMode) (prefs.getString("call_room", null) ?: RemoteClient.skIdCall(hex(deviceId))) else skId()
    private val identity: KeyPair get() = client.identity
    private val deviceId: ByteArray get() = client.deviceId
    private val name = (Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + Build.MODEL).take(60)

    @Volatile private var running = false
    @Volatile private var reconnectFast = false
    private var server: ServerSocket? = null
    private var relayWs: WebSocket? = null
    private val sessions = ConcurrentHashMap.newKeySet<Session>()
    private var fails = 0
    private var lockedUntil = 0L

    fun sessionCount() = sessions.size

    fun skId() = RemoteClient.skId(hex(deviceId))

    // ---------- password / paired viewers (this phone's own settings) ----------
    fun hasPassword() = prefs.contains("pw")
    fun setPassword(pw: String) { prefs.edit().putString("pw", sha("skpw:$pw")).apply() }
    private fun checkPassword(pw: String) = hasPassword() && prefs.getString("pw", "") == sha("skpw:$pw")
    private fun paired(pubHex: String) = (prefs.getStringSet("paired", emptySet()) ?: emptySet()).contains(pubHex)
    private fun addPaired(pubHex: String) {
        val s = HashSet(prefs.getStringSet("paired", emptySet()) ?: emptySet()); s.add(pubHex)
        prefs.edit().putStringSet("paired", s).apply()
    }
    private fun relayKey(): String {
        if (callMode) prefs.getString("call_key", null)?.let { return it }
        return deviceRelayKey()
    }
    private fun deviceRelayKey(): String = prefs.getString("relay_key", null) ?: run {
        val k = hex(java.security.SecureRandom().generateSeed(32)); prefs.edit().putString("relay_key", k).apply(); k
    }

    // ---------- start / stop ----------
    fun start() {
        if (running) return
        running = true
        Thread { acceptLoop() }.start()
        if (discover) Thread { discoveryLoop() }.start()
        Thread { relayLoop() }.start()
    }

    fun stop() {
        running = false
        try { server?.close() } catch (e: Exception) {}
        try { relayWs?.close(1000, null) } catch (e: Exception) {}
        sessions.toList().forEach { it.close() }
        sessions.clear()
    }

    /** Network just came back (Wi-Fi⇄mobile switch, or waking from Doze): the presence WebSocket is
     *  very likely half-dead but okhttp won't notice for ~20s (its ping interval), and during that
     *  window an incoming call silently misses this phone. So tear the socket down now and let
     *  relayLoop reconnect immediately (no back-off), restoring presence within the relay's ring window.
     *  Safe + cheap to call on every connectivity change. */
    fun reconnectNow() {
        if (!running) return
        reconnectFast = true
        try { relayWs?.close(1000, "net-changed") } catch (e: Exception) {}
    }

    // ---------- same Wi-Fi: TCP ----------
    private fun acceptLoop() {
        try {
            val s = ServerSocket(port); server = s
            while (running) {
                val sock = try { s.accept() } catch (e: Exception) { if (running) continue else break }
                Thread { serve(TcpHostLink(sock)) }.start()
            }
        } catch (e: Exception) { }
    }

    private fun discoveryLoop() {
        try {
            DatagramSocket(RemoteClient.DISCOVERY_PORT).use { s ->
                s.soTimeout = 1000
                val reply = MAGIC + "!".toByteArray() +
                    JSONObject().put("id", hex(deviceId)).put("name", name).put("port", port).toString().toByteArray(Charsets.UTF_8)
                val buf = ByteArray(64)
                while (running) {
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (e: Exception) { continue }
                    val d = p.data.copyOf(p.length)
                    if (d.size >= 5 && d.copyOf(4).contentEquals(MAGIC) && d[4] == '?'.code.toByte()) {
                        try { s.send(DatagramPacket(reply, reply.size, p.address, p.port)) } catch (e: Exception) {}
                    }
                }
            }
        } catch (e: Exception) { }
    }

    // ---------- from anywhere: SK relay ----------
    private fun relayLoop() {
        while (running) {
            val latch = CountDownLatch(1)
            val ws = http.newWebSocket(Request.Builder().url("${RemoteClient.RELAY_URL}/h/${room()}?k=${relayKey()}").build(),
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text.startsWith("{")) try {
                            val d = JSONObject(text)
                            if (d.optString("t") == "open") {
                                val ch = d.optString("ch")
                                if (ch.matches(Regex("[0-9a-f]{16}"))) Thread { takeRelay(ch) }.start()
                            }
                        } catch (e: Exception) {}
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { latch.countDown() }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { latch.countDown() }
                })
            relayWs = ws
            try { latch.await() } catch (e: InterruptedException) { break }
            relayWs = null
            // Reconnect quickly so a dropped presence socket (network blip / phone waking) comes back fast
            // and a caller ringing right now still reaches this phone within the relay's ring window.
            // If the drop was because the network just changed (reconnectNow), skip the back-off entirely.
            if (running) {
                if (reconnectFast) { reconnectFast = false }
                else try { Thread.sleep(1200) } catch (e: InterruptedException) { break }
            }
        }
    }

    private fun takeRelay(ch: String) {
        try {
            val link = WsHostLink("${RemoteClient.RELAY_URL}/a/${room()}/$ch?k=${relayKey()}")
            serve(link)
        } catch (e: Exception) { }
    }

    // ---------- one connection ----------
    private fun serve(link: HostLink) {
        var session: Session? = null
        try {
            link.timeout = 20000
            val input = DataInputStream(link.input)
            val output = DataOutputStream(link.output)
            val viewerHello = readFrame(input, 400)
            if (viewerHello.size < 151 || !viewerHello.copyOf(4).contentEquals(MAGIC)) return
            val vStatic = viewerHello.copyOfRange(4, 69)
            val vEph = viewerHello.copyOfRange(69, 134)
            val n = viewerHello[150].toInt() and 0xff
            val vName = String(viewerHello, 151, minOf(n, viewerHello.size - 151), Charsets.UTF_8)

            val eph = genKey()
            val nb = name.toByteArray(Charsets.UTF_8).let { it.copyOf(minOf(it.size, 60)) }
            val hostHello = MAGIC + encode(identity.public) + encode(eph.public) + deviceId + byteArrayOf(nb.size.toByte()) + nb
            output.writeInt(hostHello.size); output.write(hostHello); output.flush()

            val params = (identity.public as ECPublicKey).params
            val ve = decode(vEph, params)
            val vs = decode(vStatic, params)
            val ikm = dh(eph.private, ve) + dh(eph.private, vs) + dh(identity.private, ve)
            val okm = hkdf(MessageDigest.getInstance("SHA-256").digest(viewerHello + hostHello), ikm, INFO, 68)
            // viewer sends with okm[0:32] and receives with okm[32:64]; host is the mirror
            val ch = HostChannel(link, okm.copyOfRange(32, 64), okm.copyOfRange(0, 32))

            val hello = ch.recvJson()
            if (hello.optString("t") != "hello") return
            val wantsCall = hello.optString("intent") == "call"
            if (wantsCall && (svc != null)) { ch.sendJson(JSONObject().put("t", "err").put("msg", "This phone is not available for calls.")); return }
            if (!wantsCall && svc == null) { ch.sendJson(JSONObject().put("t", "err").put("msg", "This phone is set up for calls, not screen control.")); return }
            val enabledKey = if (callMode) "call_online" else "enabled"
            if (!prefs.getBoolean(enabledKey, false)) { ch.sendJson(JSONObject().put("t", "err").put("msg", if (callMode) "Calls are turned off on this phone." else "Remote is turned off on this phone.")); return }
            // Screen control is pair-/password-gated. SK Call is NOT: a caller only needs to be in
            // your contacts (they pin your published public key, so they reach the real you), and you
            // still Accept or Decline every incoming call on screen. No private password to share.
            if (!callMode) {
                val pubHex = hex(vStatic)
                if (!paired(pubHex)) {
                    if (!hasPassword()) { ch.sendJson(JSONObject().put("t", "err").put("msg", "Set a remote password on this phone first (Remote → Let another phone control this one → Set password).")); return }
                    if (System.currentTimeMillis() < lockedUntil) { ch.sendJson(JSONObject().put("t", "err").put("msg", "Too many wrong passwords. Try again later.")); return }
                    val pw = hello.optString("pw")
                    if (!checkPassword(pw)) {
                        fails++; if (fails >= 5) { fails = 0; lockedUntil = System.currentTimeMillis() + 300_000 }
                        ch.sendJson(JSONObject().put("t", "err").put("msg", "Wrong password.").put("code", "password")); return
                    }
                    fails = 0
                    addPaired(pubHex)
                }
            }
            link.timeout = 0
            ch.sendJson(JSONObject().put("t", "ok").put("name", name).put("id", hex(deviceId))
                .put("addrs", JSONArray(client.myAddresses().map { it.second })).put("monitors", 1).put("kind", "phone"))

            if (hello.optString("intent") == "call") {
                // A voice/video call, not screen control — hand the encrypted channel to the call layer.
                // Pass the caller's SK ID (handle) so the callee shows the saved contact name (caller ID).
                CallManager.get(ctx).onIncoming(ctx, ch, vName, hex(vStatic), hello.optString("from"))
                return
            }

            session = Session(ch, vName).also { sessions.add(it) }
            svc?.updateNotification(sessions.size)
            Thread { screenLoop(session!!) }.start()
            inputLoop(session!!)
        } catch (e: Exception) {
            // a dropped viewer must never crash the host
        } finally {
            session?.let { sessions.remove(it); it.close(); svc?.updateNotification(sessions.size) }
            try { link.close() } catch (e: Exception) {}
        }
    }

    // ---------- screen ----------
    private fun screenLoop(s: Session) {
        var lastSeq = -1L
        try {
            while (s.alive && running) {
                // wait for a free slot (keeps up to `window` frames travelling at once)
                if (!s.slots.tryAcquire(5, TimeUnit.SECONDS)) continue
                if (!s.alive) break
                val sv = svc ?: break
                val seq = sv.frameSeq.get()
                if (seq == lastSeq) { s.slots.release(); Thread.sleep(22); continue }   // poll faster → motion resumes quicker
                val jpeg = sv.encode(s.maxWidth, s.quality)
                if (jpeg == null) { s.slots.release(); Thread.sleep(50); continue }
                lastSeq = seq
                s.ch.send(RemoteClient.T_JPEG, jpeg)
            }
        } catch (e: Exception) { s.close() }
    }

    // ---------- control + files ----------
    private fun inputLoop(s: Session) {
        fun inp() = RemoteInputService.instance
        while (s.alive && running) {
            val m = try { s.ch.recvJson() } catch (e: Exception) { break }
            when (m.optString("t")) {
                "ack" -> if (s.slots.availablePermits() < s.window) s.slots.release()
                "bye" -> break
                "view" -> { s.maxWidth = m.optInt("w", s.maxWidth).coerceIn(320, 2560); s.quality = m.optInt("q", s.quality).coerceIn(20, 95) }
                "audio" -> {
                    val on = m.optBoolean("on", true)
                    if (on) {
                        if (s.audioListener != null) { /* already on */ }
                        else {
                            val sv = svc
                            val hdr = java.nio.ByteBuffer.allocate(5)
                                .putInt(sv?.audioRate ?: 44100).put((sv?.audioChannels ?: 2).toByte()).array()
                            val l: (ByteArray) -> Unit = { pcm ->
                                try { if (s.alive) s.ch.send(RemoteClient.T_AUDIO, hdr + pcm) } catch (e: Exception) {}
                            }
                            val ok = sv?.addAudioListener(l) == true
                            if (ok) s.audioListener = l
                            else s.ch.sendJson(JSONObject().put("t", "info").put("msg", "Is phone ki awaaz capture nahi ho sakti (Android 10+ aur screen-share ON chahiye)."))
                        }
                    } else {
                        s.audioListener?.let { svc?.removeAudioListener(it) }; s.audioListener = null
                    }
                }
                "tap" -> {
                    val fx = m.optDouble("x", 0.0); val fy = m.optDouble("y", 0.0)
                    when {
                        m.optString("b") == "right" -> inp()?.longPress(fx, fy)
                        m.optInt("n", 1) >= 2 -> inp()?.tap(fx, fy, doubleTap = true)
                        else -> inp()?.tap(fx, fy)
                    }
                }
                "down" -> { s.dx = m.optDouble("x", 0.0); s.dy = m.optDouble("y", 0.0); s.downAt = System.currentTimeMillis() }
                "move" -> { s.mx = m.optDouble("x", s.dx); s.my = m.optDouble("y", s.dy) }
                "up" -> {
                    val ex = m.optDouble("x", s.mx); val ey = m.optDouble("y", s.my)
                    val far = Math.hypot(ex - s.dx, ey - s.dy) > 0.01
                    if (far) inp()?.swipe(s.dx, s.dy, ex, ey, (System.currentTimeMillis() - s.downAt).coerceIn(60, 1500))
                }
                "wheel" -> {
                    val d = m.optInt("d", 0)
                    val from = 0.5 + if (d > 0) -0.18 else 0.18
                    inp()?.swipe(0.5, from, 0.5, from + if (d > 0) 0.36 else -0.36, 160)
                }
                "key" -> when (m.optString("k")) {
                    "back" -> inp()?.back(); "home" -> inp()?.home(); "recents" -> inp()?.recents()
                    "notifications" -> inp()?.notifications(); "backspace" -> inp()?.backspace()
                }
                "text" -> inp()?.typeText(m.optString("s").take(2000))
                "ls" -> s.ch.sendJson(listDir(m.optString("path")))
                "get" -> sendFile(s, m.optString("path"))
            }
        }
    }

    // ---------- files (works even while the phone is locked — the app reads them itself) ----------
    private fun storageRoot() = Environment.getExternalStorageDirectory()

    private fun inStorage(f: File): Boolean = try {
        f.canonicalPath.startsWith(storageRoot().canonicalPath)
    } catch (e: Exception) { false }

    private fun listDir(path: String): JSONObject {
        val out = JSONObject().put("t", "ls")
        val entries = JSONArray()
        try {
            if (path.isBlank()) { // shortcuts
                for ((label, dir) in shortcuts()) if (dir.isDirectory)
                    entries.put(JSONObject().put("name", label).put("path", dir.absolutePath).put("dir", true).put("size", 0))
                return out.put("path", "").put("up", "").put("entries", entries).put("roots", true)
            }
            val f = File(path)
            if (!inStorage(f) || !f.isDirectory) return out.put("path", path).put("entries", entries).put("error", "Not available")
            (f.listFiles() ?: arrayOf()).sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })).forEach {
                if (!it.name.startsWith(".")) entries.put(JSONObject().put("name", it.name).put("path", it.absolutePath)
                    .put("dir", it.isDirectory).put("size", if (it.isFile) it.length() else 0))
            }
            val up = if (f.canonicalPath == storageRoot().canonicalPath) "" else (f.parentFile?.absolutePath ?: "")
            out.put("path", path).put("up", up).put("entries", entries)
        } catch (e: Exception) { out.put("error", e.message ?: "error") }
        return out
    }

    private fun shortcuts(): List<Pair<String, File>> {
        val r = storageRoot()
        fun d(type: String) = Environment.getExternalStoragePublicDirectory(type)
        return listOf(
            "📷 Camera (DCIM)" to d(Environment.DIRECTORY_DCIM),
            "🖼 Pictures" to d(Environment.DIRECTORY_PICTURES),
            "⬇ Download" to d(Environment.DIRECTORY_DOWNLOADS),
            "🎬 Movies" to d(Environment.DIRECTORY_MOVIES),
            "🎵 Music" to d(Environment.DIRECTORY_MUSIC),
            "📄 Documents" to d(Environment.DIRECTORY_DOCUMENTS),
            "📁 All files" to r,
        )
    }

    private fun sendFile(s: Session, path: String) {
        try {
            val f = File(path)
            if (!inStorage(f) || !f.isFile) { s.ch.sendJson(JSONObject().put("t", "err").put("msg", "File not available")); return }
            val size = f.length()
            if (size > 4L * 1024 * 1024 * 1024) { s.ch.sendJson(JSONObject().put("t", "err").put("msg", "File too big")); return }
            s.ch.sendJson(JSONObject().put("t", "file").put("name", f.name).put("size", size))
            f.inputStream().use { ins ->
                val buf = ByteArray(256 * 1024)
                while (s.alive) {
                    val k = ins.read(buf); if (k < 0) break
                    s.ch.send(T_FILE, buf.copyOf(k))
                }
            }
            s.ch.sendJson(JSONObject().put("t", "fileEnd").put("name", f.name))
        } catch (e: Exception) {
            try { s.ch.sendJson(JSONObject().put("t", "err").put("msg", "Could not send the file")) } catch (x: Exception) {}
        }
    }

    // ---------- a connected viewer ----------
    inner class Session(val ch: HostChannel, val viewerName: String) {
        @Volatile var alive = true
        val window = 5                       // frames allowed in flight: smaller = lower delay
        val slots = java.util.concurrent.Semaphore(window)
        var maxWidth = 1600
        var quality = 70
        var dx = 0.0; var dy = 0.0; var mx = 0.0; var my = 0.0; var downAt = 0L
        @Volatile var audioListener: ((ByteArray) -> Unit)? = null
        fun close() {
            alive = false
            audioListener?.let { try { svc?.removeAudioListener(it) } catch (e: Exception) {} }; audioListener = null
            try { ch.close() } catch (e: Exception) {}
        }
    }

    // ================= links =================
    interface HostLink {
        val input: InputStream
        val output: OutputStream
        var timeout: Int
        val viaInternet: Boolean
        fun close()
    }

    class TcpHostLink(private val sock: Socket) : HostLink {
        init { sock.tcpNoDelay = true }
        override val input: InputStream = sock.getInputStream()
        override val output: OutputStream = sock.getOutputStream()
        override var timeout: Int
            get() = sock.soTimeout
            set(v) { sock.soTimeout = v }
        override val viaInternet = false
        override fun close() { try { sock.close() } catch (e: Exception) {} }
    }

    class WsHostLink(url: String) : HostLink {
        private val q = LinkedBlockingQueue<ByteArray>()
        @Volatile private var ended = false
        private var cur = ByteArray(0); private var pos = 0
        override var timeout = 0
        override val viaInternet = true
        private val ws: WebSocket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { q.put(bytes.toByteArray()) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { end() }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { end() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { end() }
        })
        private fun end() { if (!ended) { ended = true; q.offer(EOF) } }
        override val input = object : InputStream() {
            override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (pos >= cur.size) {
                    val n = if (timeout > 0) q.poll(timeout.toLong(), TimeUnit.MILLISECONDS) ?: throw java.net.SocketTimeoutException() else q.take()
                    if (n === EOF) { q.offer(EOF); return -1 }
                    cur = n; pos = 0
                }
                val k = minOf(len, cur.size - pos); System.arraycopy(cur, pos, b, off, k); pos += k; return k
            }
        }
        override val output = object : OutputStream() {
            private val buf = ByteArrayOutputStream()
            override fun write(b: Int) { buf.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { buf.write(b, off, len) }
            override fun flush() {
                val d = buf.toByteArray(); buf.reset(); var i = 0
                while (i < d.size) {
                    val nn = minOf(RemoteClient.RELAY_CHUNK, d.size - i)
                    if (ended || !ws.send(d.toByteString(i, nn))) throw IOException("relay closed")
                    i += nn
                }
            }
        }
        override fun close() { end(); try { ws.close(1000, null) } catch (e: Exception) {} }
        companion object { private val EOF = ByteArray(0) }
    }

    class HostChannel(private val link: HostLink, private val ktx: ByteArray, private val krx: ByteArray) {
        private val input = DataInputStream(link.input.buffered(65536))
        private val output = DataOutputStream(link.output)
        private var ntx = 0L; private var nrx = 0L
        private val sendLock = Object()

        fun send(type: Int, data: ByteArray) = synchronized(sendLock) {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ktx, "AES"), GCMParameterSpec(128, nonce(ntx++)))
            val body = c.doFinal(byteArrayOf(type.toByte()) + data)
            output.writeInt(body.size); output.write(body); output.flush()
        }
        fun sendJson(j: JSONObject) = send(RemoteClient.T_JSON, j.toString().toByteArray(Charsets.UTF_8))
        fun recv(): ByteArray {
            val n = input.readInt()
            if (n < 0 || n > MAX_FRAME) throw IOException("bad frame")
            val body = ByteArray(n); input.readFully(body)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(krx, "AES"), GCMParameterSpec(128, nonce(nrx++)))
            return c.doFinal(body)
        }
        fun recvJson(): JSONObject {
            val p = recv()
            if (p[0].toInt() != RemoteClient.T_JSON) throw IOException("expected json")
            return JSONObject(String(p, 1, p.size - 1, Charsets.UTF_8))
        }
        fun close() = link.close()
    }

    companion object {
        const val T_FILE = 4
        private const val MAX_FRAME = 8 * 1024 * 1024

        // settings shared with the plugin / UI (same prefs the running host reads)
        private fun hostPrefs(ctx: Context) = ctx.getSharedPreferences("sk_remote_host", Context.MODE_PRIVATE)
        fun isEnabled(ctx: Context) = hostPrefs(ctx).getBoolean("enabled", false)
        fun setEnabled(ctx: Context, on: Boolean) = hostPrefs(ctx).edit().putBoolean("enabled", on).apply()
        fun hasPassword(ctx: Context) = hostPrefs(ctx).contains("pw")
        fun setPassword(ctx: Context, pw: String) = hostPrefs(ctx).edit().putString("pw", sha("skpw:$pw")).apply()
        fun skIdOf(ctx: Context) = RemoteClient.skId(hex(RemoteClient(ctx).deviceId))
        fun prettyId(ctx: Context) = RemoteClient.prettyId(skIdOf(ctx))
        private val MAGIC = "SKR1".toByteArray()
        private val INFO = "SK Remote v1".toByteArray()
        private val http: OkHttpClient by lazy {
            OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS)
                .dns(SkDns).pingInterval(20, TimeUnit.SECONDS).build()
        }

        private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

        private fun genKey(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

        private fun encode(k: PublicKey): ByteArray {
            val w = (k as ECPublicKey).w
            val out = ByteArray(65); out[0] = 4
            fun put(v: BigInteger, off: Int) { val b = v.toByteArray(); val n = minOf(b.size, 32); System.arraycopy(b, b.size - n, out, off + 32 - n, n) }
            put(w.affineX, 1); put(w.affineY, 33); return out
        }
        private fun decode(b: ByteArray, params: ECParameterSpec): PublicKey {
            if (b.size != 65 || b[0].toInt() != 4) throw IOException("bad key")
            return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(BigInteger(1, b.copyOfRange(1, 33)), BigInteger(1, b.copyOfRange(33, 65))), params))
        }
        private fun dh(a: PrivateKey, b: PublicKey): ByteArray = KeyAgreement.getInstance("ECDH").apply { init(a); doPhase(b, true) }.generateSecret()
        private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
            val m = Mac.getInstance("HmacSHA256"); m.init(SecretKeySpec(key, "HmacSHA256")); parts.forEach { m.update(it) }; return m.doFinal()
        }
        private fun hkdf(salt: ByteArray, ikm: ByteArray, info: ByteArray, len: Int): ByteArray {
            val prk = hmac(salt, ikm); val out = ByteArrayOutputStream(); var t = ByteArray(0); var i = 1
            while (out.size() < len) { t = hmac(prk, t, info, byteArrayOf(i.toByte())); out.write(t); i++ }
            return out.toByteArray().copyOf(len)
        }
        private fun nonce(c: Long) = ByteBuffer.allocate(12).putInt(0).putLong(c).array()
        private fun readFrame(input: DataInputStream, limit: Int): ByteArray {
            val n = input.readInt(); if (n < 0 || n > limit) throw IOException("bad frame")
            return ByteArray(n).also { input.readFully(it) }
        }
    }
}
