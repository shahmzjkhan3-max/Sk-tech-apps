package pk.sktech.ytdl

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Phone side of SK Remote (the computer side is windows/remote.py — the protocol is described there).
 * Keeps this phone's identity key (encrypted with an Android Keystore key) and the list of paired
 * computers. Passwords are never stored: they are only sent, encrypted, while pairing.
 */
class RemoteClient(private val ctx: Context) {
    class Computer(val id: String, var name: String, val pub: String, var addrs: List<String>, var port: Int, var last: Long)
    class Found(val id: String, val name: String, val host: String, val port: Int)
    class RemoteError(msg: String, val code: String? = null) : Exception(msg)

    private val prefs = ctx.getSharedPreferences("sk_remote", Context.MODE_PRIVATE)
    private val dir = File(ctx.filesDir, "remote").apply { mkdirs() }

    val phoneName: String = (Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + Build.MODEL).take(60)

    val deviceId: ByteArray by lazy {
        prefs.getString("deviceId", null)?.let { hex(it) } ?: ByteArray(16).also {
            SecureRandom().nextBytes(it); prefs.edit().putString("deviceId", hex(it)).apply()
        }
    }

    // ---------- this phone's key ----------
    val identity: KeyPair by lazy { loadIdentity() ?: newIdentity() }

    /** This phone's public key as the 130-hex uncompressed point that a contact pins (expectPub). */
    fun myPubHex(): String = hex(encode(identity.public))

    /**
     * Encrypt a payload so that ONLY the holder of recipientPubHex's private key can open it
     * (ECIES over our P-256 identity curve). A fresh ephemeral key is used each time, so even if one
     * message were ever cracked the others stay safe. Output = ephPub(65) + nonce(12) + AES-GCM.
     * Used for offline voice notes: the relay stores only this ciphertext and never a key.
     */
    fun sealTo(recipientPubHex: String, plain: ByteArray): ByteArray? = try {
        val params = (identity.public as ECPublicKey).params
        val rpub = decode(hex(recipientPubHex), params)
        val eph = genKey()
        val k = MessageDigest.getInstance("SHA-256").digest(dh(eph.private, rpub) + "SKR1-vmsg".toByteArray())
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
        encode(eph.public) + iv + c.doFinal(plain)
    } catch (e: Exception) { null }

    /** Open a payload sealed to THIS phone's public key with sealTo(). Null if it is not for us or corrupt. */
    fun openFrom(data: ByteArray): ByteArray? = try {
        if (data.size < 65 + 12 + 16) null else {
            val params = (identity.public as ECPublicKey).params
            val ephPub = decode(data.copyOfRange(0, 65), params)
            val k = MessageDigest.getInstance("SHA-256").digest(dh(identity.private, ephPub) + "SKR1-vmsg".toByteArray())
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, data, 65, 12))
            c.doFinal(data, 77, data.size - 77)
        }
    } catch (e: Exception) { null }

    /**
     * A stable, secret AES key shared with one contact, derived from a static-static ECDH of our two
     * identity keys (our private × their public). Both phones compute the SAME key (ECDH is symmetric),
     * so it never has to travel over the wire — only each side's public key (already in the contact
     * list) is needed. Used to encrypt per-contact location so the relay only ever sees ciphertext.
     * Null if the contact's public key is missing/bad.
     */
    fun pairKey(contactPubHex: String): ByteArray? = try {
        if (contactPubHex.isBlank()) null else {
            val params = (identity.public as ECPublicKey).params
            val cpub = decode(hex(contactPubHex), params)
            MessageDigest.getInstance("SHA-256").digest(dh(identity.private, cpub) + "SKR1-locpair".toByteArray())
        }
    } catch (e: Exception) { null }

    /** Encrypt bytes for a contact with the shared pair key. nonce(12) + AES-GCM. Null if no key. */
    fun sealPair(contactPubHex: String, plain: ByteArray): ByteArray? = try {
        val k = pairKey(contactPubHex) ?: return null
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
        iv + c.doFinal(plain)
    } catch (e: Exception) { null }

    /** Open bytes sealed with sealPair() from the same contact. Null if not ours / corrupt. */
    fun openPair(contactPubHex: String, data: ByteArray): ByteArray? = try {
        val k = pairKey(contactPubHex) ?: return null
        if (data.size < 12 + 16) null else {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, data, 0, 12))
            c.doFinal(data, 12, data.size - 12)
        }
    } catch (e: Exception) { null }

    private fun loadIdentity(): KeyPair? = try {
        val f = File(dir, "identity")
        val j = JSONObject(f.readText())
        val kf = KeyFactory.getInstance("EC")
        KeyPair(kf.generatePublic(X509EncodedKeySpec(hex(j.getString("pub")))),
            kf.generatePrivate(PKCS8EncodedKeySpec(unwrap(hex(j.getString("priv"))))))
    } catch (e: Exception) { null }

    private fun newIdentity(): KeyPair {
        val kp = genKey()
        File(dir, "identity").writeText(JSONObject().put("pub", hex(kp.public.encoded)).put("priv", hex(wrap(kp.private.encoded))).toString())
        return kp
    }

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return g.generateKey()
    }

    private fun wrap(data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, keystoreKey())
        return c.iv + c.doFinal(data)
    }

    private fun unwrap(data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, data, 0, 12))
        return c.doFinal(data, 12, data.size - 12)
    }

    // ---------- paired computers ----------
    fun computers(): MutableList<Computer> {
        val out = mutableListOf<Computer>()
        try {
            val a = JSONArray(prefs.getString("computers", "[]"))
            for (i in 0 until a.length()) a.getJSONObject(i).let { o ->
                val addrs = o.optJSONArray("addrs")?.let { x -> (0 until x.length()).map { x.getString(it) } } ?: emptyList()
                out.add(Computer(o.getString("id"), o.getString("name"), o.getString("pub"), addrs, o.optInt("port", PORT), o.optLong("last")))
            }
        } catch (e: Exception) { }
        return out.sortedByDescending { it.last }.toMutableList()
    }

    fun saveComputers(list: List<Computer>) {
        val a = JSONArray()
        list.forEach { c ->
            a.put(JSONObject().put("id", c.id).put("name", c.name).put("pub", c.pub)
                .put("addrs", JSONArray(c.addrs)).put("port", c.port).put("last", c.last))
        }
        prefs.edit().putString("computers", a.toString()).apply()
    }

    fun remember(c: Computer) {
        val list = computers().filter { it.id != c.id }.toMutableList()
        list.add(0, c)
        saveComputers(list)
    }

    fun forget(id: String) = saveComputers(computers().filter { it.id != id })

    // ---------- finding computers on this Wi-Fi ----------
    fun discover(waitMs: Int = 1500): List<Found> {
        val found = LinkedHashMap<String, Found>()
        DatagramSocket().use { s ->
            s.broadcast = true
            s.soTimeout = 300
            val ask = MAGIC + "?".toByteArray()
            val targets = mutableSetOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
            try {
                for (ni in NetworkInterface.getNetworkInterfaces()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    ni.interfaceAddresses.mapNotNullTo(targets) { it.broadcast }
                }
            } catch (e: Exception) { }
            val end = System.currentTimeMillis() + waitMs
            var nextSend = 0L
            val buf = ByteArray(512)
            while (System.currentTimeMillis() < end) {
                if (System.currentTimeMillis() >= nextSend) {
                    for (t in targets) try { s.send(DatagramPacket(ask, ask.size, t, DISCOVERY_PORT)) } catch (e: Exception) { }
                    nextSend = System.currentTimeMillis() + 500
                }
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (e: Exception) { continue }
                val data = p.data.copyOf(p.length)
                if (data.size < 5 || !data.copyOf(4).contentEquals(MAGIC) || data[4] != '!'.code.toByte()) continue
                try {
                    val j = JSONObject(String(data, 5, data.size - 5, Charsets.UTF_8))
                    val id = j.getString("id")
                    found[id] = Found(id, j.optString("name", "Computer"), p.address.hostAddress ?: continue, j.optInt("port", PORT))
                } catch (e: Exception) { }
            }
        }
        return found.values.toList()
    }

    // ---------- the line under a connection: same Wi-Fi (TCP) or the SK relay (internet) ----------
    interface Link {
        val input: InputStream
        val output: OutputStream
        var timeout: Int
        val viaInternet: Boolean
        fun close()
    }

    class TcpLink(private val sock: Socket) : Link {
        override val input: InputStream = sock.getInputStream()
        override val output: OutputStream = sock.getOutputStream()
        override var timeout: Int
            get() = sock.soTimeout
            set(v) { sock.soTimeout = v }
        override val viaInternet = false
        override fun close() { try { sock.close() } catch (e: Exception) { } }
    }

    /**
     * The SK relay: a WebSocket to wss://…/p/<SK ID>. The relay only passes bytes along —
     * everything inside is already encrypted end-to-end (the relay cannot read or change it).
     */
    class RelayLink(skId: String) : Link {
        private val q = LinkedBlockingQueue<ByteArray>()
        private val ready = CountDownLatch(1)
        @Volatile private var ended = false
        @Volatile private var failure: String? = null
        @Volatile private var isReady = false
        private var cur = ByteArray(0)
        private var pos = 0
        override var timeout = 0
        override val viaInternet = true
        private val ws: WebSocket = http.newWebSocket(Request.Builder().url("$RELAY_URL/p/$skId").build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) { if (text == "ready") { isReady = true; ready.countDown() } }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { q.put(bytes.toByteArray()) }
            // 4408 = the relay's ring window expired with no device answering → treat as "offline"
            // (the callee's phone never came back online in time) rather than a scary relay error.
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); end(if (code == 4408 && !isReady) "offline" else null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { end(if (code == 4408 && !isReady) "offline" else null) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                end(when {
                    code == 404 -> "offline"                 // host not in the room → the other side is offline
                    code == 429 -> "busy"                    // room full
                    code != null && code >= 500 -> "busy"    // relay hiccup / stale host socket → retry usually works
                    else -> (t.message ?: t.javaClass.simpleName)
                })
            }
        })

        init {
            // Ring for up to ~33s — long enough that a phone waking from sleep / reconnecting its socket
            // within the relay's 30s ring window still gets the call (matches the relay-side window).
            if (!ready.await(33, TimeUnit.SECONDS) || !isReady) {
                close()
                throw RemoteError(when (failure) {
                    "offline" -> "The computer is not online right now.\n\nOn the computer: SK Downloader must be open (it can stay in the tray), the phone remote must be on, and the computer must be awake (not sleeping) with internet."
                    "busy" -> "Abhi connect nahi ho saka (relay thori der ke liye busy ya saamne wala phone abhi dobara jur raha hai). Thori der baad “Dobara” dabayein."
                    null -> "The computer did not answer through the internet. Check that SK Downloader is open on it and try again."
                    else -> "No internet connection to the SK relay ($failure). Check this phone's internet."
                }, when (failure) { "offline" -> "offline"; "busy" -> "busy"; else -> "relay" })
            }
        }

        private fun end(f: String?) {
            if (ended) return
            if (failure == null) failure = f
            ended = true
            q.offer(EOF)
            ready.countDown()
        }

        override val input = object : InputStream() {
            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (pos >= cur.size) {
                    val n = if (timeout > 0) q.poll(timeout.toLong(), TimeUnit.MILLISECONDS)
                        ?: throw java.net.SocketTimeoutException("timeout") else q.take()
                    if (n === EOF) { q.offer(EOF); return -1 }
                    cur = n; pos = 0
                }
                val k = minOf(len, cur.size - pos)
                System.arraycopy(cur, pos, b, off, k)
                pos += k
                return k
            }
        }

        override val output = object : OutputStream() {
            private val buf = ByteArrayOutputStream()
            override fun write(b: Int) { buf.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { buf.write(b, off, len) }
            override fun flush() {
                val d = buf.toByteArray(); buf.reset()
                var i = 0
                while (i < d.size) {
                    val n = minOf(RELAY_CHUNK, d.size - i)
                    if (ended || !ws.send(d.toByteString(i, n))) throw IOException("The internet connection to the computer was closed")
                    i += n
                }
            }
        }

        override fun close() { end(null); try { ws.close(1000, null) } catch (e: Exception) { } }

        companion object {
            private val EOF = ByteArray(0)
            private val http: OkHttpClient by lazy {
                OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS)
                    .dns(SkDns).pingInterval(20, TimeUnit.SECONDS).build()
            }
        }
    }

    // ---------- one encrypted connection ----------
    class Connection(private val link: Link, private val ktx: ByteArray, private val krx: ByteArray) {
        private val input = DataInputStream(link.input.buffered(65536))
        private val output = DataOutputStream(link.output)
        val viaInternet get() = link.viaInternet
        private var ntx = 0L
        private var nrx = 0L
        var computerName = ""
        var monitors = 1
        var kind = ""      // "phone" when the host is another phone, else "" (a computer)

        @Synchronized
        fun send(type: Int, data: ByteArray) {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ktx, "AES"), GCMParameterSpec(128, nonce(ntx++)))
            val body = c.doFinal(byteArrayOf(type.toByte()) + data)
            output.writeInt(body.size); output.write(body); output.flush()
        }

        fun send(j: JSONObject) = send(T_JSON, j.toString().toByteArray(Charsets.UTF_8))

        /** Next message: first byte is the type (1 = JSON, 2 = JPEG). */
        fun recv(): ByteArray {
            val body = readFrame(input, MAX_FRAME)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(krx, "AES"), GCMParameterSpec(128, nonce(nrx++)))
            return c.doFinal(body)
        }

        fun recvJson(): JSONObject {
            val p = recv()
            if (p[0].toInt() != T_JSON) throw RemoteError("Unexpected answer from the computer")
            return JSONObject(String(p, 1, p.size - 1, Charsets.UTF_8))
        }

        fun close() = link.close()
    }

    /**
     * Connects, checks the computer's key (when [expectPub] is known) and logs in.
     * New computers need [password]; then [onWaiting] gets the 6-digit code shown on both screens
     * while the computer's owner presses Allow. Returns the connection and the computer's details.
     */
    fun connect(host: String, port: Int, password: String?, expectPub: String?, connectMs: Int = 5000, intent: String = "", onWaiting: (String) -> Unit): Pair<Connection, Computer> {
        val sock = Socket()
        try {
            try {
                sock.connect(InetSocketAddress(host, port), connectMs)
            } catch (e: java.net.SocketTimeoutException) {
                throw RemoteError(unreachable(host), "unreachable")
            }
            sock.tcpNoDelay = true
        } catch (e: RemoteError) {
            try { sock.close() } catch (x: Exception) { }
            throw e
        } catch (e: Exception) {
            try { sock.close() } catch (x: Exception) { }
            throw RemoteError(when (e) {
                is java.net.NoRouteToHostException -> unreachable(host)
                is java.net.ConnectException -> if (e.message?.contains("ECONNREFUSED") != true) unreachable(host) else "The computer refused the connection: open SK Downloader there and tick “Let my phone see and control this computer”."
                else -> "Connection failed: ${e.message ?: e.javaClass.simpleName}"
            }, "unreachable")
        }
        return handshake(TcpLink(sock), host, port, password, expectPub, intent, onWaiting)
    }

    /** Same as [connect], but through the internet (SK relay) — works from anywhere, no IP needed. */
    fun connectRelay(skId: String, password: String?, expectPub: String?, intent: String = "", onWaiting: (String) -> Unit): Pair<Connection, Computer> =
        handshake(RelayLink(skId), null, PORT, password, expectPub, intent, onWaiting)

    private fun handshake(link: Link, host: String?, port: Int, password: String?, expectPub: String?, intent: String = "", onWaiting: (String) -> Unit): Pair<Connection, Computer> {
        try {
            link.timeout = 20000
            val input = DataInputStream(link.input)
            val output = DataOutputStream(link.output)
            val eph = genKey()
            val name = phoneName.toByteArray(Charsets.UTF_8).let { it.copyOf(minOf(it.size, 60)) }
            val phoneHello = MAGIC + encode(identity.public) + encode(eph.public) + deviceId + byteArrayOf(name.size.toByte()) + name
            output.writeInt(phoneHello.size); output.write(phoneHello); output.flush()
            val compHello = readFrame(input, 400)
            if (compHello.size < 151 || !compHello.copyOf(4).contentEquals(MAGIC)) throw RemoteError("This is not an SK Downloader computer")
            val compStatic = compHello.copyOfRange(4, 69)
            val compEph = compHello.copyOfRange(69, 134)
            val compId = hex(compHello.copyOfRange(134, 150))
            val n = compHello[150].toInt() and 0xff
            val compName = String(compHello, 151, minOf(n, compHello.size - 151), Charsets.UTF_8)
            if (expectPub != null && hex(compStatic) != expectPub) {
                throw RemoteError("Security warning: this is not the computer you paired with (its key is different). Not connected.", "key")
            }
            val params = (identity.public as ECPublicKey).params
            val se = decode(compEph, params)
            val ss = decode(compStatic, params)
            val ikm = dh(eph.private, se) + dh(identity.private, se) + dh(eph.private, ss)
            val okm = hkdf(MessageDigest.getInstance("SHA-256").digest(phoneHello + compHello), ikm, INFO, 68)
            val conn = Connection(link, okm.copyOfRange(0, 32), okm.copyOfRange(32, 64))
            val code = "%06d".format((ByteBuffer.wrap(okm, 64, 4).int.toLong() and 0xffffffffL) % 1_000_000)
            // Tell the far side who is calling by SK ID (handle). The callee matches this to a saved
            // contact to show the RIGHT caller name (caller ID), and uses it as the fallback name too —
            // so an incoming call never shows a device model instead of the person's saved name.
            val myHandle = ctx.getSharedPreferences("sk_acct", Context.MODE_PRIVATE).getString("handle", "") ?: ""
            conn.send(JSONObject().put("t", "hello").put("pw", password ?: "").put("intent", intent).put("from", myHandle))
            while (true) {
                val m = conn.recvJson()
                when (m.optString("t")) {
                    "wait" -> { link.timeout = 100_000; onWaiting(code) }
                    "err" -> throw RemoteError(m.optString("msg", "Refused"), m.optString("code").ifEmpty { null })
                    "ok" -> {
                        link.timeout = 0
                        conn.computerName = m.optString("name", compName)
                        conn.monitors = m.optInt("monitors", 1)
                        conn.kind = m.optString("kind", "")
                        val addrs = mutableListOf<String>()
                        if (host != null) addrs.add(host)
                        m.optJSONArray("addrs")?.let { a -> for (i in 0 until a.length()) a.getString(i).let { if (it !in addrs) addrs.add(it) } }
                        return conn to Computer(compId, conn.computerName, hex(compStatic), addrs, port, System.currentTimeMillis())
                    }
                }
            }
        } catch (e: RemoteError) {
            link.close()
            throw e
        } catch (e: Exception) {
            link.close()
            throw RemoteError(when (e) {
                is java.net.SocketTimeoutException -> "The computer was reached but did not reply. Close SK Downloader on the computer (also from the tray) and open it again."
                is java.io.EOFException -> "The computer closed the connection. Check that the phone remote is on in SK Downloader and try again."
                else -> "Connection failed: ${e.message ?: e.javaClass.simpleName}"
            })
        }
    }

    /** This phone's own network addresses (to explain why the computer cannot be reached). */
    fun myAddresses(): List<Pair<String, String>> = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { ni ->
            ni.inetAddresses.toList().filterIsInstance<java.net.Inet4Address>().map { ni.name to it.hostAddress!! }
        }
    } catch (e: Exception) { emptyList() }

    private fun unreachable(host: String): String {
        val mine = myAddresses()
        val wifi = mine.filter { it.first.startsWith("wlan") || it.first.startsWith("eth") }
        val b = StringBuilder("The computer ($host) could not be reached.\n\n")
        val tailscale = host.startsWith("100.") // a Tailscale / VPN address
        if (!tailscale && wifi.isEmpty()) {
            b.append("❗ This phone is not on Wi-Fi (mobile data only). Turn on Wi-Fi and join the same network as the computer — or connect through the internet with the computer's SK ID.\n\n")
        } else if (!tailscale) {
            val same = wifi.any { it.second.substringBeforeLast('.') == host.substringBeforeLast('.') }
            b.append("This phone: ${wifi.joinToString { it.second }} (Wi-Fi)\n")
            if (!same) b.append("❗ The phone and the computer are on DIFFERENT networks (addresses do not match). Join the same Wi-Fi as the computer — or connect through the internet with the computer's SK ID.\n")
            b.append("\n")
        }
        b.append("If both are on the same Wi-Fi: on the computer, in the SK Downloader window press “Fix Windows Firewall” and click Yes. ")
        b.append("Some office / guest Wi-Fi blocks devices from talking to each other — then connect through the internet with the computer's SK ID.")
        return b.toString()
    }

    companion object {
        const val PORT = 47390
        const val RELAY_URL = "wss://sk-relay.skremote-9b181b.workers.dev"
        const val RELAY_CHUNK = 256 * 1024

        /** The computer's 9-digit SK ID (same formula as windows/remote.py sk_id). */
        fun skId(computerIdHex: String): String {
            val d = MessageDigest.getInstance("SHA-256").digest("SKR1-id".toByteArray(Charsets.US_ASCII) + hex(computerIdHex))
            return "%09d".format(BigInteger(1, d.copyOf(8)).mod(BigInteger.valueOf(1_000_000_000L)).toLong())
        }

        /** A separate 9-digit relay room for CALLS, so calls never collide with screen-control. */
        fun skIdCall(computerIdHex: String): String {
            val d = MessageDigest.getInstance("SHA-256").digest("SKR1-call".toByteArray(Charsets.US_ASCII) + hex(computerIdHex))
            return "%09d".format(BigInteger(1, d.copyOf(8)).mod(BigInteger.valueOf(1_000_000_000L)).toLong())
        }

        /** Relay base over HTTPS (for SK Call account calls: /acct/<handle>). */
        const val RELAY_HTTP = "https://sk-relay.skremote-9b181b.workers.dev"

        /** The 9-digit CALL relay room for a person's chosen SK ID (handle). Everyone who knows the
         *  handle lands in the same room; the channel itself is still end-to-end encrypted. */
        fun callRoomFromHandle(handle: String): String {
            val d = MessageDigest.getInstance("SHA-256").digest(("SKR1-callh\n" + handle.trim().lowercase()).toByteArray(Charsets.UTF_8))
            return "%09d".format(BigInteger(1, d.copyOf(8)).mod(BigInteger.valueOf(1_000_000_000L)).toLong())
        }

        fun prettyId(id: String) = if (id.length == 9) "${id.substring(0, 3)} ${id.substring(3, 6)} ${id.substring(6)}" else id

        /** Call port (screen-control is PORT; calls use PORT+1 so both can run at once). */
        const val CALL_PORT = PORT + 1

        /** Is this phone on Wi-Fi / cable (so trying the computer's local addresses makes sense)? */
        fun onLocalNetwork(): Boolean = try {
            NetworkInterface.getNetworkInterfaces().toList().any { ni ->
                ni.isUp && !ni.isLoopback && (ni.name.startsWith("wlan") || ni.name.startsWith("eth") || ni.name.startsWith("tailscale")) &&
                    ni.inetAddresses.toList().any { it is java.net.Inet4Address }
            }
        } catch (e: Exception) { true }
        const val DISCOVERY_PORT = 47391
        const val T_JSON = 1
        const val T_JPEG = 2
        const val T_AUDIO = 3
        const val T_FILE = 4
        private const val MAX_FRAME = 8 * 1024 * 1024
        private const val ALIAS = "sk_remote_identity"
        private val MAGIC = "SKR1".toByteArray()
        private val INFO = "SK Remote v1".toByteArray()

        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        private fun genKey(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

        /**
         * A stable relay room shared by two SK IDs for per-contact location. Derived from the two
         * handles (sorted, so both phones agree regardless of who is who) — no secret here, the room
         * name only tells the relay where to forward; the location inside is encrypted with pairKey.
         */
        fun pairLocRoom(a: String, b: String): String {
            val pair = listOf(a.trim().lowercase(), b.trim().lowercase()).sorted()
            val d = MessageDigest.getInstance("SHA-256").digest(("SKR1-locroom\n${pair[0]}\n${pair[1]}").toByteArray(Charsets.UTF_8))
            val n = BigInteger(1, d.copyOf(8)).mod(BigInteger.valueOf(1_000_000_000L)).toLong()
            return "loc%09d".format(n)
        }

        /** 65-byte uncompressed point, as Python's X962 UncompressedPoint. */
        private fun encode(k: PublicKey): ByteArray {
            val w = (k as ECPublicKey).w
            val out = ByteArray(65); out[0] = 4
            fun put(v: BigInteger, off: Int) {
                val b = v.toByteArray(); val n = minOf(b.size, 32)
                System.arraycopy(b, b.size - n, out, off + 32 - n, n)
            }
            put(w.affineX, 1); put(w.affineY, 33)
            return out
        }

        private fun decode(b: ByteArray, params: ECParameterSpec): PublicKey {
            if (b.size != 65 || b[0].toInt() != 4) throw RemoteError("Bad key from the computer")
            val x = BigInteger(1, b.copyOfRange(1, 33)); val y = BigInteger(1, b.copyOfRange(33, 65))
            return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
        }

        private fun dh(a: PrivateKey, b: PublicKey): ByteArray =
            KeyAgreement.getInstance("ECDH").apply { init(a); doPhase(b, true) }.generateSecret()

        private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
            val m = Mac.getInstance("HmacSHA256"); m.init(SecretKeySpec(key, "HmacSHA256"))
            parts.forEach { m.update(it) }
            return m.doFinal()
        }

        private fun hkdf(salt: ByteArray, ikm: ByteArray, info: ByteArray, len: Int): ByteArray {
            val prk = hmac(salt, ikm)
            val out = ByteArrayOutputStream()
            var t = ByteArray(0)
            var i = 1
            while (out.size() < len) { t = hmac(prk, t, info, byteArrayOf(i.toByte())); out.write(t); i++ }
            return out.toByteArray().copyOf(len)
        }

        private fun nonce(c: Long) = ByteBuffer.allocate(12).putInt(0).putLong(c).array()

        private fun readFrame(input: DataInputStream, limit: Int): ByteArray {
            val n = input.readInt()
            if (n < 0 || n > limit) throw RemoteError("Bad data from the computer")
            return ByteArray(n).also { input.readFully(it) }
        }
    }
}

/**
 * DNS that survives flaky / blocking ISPs. Some networks (seen on a few Pakistani ISPs) fail to
 * resolve *.workers.dev, so the SK relay host looks "offline" even though the internet works. We try
 * the phone's normal DNS first; if that returns nothing, we resolve the name over Cloudflare
 * DNS-over-HTTPS hitting the literal IP 1.1.1.1 (no DNS needed to reach it) and connect by address.
 * Plugged into every OkHttp client that talks to the relay. It only resolves names — all call/message
 * data stays end-to-end encrypted.
 */
object SkDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        try {
            val sys = Dns.SYSTEM.lookup(hostname)
            if (sys.isNotEmpty()) return sys
        } catch (e: Exception) { /* fall through to DoH */ }
        val doh = resolveDoh(hostname)
        if (doh.isNotEmpty()) return doh
        throw java.net.UnknownHostException(hostname)
    }

    private fun resolveDoh(host: String): List<InetAddress> {
        for (base in listOf("https://1.1.1.1/dns-query", "https://1.0.0.1/dns-query")) {
            for (type in listOf(1, 28)) {   // 1 = A (IPv4), 28 = AAAA (IPv6)
                try {
                    val url = java.net.URL("$base?name=$host&type=$type")
                    val c = url.openConnection() as javax.net.ssl.HttpsURLConnection
                    c.setRequestProperty("accept", "application/dns-json")
                    c.connectTimeout = 4000; c.readTimeout = 4000
                    val body = c.inputStream.bufferedReader().use { it.readText() }
                    val ans = JSONObject(body).optJSONArray("Answer") ?: continue
                    val out = ArrayList<InetAddress>()
                    for (i in 0 until ans.length()) {
                        val a = ans.getJSONObject(i)
                        if (a.optInt("type") == type) {
                            try { out.add(InetAddress.getByName(a.getString("data"))) } catch (e: Exception) {}
                        }
                    }
                    if (out.isNotEmpty()) return out
                } catch (e: Exception) { /* try the next endpoint / type */ }
            }
        }
        return emptyList()
    }
}
