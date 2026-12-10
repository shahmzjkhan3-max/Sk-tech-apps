package pk.sktech.ytdl

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local SOCKS5 server on 127.0.0.1 that the hev tun2socks engine talks to.
 *
 * tun2socks turns every packet the phone's apps send into a SOCKS5 connection (TCP CONNECT) or a UDP
 * association here. The bridge gives each one a flow id and relays it over the encrypted pipe to the
 * home phone, which opens the real socket from Pakistan. Replies come back as DATA frames and are
 * written back to the right local socket. Nothing here ever touches the internet directly — the only
 * phone that opens real sockets is the home phone.
 */
class Socks5Bridge(private val link: SkVpnLink) {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false
    private val flowSeq = AtomicInteger(1)
    private val flows = ConcurrentHashMap<Int, Flow>()

    var port = 0; private set

    private interface Flow {
        fun onData(payload: ByteArray)
        fun onClose()
    }

    fun start(): Int {
        if (running) return port
        running = true
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), SOCKS_PORT))
        server = s
        port = s.localPort
        Thread {
            while (running) {
                val c = try { s.accept() } catch (e: Exception) { break }
                Thread { handle(c) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; name = "skvpn-socks-accept" }.start()
        return port
    }

    fun stop() {
        running = false
        try { server?.close() } catch (e: Exception) {}
        server = null
        for (f in flows.values) try { f.onClose() } catch (e: Exception) {}
        flows.clear()
    }

    /** A DATA or CLOSE frame arrived from the home phone — route it to its flow. */
    fun onServerFrame(f: VFrame) {
        when (f.op) {
            SkVpnProto.OP_DATA -> flows[f.flow]?.let { fl -> f.payload?.let { fl.onData(it) } }
            SkVpnProto.OP_CLOSE -> flows.remove(f.flow)?.onClose()
        }
    }

    // ---- SOCKS5 handshake ----

    private fun handle(c: Socket) {
        try {
            c.tcpNoDelay = true
            val inp = DataInputStream(c.getInputStream())
            val out = c.getOutputStream()
            // greeting: VER, NMETHODS, METHODS...
            val ver = inp.read()
            if (ver != 0x05) { c.close(); return }
            val n = inp.read()
            if (n < 0) { c.close(); return }
            inp.skipBytes(n)
            out.write(byteArrayOf(0x05, 0x00)); out.flush() // no-auth
            // request: VER, CMD, RSV, ATYP, ADDR, PORT
            if (inp.read() != 0x05) { c.close(); return }
            val cmd = inp.read()
            inp.read() // RSV
            val atyp = inp.read()
            val (proto, addrForOpen, atypForOpen, host, port) = readAddr(atyp, inp) ?: run { c.close(); return }
            when (cmd) {
                0x01 -> connectTcp(c, inp, out, atypForOpen, addrForOpen, host, port)
                0x03 -> udpAssociate(c, out)
                else -> { reply(out, 0x07); c.close() } // command not supported
            }
        } catch (e: Exception) {
            try { c.close() } catch (x: Exception) {}
        }
    }

    private data class Addr(val proto: Int, val addr: ByteArray, val atyp: Int, val host: String?, val port: Int)

    private fun readAddr(atyp: Int, inp: DataInputStream): Addr? {
        return when (atyp) {
            0x01 -> { val a = ByteArray(4); inp.readFully(a); Addr(0, a, SkVpnProto.ATYP_V4, null, readPort(inp)) }
            0x04 -> { val a = ByteArray(16); inp.readFully(a); Addr(0, a, SkVpnProto.ATYP_V6, null, readPort(inp)) }
            0x03 -> {
                val l = inp.read(); if (l <= 0) return null
                val a = ByteArray(l); inp.readFully(a)
                Addr(0, a, SkVpnProto.ATYP_DOMAIN, String(a, Charsets.US_ASCII), readPort(inp))
            }
            else -> null
        }
    }

    private fun readPort(inp: DataInputStream): Int {
        val hi = inp.read(); val lo = inp.read()
        return ((hi and 0xff) shl 8) or (lo and 0xff)
    }

    private fun reply(out: OutputStream, rep: Int) {
        // VER REP RSV ATYP(v4) BND.ADDR(0.0.0.0) BND.PORT(0)
        out.write(byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0)); out.flush()
    }

    // ---- TCP CONNECT ----

    private fun connectTcp(c: Socket, inp: InputStream, out: OutputStream, atyp: Int, addr: ByteArray, host: String?, port: Int) {
        val flow = flowSeq.getAndIncrement()
        val tf = TcpFlow(flow, c, out)
        flows[flow] = tf
        // optimistic success — the real connect happens on the home phone; if it fails we just CLOSE.
        reply(out, 0x00)
        val openAddr = if (atyp == SkVpnProto.ATYP_DOMAIN) host!!.toByteArray(Charsets.US_ASCII) else addr
        if (!link.send(SkVpnProto.open(flow, SkVpnProto.PROTO_TCP, atyp, openAddr, port))) {
            flows.remove(flow); tf.onClose(); return
        }
        // pump local -> pipe
        val buf = ByteArray(16 * 1024)
        try {
            while (true) {
                val k = inp.read(buf)
                if (k < 0) break
                if (k > 0 && !link.send(SkVpnProto.data(flow, buf, 0, k))) break
            }
        } catch (e: Exception) { /* closed */ }
        if (flows.remove(flow) != null) {
            try { link.send(SkVpnProto.close(flow)) } catch (e: Exception) {}
        }
        try { c.close() } catch (e: Exception) {}
    }

    // Downstream bytes are written on this flow's OWN writer thread, never on the link's receive
    // thread. Writing straight on the receive thread was the bug behind "WhatsApp pic send nahi hui":
    // a slow/large transfer makes the socket write block on TCP backpressure, which froze the whole
    // pipe and every other flow with it.
    private inner class TcpFlow(val flow: Int, val sock: Socket, val out: OutputStream) : Flow {
        private val q = LinkedBlockingQueue<ByteArray>()
        @Volatile private var done = false
        init {
            Thread {
                try {
                    while (true) {
                        val b = q.take()
                        if (b.isEmpty()) break // poison pill = close
                        out.write(b); out.flush()
                    }
                } catch (e: Exception) {
                    if (flows.remove(flow) != null) { try { link.send(SkVpnProto.close(flow)) } catch (x: Exception) {} }
                } finally { try { sock.close() } catch (e: Exception) {} }
            }.apply { isDaemon = true; name = "skvpn-wr-$flow"; start() }
        }
        override fun onData(payload: ByteArray) { if (!done) q.offer(payload) }
        override fun onClose() { done = true; q.offer(ByteArray(0)) }
    }

    // ---- UDP ASSOCIATE (needed for DNS and QUIC) ----

    private fun udpAssociate(control: Socket, out: OutputStream) {
        val ds = DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        val assoc = UdpAssoc(ds)
        // reply with the local address tun2socks must send its UDP datagrams to
        val local = ds.localPort
        val b = byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, ((local ushr 8) and 0xff).toByte(), (local and 0xff).toByte())
        try { out.write(b); out.flush() } catch (e: Exception) { ds.close(); return }
        // relay datagrams
        val recvT = Thread { assoc.pump() }.apply { isDaemon = true; name = "skvpn-udp" }
        recvT.start()
        // the association lives as long as the control TCP socket is open
        try {
            val cin = control.getInputStream()
            val tmp = ByteArray(256)
            while (cin.read(tmp) >= 0) { /* drain */ }
        } catch (e: Exception) { /* closed */ }
        assoc.close()
        try { control.close() } catch (e: Exception) {}
    }

    private inner class UdpAssoc(val ds: DatagramSocket) : java.io.Closeable {
        @Volatile private var clientAddr: SocketAddress? = null
        private val dstFlows = ConcurrentHashMap<String, Int>()      // dst key -> flow id
        private val myFlows = ArrayList<Int>()
        @Volatile private var closed = false

        fun pump() {
            val buf = ByteArray(64 * 1024)
            while (!closed) {
                val p = DatagramPacket(buf, buf.size)
                try { ds.receive(p) } catch (e: Exception) { break }
                clientAddr = p.socketAddress
                handleOut(buf, p.length)
            }
        }

        // a datagram from tun2socks: [RSV2][FRAG1][ATYP][ADDR][PORT][DATA]
        private fun handleOut(data: ByteArray, len: Int) {
            if (len < 7) return
            if (data[2].toInt() != 0) return // fragmentation unsupported
            val atyp = data[3].toInt() and 0xff
            var i = 4
            val addr: ByteArray
            val wireAtyp: Int
            val openAddr: ByteArray
            when (atyp) {
                0x01 -> { if (len < i + 4 + 2) return; addr = data.copyOfRange(i, i + 4); wireAtyp = SkVpnProto.ATYP_V4; openAddr = addr; i += 4 }
                0x04 -> { if (len < i + 16 + 2) return; addr = data.copyOfRange(i, i + 16); wireAtyp = SkVpnProto.ATYP_V6; openAddr = addr; i += 16 }
                0x03 -> {
                    val dl = data[i].toInt() and 0xff; i++
                    if (dl == 0 || len < i + dl + 2) return
                    addr = data.copyOfRange(i, i + dl); wireAtyp = SkVpnProto.ATYP_DOMAIN; openAddr = addr; i += dl
                }
                else -> return
            }
            val port = ((data[i].toInt() and 0xff) shl 8) or (data[i + 1].toInt() and 0xff); i += 2
            val payload = data.copyOfRange(i, len)
            // the header bytes [ATYP..PORT] to echo on replies for this dst
            val dstHeader = data.copyOfRange(3, i)
            val key = dstHeader.joinToString(",") { (it.toInt() and 0xff).toString() }
            var flow = dstFlows[key]
            if (flow == null) {
                flow = flowSeq.getAndIncrement()
                dstFlows[key] = flow
                synchronized(myFlows) { myFlows.add(flow) }
                flows[flow] = UdpFlow(flow, this, dstHeader)
                link.send(SkVpnProto.open(flow, SkVpnProto.PROTO_UDP, wireAtyp, openAddr, port))
            }
            link.send(SkVpnProto.data(flow, payload))
        }

        // a reply from the home phone for one dst -> wrap and send back to tun2socks
        fun sendToClient(dstHeader: ByteArray, payload: ByteArray) {
            val ca = clientAddr ?: return
            val out = ByteArray(3 + dstHeader.size + payload.size)
            out[0] = 0; out[1] = 0; out[2] = 0 // RSV, FRAG
            System.arraycopy(dstHeader, 0, out, 3, dstHeader.size)
            System.arraycopy(payload, 0, out, 3 + dstHeader.size, payload.size)
            try { ds.send(DatagramPacket(out, out.size, ca)) } catch (e: Exception) {}
        }

        override fun close() {
            closed = true
            try { ds.close() } catch (e: Exception) {}
            val ids = synchronized(myFlows) { ArrayList(myFlows) }
            for (id in ids) {
                flows.remove(id)
                try { link.send(SkVpnProto.close(id)) } catch (e: Exception) {}
            }
        }
    }

    private inner class UdpFlow(val flow: Int, val assoc: UdpAssoc, val dstHeader: ByteArray) : Flow {
        override fun onData(payload: ByteArray) = assoc.sendToClient(dstHeader, payload)
        override fun onClose() { /* the assoc owns the socket; nothing per-flow to close */ }
    }

    companion object {
        const val SOCKS_PORT = 10808
    }
}
