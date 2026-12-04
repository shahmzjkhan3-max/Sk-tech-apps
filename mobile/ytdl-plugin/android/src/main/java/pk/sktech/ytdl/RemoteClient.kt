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

    // ---------- one encrypted connection ----------
    class Connection(private val sock: Socket, private val ktx: ByteArray, private val krx: ByteArray) {
        private val input = DataInputStream(sock.getInputStream().buffered(65536))
        private val output = DataOutputStream(sock.getOutputStream())
        private var ntx = 0L
        private var nrx = 0L
        var computerName = ""
        var monitors = 1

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

        fun close() { try { sock.close() } catch (e: Exception) { } }
    }

    /**
     * Connects, checks the computer's key (when [expectPub] is known) and logs in.
     * New computers need [password]; then [onWaiting] gets the 6-digit code shown on both screens
     * while the computer's owner presses Allow. Returns the connection and the computer's details.
     */
    fun connect(host: String, port: Int, password: String?, expectPub: String?, onWaiting: (String) -> Unit): Pair<Connection, Computer> {
        val sock = Socket()
        try {
            try {
                sock.connect(InetSocketAddress(host, port), 5000)
            } catch (e: java.net.SocketTimeoutException) {
                throw RemoteError(unreachable(host), "unreachable")
            }
            sock.tcpNoDelay = true
            sock.soTimeout = 20000
            val input = DataInputStream(sock.getInputStream())
            val output = DataOutputStream(sock.getOutputStream())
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
            val conn = Connection(sock, okm.copyOfRange(0, 32), okm.copyOfRange(32, 64))
            val code = "%06d".format((ByteBuffer.wrap(okm, 64, 4).int.toLong() and 0xffffffffL) % 1_000_000)
            conn.send(JSONObject().put("t", "hello").put("pw", password ?: ""))
            while (true) {
                val m = conn.recvJson()
                when (m.optString("t")) {
                    "wait" -> { sock.soTimeout = 100_000; onWaiting(code) }
                    "err" -> throw RemoteError(m.optString("msg", "Refused"), m.optString("code").ifEmpty { null })
                    "ok" -> {
                        sock.soTimeout = 0
                        conn.computerName = m.optString("name", compName)
                        conn.monitors = m.optInt("monitors", 1)
                        val addrs = mutableListOf(host)
                        m.optJSONArray("addrs")?.let { a -> for (i in 0 until a.length()) a.getString(i).let { if (it !in addrs) addrs.add(it) } }
                        return conn to Computer(compId, conn.computerName, hex(compStatic), addrs, port, System.currentTimeMillis())
                    }
                }
            }
        } catch (e: RemoteError) {
            try { sock.close() } catch (x: Exception) { }
            throw e
        } catch (e: Exception) {
            try { sock.close() } catch (x: Exception) { }
            throw RemoteError(when (e) {
                is java.net.SocketTimeoutException -> "The computer was reached but did not reply. Close SK Downloader on the computer (also from the tray) and open it again."
                is java.net.NoRouteToHostException -> unreachable(host)
                is java.net.ConnectException -> if (e.message?.contains("ECONNREFUSED") != true) unreachable(host) else "The computer refused the connection: open SK Downloader there and tick “Let my phone see and control this computer”."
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
        val tailscale = host.startsWith("100.")
        if (!tailscale && wifi.isEmpty()) {
            b.append("❗ This phone is not on Wi-Fi (mobile data only). Turn on Wi-Fi and join the same network as the computer — or use Tailscale.\n\n")
        } else if (!tailscale) {
            val same = wifi.any { it.second.substringBeforeLast('.') == host.substringBeforeLast('.') }
            b.append("This phone: ${wifi.joinToString { it.second }} (Wi-Fi)\n")
            if (!same) b.append("❗ The phone and the computer are on DIFFERENT networks (addresses do not match). Join the same Wi-Fi as the computer — or use Tailscale.\n")
            b.append("\n")
        }
        b.append("If both are on the same Wi-Fi: on the computer, in the SK Downloader window press “Fix Windows Firewall” and click Yes. ")
        b.append("Some office / guest Wi-Fi blocks devices from talking to each other — then use Tailscale.")
        return b.toString()
    }

    companion object {
        const val PORT = 47390
        const val DISCOVERY_PORT = 47391
        const val T_JSON = 1
        const val T_JPEG = 2
        const val T_AUDIO = 3
        private const val MAX_FRAME = 8 * 1024 * 1024
        private const val ALIAS = "sk_remote_identity"
        private val MAGIC = "SKR1".toByteArray()
        private val INFO = "SK Remote v1".toByteArray()

        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        private fun genKey(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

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
