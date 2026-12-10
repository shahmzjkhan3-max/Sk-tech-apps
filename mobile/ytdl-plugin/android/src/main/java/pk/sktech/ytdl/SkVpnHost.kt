package pk.sktech.ytdl

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue

/**
 * The exit side (home phone, in Pakistan). For every flow the away phone opens, this opens the REAL
 * socket on the home network and pumps bytes both ways. Because only this phone touches the internet,
 * every site and app the away phone uses appears to come from Pakistan, from the home connection.
 *
 * There is no VpnService here — these are ordinary sockets on the home Wi-Fi / Zong data.
 */
class SkVpnHost {
    private lateinit var link: SkVpnLink
    private val flows = ConcurrentHashMap<Int, HostFlow>()

    private interface HostFlow {
        fun onData(payload: ByteArray)
        fun onClose()
    }

    fun attach(link: SkVpnLink) { this.link = link }

    /** A fresh client connected — forget any old session's half-open flows. */
    fun reset() {
        val all = ArrayList(flows.values)
        flows.clear()
        for (f in all) try { f.onClose() } catch (e: Exception) {}
    }

    fun onFrame(f: VFrame) {
        when (f.op) {
            SkVpnProto.OP_OPEN -> openFlow(f)
            SkVpnProto.OP_DATA -> flows[f.flow]?.let { fl -> f.payload?.let { fl.onData(it) } }
            SkVpnProto.OP_CLOSE -> flows.remove(f.flow)?.onClose()
        }
    }

    private fun resolve(f: VFrame): InetAddress? = try {
        when (f.atyp) {
            SkVpnProto.ATYP_DOMAIN -> InetAddress.getByName(f.host)
            else -> InetAddress.getByAddress(f.addr)
        }
    } catch (e: Exception) { null }

    private fun openFlow(f: VFrame) {
        if (flows.size > 1024) { link.send(SkVpnProto.close(f.flow)); return }
        if (f.proto == SkVpnProto.PROTO_UDP) openUdp(f) else openTcp(f)
    }

    // ---- TCP ----

    private fun openTcp(f: VFrame) {
        val flow = f.flow
        Thread {
            val addr = resolve(f)
            if (addr == null) { link.send(SkVpnProto.close(flow)); return@Thread }
            val sock = Socket()
            try {
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(addr, f.port), 12_000)
            } catch (e: Exception) {
                link.send(SkVpnProto.close(flow)); return@Thread
            }
            val tf = HostTcp(flow, sock)
            flows[flow] = tf
            val out = sock.getInputStream()
            val buf = ByteArray(16 * 1024)
            try {
                while (true) {
                    val k = out.read(buf)
                    if (k < 0) break
                    if (k > 0 && !link.send(SkVpnProto.data(flow, buf, 0, k))) break
                }
            } catch (e: Exception) { /* closed */ }
            if (flows.remove(flow) != null) {
                try { link.send(SkVpnProto.close(flow)) } catch (e: Exception) {}
            }
            try { sock.close() } catch (e: Exception) {}
        }.apply { isDaemon = true; name = "skvpn-host-tcp-$flow" }.start()
    }

    // Writes to the real server run on this flow's own writer thread, never on the link's receive
    // thread — otherwise a big upload that the server drains slowly would block the whole pipe.
    private inner class HostTcp(val flow: Int, val sock: Socket) : HostFlow {
        private val os = sock.getOutputStream()
        private val q = LinkedBlockingQueue<ByteArray>()
        @Volatile private var done = false
        init {
            Thread {
                try {
                    while (true) {
                        val b = q.take()
                        if (b.isEmpty()) break
                        os.write(b); os.flush()
                    }
                } catch (e: Exception) {
                    if (flows.remove(flow) != null) { try { link.send(SkVpnProto.close(flow)) } catch (x: Exception) {} }
                } finally { try { sock.close() } catch (e: Exception) {} }
            }.apply { isDaemon = true; name = "skvpn-host-wr-$flow"; start() }
        }
        override fun onData(payload: ByteArray) { if (!done) q.offer(payload) }
        override fun onClose() { done = true; q.offer(ByteArray(0)) }
    }

    // ---- UDP ----

    private fun openUdp(f: VFrame) {
        val flow = f.flow
        val addr = resolve(f) ?: run { link.send(SkVpnProto.close(flow)); return }
        val ds: DatagramSocket = try {
            DatagramSocket().apply { connect(InetSocketAddress(addr, f.port)) }
        } catch (e: Exception) { link.send(SkVpnProto.close(flow)); return }
        val uf = HostUdp(flow, ds)
        flows[flow] = uf
        Thread {
            val buf = ByteArray(64 * 1024)
            while (true) {
                val p = DatagramPacket(buf, buf.size)
                try { ds.receive(p) } catch (e: Exception) { break }
                if (!link.send(SkVpnProto.data(flow, buf.copyOfRange(0, p.length))) ) break
            }
            if (flows.remove(flow) != null) {
                try { link.send(SkVpnProto.close(flow)) } catch (e: Exception) {}
            }
            try { ds.close() } catch (e: Exception) {}
        }.apply { isDaemon = true; name = "skvpn-host-udp-$flow" }.start()
    }

    private inner class HostUdp(val flow: Int, val ds: DatagramSocket) : HostFlow {
        override fun onData(payload: ByteArray) {
            try { ds.send(DatagramPacket(payload, payload.size)) } catch (e: Exception) {}
        }
        override fun onClose() { try { ds.close() } catch (e: Exception) {} }
    }
}
