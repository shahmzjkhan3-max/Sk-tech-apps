package pk.sktech.ytdl

import java.io.ByteArrayOutputStream

/**
 * SK VPN wire protocol.
 *
 * The VPN multiplexes many connections ("flows") over the ONE encrypted pipe between the away phone
 * (client) and the home phone (host). Every WebSocket binary message is exactly one frame (so there
 * are no length-prefix bugs), and every frame is AES-GCM sealed (see SkVpnCrypto) before it is sent,
 * so the relay only ever moves noise.
 *
 * Frame layout (plaintext, before sealing):
 *   OPEN  : [1][flow:4][proto:1][atyp:1][addr...][port:2]   client -> host: start a new flow
 *   DATA  : [2][flow:4][payload...]                          either way: bytes for a flow
 *   CLOSE : [3][flow:4]                                      either way: this flow ended
 *   PING  : [4]                                              keep-alive (ignored on receipt)
 *
 *   proto : 6 = TCP, 17 = UDP
 *   atyp  : 1 = IPv4 (4 bytes), 4 = IPv6 (16 bytes), 3 = domain name ([len:1][bytes])
 */
object SkVpnProto {
    const val OP_OPEN = 1
    const val OP_DATA = 2
    const val OP_CLOSE = 3
    const val OP_PING = 4

    const val PROTO_TCP = 6
    const val PROTO_UDP = 17

    const val ATYP_V4 = 1
    const val ATYP_DOMAIN = 3
    const val ATYP_V6 = 4

    val PING: ByteArray = byteArrayOf(OP_PING.toByte())

    /** Build an OPEN frame. For a domain, atyp must be ATYP_DOMAIN and addr the ASCII name bytes. */
    fun open(flow: Int, proto: Int, atyp: Int, addr: ByteArray, port: Int): ByteArray {
        val b = ByteArrayOutputStream(16 + addr.size)
        b.write(OP_OPEN)
        writeInt(b, flow)
        b.write(proto and 0xff)
        b.write(atyp and 0xff)
        if (atyp == ATYP_DOMAIN) b.write(addr.size and 0xff)
        b.write(addr)
        b.write((port ushr 8) and 0xff)
        b.write(port and 0xff)
        return b.toByteArray()
    }

    fun data(flow: Int, payload: ByteArray, off: Int, len: Int): ByteArray {
        val out = ByteArray(5 + len)
        out[0] = OP_DATA.toByte()
        putInt(out, 1, flow)
        System.arraycopy(payload, off, out, 5, len)
        return out
    }

    fun data(flow: Int, payload: ByteArray): ByteArray = data(flow, payload, 0, payload.size)

    fun close(flow: Int): ByteArray {
        val out = ByteArray(5)
        out[0] = OP_CLOSE.toByte()
        putInt(out, 1, flow)
        return out
    }

    /** Parse one plaintext frame. Returns null if it is malformed. */
    fun parse(p: ByteArray): VFrame? {
        if (p.isEmpty()) return null
        val op = p[0].toInt() and 0xff
        when (op) {
            OP_PING -> return VFrame(OP_PING, 0)
            OP_CLOSE -> {
                if (p.size < 5) return null
                return VFrame(OP_CLOSE, getInt(p, 1))
            }
            OP_DATA -> {
                if (p.size < 5) return null
                val pl = if (p.size > 5) p.copyOfRange(5, p.size) else ByteArray(0)
                return VFrame(OP_DATA, getInt(p, 1), payload = pl)
            }
            OP_OPEN -> {
                if (p.size < 8) return null
                val flow = getInt(p, 1)
                val proto = p[5].toInt() and 0xff
                val atyp = p[6].toInt() and 0xff
                var i = 7
                var host: String? = null
                var addr: ByteArray? = null
                when (atyp) {
                    ATYP_V4 -> {
                        if (p.size < i + 4 + 2) return null
                        addr = p.copyOfRange(i, i + 4); i += 4
                    }
                    ATYP_V6 -> {
                        if (p.size < i + 16 + 2) return null
                        addr = p.copyOfRange(i, i + 16); i += 16
                    }
                    ATYP_DOMAIN -> {
                        if (p.size < i + 1) return null
                        val l = p[i].toInt() and 0xff; i++
                        if (l == 0 || p.size < i + l + 2) return null
                        host = String(p, i, l, Charsets.US_ASCII); i += l
                    }
                    else -> return null
                }
                val port = ((p[i].toInt() and 0xff) shl 8) or (p[i + 1].toInt() and 0xff)
                return VFrame(OP_OPEN, flow, proto = proto, atyp = atyp, host = host, addr = addr, port = port)
            }
        }
        return null
    }

    private fun writeInt(b: ByteArrayOutputStream, v: Int) {
        b.write((v ushr 24) and 0xff); b.write((v ushr 16) and 0xff)
        b.write((v ushr 8) and 0xff); b.write(v and 0xff)
    }

    private fun putInt(a: ByteArray, off: Int, v: Int) {
        a[off] = ((v ushr 24) and 0xff).toByte()
        a[off + 1] = ((v ushr 16) and 0xff).toByte()
        a[off + 2] = ((v ushr 8) and 0xff).toByte()
        a[off + 3] = (v and 0xff).toByte()
    }

    private fun getInt(a: ByteArray, off: Int): Int =
        ((a[off].toInt() and 0xff) shl 24) or ((a[off + 1].toInt() and 0xff) shl 16) or
            ((a[off + 2].toInt() and 0xff) shl 8) or (a[off + 3].toInt() and 0xff)
}

/** A parsed frame. For OPEN, proto/atyp/host/addr/port are set; for DATA, payload is set. */
class VFrame(
    val op: Int,
    val flow: Int,
    val proto: Int = 0,
    val atyp: Int = 0,
    val host: String? = null,
    val addr: ByteArray? = null,
    val port: Int = 0,
    val payload: ByteArray? = null,
)
