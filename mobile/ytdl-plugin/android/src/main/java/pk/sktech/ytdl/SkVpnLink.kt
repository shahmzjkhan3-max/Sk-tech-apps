package pk.sktech.ytdl

import org.json.JSONObject
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.SecretKey
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * The one encrypted pipe between the two phones, carried over the SK relay.
 *
 *   home phone (host):  wss://relay/vh/<room>?k=<relayKey>   — kept open, waits for a client
 *   away phone (client): wss://relay/vc/<room>               — connects when the VPN is turned on
 *
 * Every frame is AES-GCM sealed before it leaves the phone, so the relay only moves noise. The link
 * reconnects itself on any network blip (Wi-Fi <-> mobile data, sleep, dropped socket), which is what
 * lets the home phone sit on home Wi-Fi / Zong data and just stay reachable.
 */
class SkVpnLink(
    private val isHost: Boolean,
    private val roomId: String,
    private val aesKey: SecretKey,
    private val relayKey: String,
    private val onFrame: (VFrame) -> Unit,
    private val onReset: () -> Unit,
    private val onStatus: (Boolean) -> Unit,
) {
    @Volatile private var ws: WebSocket? = null
    @Volatile private var connected = false
    private val running = AtomicBoolean(false)
    private var attempt = 0

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .dns(SkVpnDns)
            .build()
    }

    fun start() {
        if (running.getAndSet(true)) return
        connect()
    }

    fun stop() {
        running.set(false)
        connected = false
        try { ws?.close(1000, "bye") } catch (e: Exception) {}
        ws = null
    }

    fun isConnected(): Boolean = connected

    /** Seal one plaintext frame and send it. Returns false if the pipe is not up right now. */
    fun send(frame: ByteArray): Boolean {
        val w = ws ?: return false
        return try {
            w.send(SkVpnCrypto.seal(aesKey, frame).toByteString())
        } catch (e: Exception) {
            false
        }
    }

    private fun url(): String {
        val base = RELAY_URL
        return if (isHost) "$base/vh/$roomId?k=$relayKey" else "$base/vc/$roomId"
    }

    private fun connect() {
        if (!running.get()) return
        val req = Request.Builder().url(url()).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                attempt = 0
                connected = true
                onStatus(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                // The relay tells a host "vopen" when a fresh client connects — drop the old session.
                if (text == "vopen") onReset()
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val plain = SkVpnCrypto.open(aesKey, bytes.toByteArray()) ?: return
                val f = SkVpnProto.parse(plain) ?: return
                if (f.op == SkVpnProto.OP_PING) return
                try { onFrame(f) } catch (e: Exception) {}
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                try { webSocket.close(1000, null) } catch (e: Exception) {}
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                drop()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                drop()
            }
        })
    }

    private fun drop() {
        connected = false
        onStatus(false)
        ws = null
        if (!running.get()) return
        // reconnect with a short backoff (1s, 2s, 4s, capped at 8s)
        val delay = (1000L shl attempt.coerceAtMost(3))
        attempt++
        Thread {
            try { Thread.sleep(delay) } catch (e: InterruptedException) { return@Thread }
            if (running.get()) connect()
        }.apply { isDaemon = true }.start()
    }

    companion object {
        const val RELAY_URL = "wss://sk-relay.skremote-9b181b.workers.dev"
    }
}

/**
 * DNS that survives flaky ISPs. Some Pakistani networks fail to resolve *.workers.dev even when the
 * internet works, so the relay looks "offline". Try the phone's own DNS first, then fall back to
 * Cloudflare DNS-over-HTTPS hitting the literal IP 1.1.1.1 (no DNS needed to reach it). Names only —
 * all traffic stays end-to-end encrypted.
 */
object SkVpnDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        try {
            val sys = Dns.SYSTEM.lookup(hostname)
            if (sys.isNotEmpty()) return sys
        } catch (e: Exception) { /* fall through */ }
        val doh = resolveDoh(hostname)
        if (doh.isNotEmpty()) return doh
        throw java.net.UnknownHostException(hostname)
    }

    private fun resolveDoh(host: String): List<InetAddress> {
        for (base in listOf("https://1.1.1.1/dns-query", "https://1.0.0.1/dns-query")) {
            for (type in listOf(1, 28)) {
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
                } catch (e: Exception) { /* try next */ }
            }
        }
        return emptyList()
    }
}
