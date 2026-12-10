package pk.sktech.ytdl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import hev.htproxy.TProxyService
import java.io.File

/**
 * The system VPN on the AWAY phone. It captures every app's traffic into a TUN, hands the TUN to the
 * bundled tun2socks engine (hev-socks5-tunnel), which turns it into a local SOCKS5 stream that the
 * Socks5Bridge relays — encrypted — to the home phone. So turning SK VPN on makes every app on this
 * phone come out of the home connection in Pakistan, and this phone's real IP is never exposed to the
 * sites it visits.
 */
class SkVpnService : VpnService() {
    private var pfd: ParcelFileDescriptor? = null
    private var link: SkVpnLink? = null
    private var bridge: Socks5Bridge? = null
    @Volatile private var up = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { teardown(); stopSelf(); return START_NOT_STICKY }
        if (!up) startTunnel()
        return START_STICKY
    }

    private fun startTunnel() {
        val ctx = applicationContext
        val room = SkVpnStore.roomId(ctx)
        val secret = SkVpnStore.secret(ctx)
        if (room.isEmpty() || secret.isEmpty()) { stopSelf(); return }

        startFg(NOTIF_ID, buildNotif("VPN chaloo ho rahi hai…"))

        // 1) build the TUN
        val b = Builder()
        b.setSession("SK VPN")
        b.setMtu(MTU)
        b.addAddress("198.18.0.1", 32)
        b.addRoute("0.0.0.0", 0)
        // capture IPv6 too so nothing leaks around the tunnel on a v6-capable network
        try { b.addAddress("fd00:1111:2222:3333::1", 64); b.addRoute("::", 0) } catch (e: Exception) {}
        b.addDnsServer("1.1.1.1")
        b.addDnsServer("8.8.8.8")
        // keep OUR OWN sockets (the relay WebSocket) out of the tunnel, or we'd loop forever
        try { b.addDisallowedApplication(packageName) } catch (e: Exception) {}
        val fd = try { b.establish() } catch (e: Exception) { null }
        if (fd == null) { stopSelf(); return }
        pfd = fd

        // 2) start the encrypted pipe + local SOCKS5 bridge
        val key = SkVpnCrypto.deriveKey(secret, room)
        val relayKey = SkVpnCrypto.relayKey(secret, room)
        var br: Socks5Bridge? = null
        val l = SkVpnLink(
            isHost = false, roomId = room, aesKey = key, relayKey = relayKey,
            onFrame = { f -> br?.onServerFrame(f) },
            onReset = {},
            onStatus = { ok -> notify(if (ok) "VPN chaloo — Pakistan se" else "Dobara jur raha hai…") },
        )
        br = Socks5Bridge(l)
        bridge = br
        link = l
        br.start()
        l.start()

        // 3) write the tun2socks config and start the engine on its own thread
        val cfg = writeConfig(ctx)
        up = true
        Thread {
            try { TProxyService.TProxyStartService(cfg.absolutePath, fd.fd) }
            catch (e: Throwable) { stopSelf() }
        }.apply { isDaemon = true; name = "skvpn-tun2socks" }.start()
    }

    private fun writeConfig(ctx: Context): File {
        val f = File(ctx.filesDir, "skvpn.yml")
        f.writeText(
            """
            tunnel:
              mtu: $MTU
              ipv4: 198.18.0.1
              ipv6: 'fd00:1111:2222:3333::1'
            socks5:
              port: ${Socks5Bridge.SOCKS_PORT}
              address: 127.0.0.1
              udp: 'udp'
            misc:
              task-stack-size: 20480
              log-level: warn
            """.trimIndent()
        )
        return f
    }

    private fun teardown() {
        up = false
        try { TProxyService.TProxyStopService() } catch (e: Throwable) {}
        try { bridge?.stop() } catch (e: Exception) {}
        try { link?.stop() } catch (e: Exception) {}
        try { pfd?.close() } catch (e: Exception) {}
        bridge = null; link = null; pfd = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (e: Exception) {}
    }

    override fun onDestroy() { teardown(); super.onDestroy() }
    override fun onRevoke() { teardown(); stopSelf() }

    // ---- notification ----

    private fun channel(): String {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CH) == null) {
                nm.createNotificationChannel(NotificationChannel(CH, "SK VPN", NotificationManager.IMPORTANCE_LOW))
            }
        }
        return CH
    }

    private fun buildNotif(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, SkVpnActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val nb = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channel()) else @Suppress("DEPRECATION") Notification.Builder(this)
        return nb.setContentTitle("SK VPN")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    private fun startFg(id: Int, n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(id, n)
        }
    }

    private fun notify(text: String) {
        try { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotif(text)) } catch (e: Exception) {}
    }

    companion object {
        const val ACTION_STOP = "pk.sktech.vpn.STOP"
        private const val CH = "skvpn"
        private const val NOTIF_ID = 42
        private const val MTU = 1500
    }
}
