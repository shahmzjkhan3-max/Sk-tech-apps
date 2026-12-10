package pk.sktech.ytdl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * The home-phone exit service. It keeps one encrypted line open to the relay and, whenever the away
 * phone is using the VPN, opens the real sockets here and pumps traffic. It is a plain foreground
 * service (no VpnService) so it just needs to stay alive — it starts on boot and after app updates so
 * the wife's phone never needs any setting touched again after the first pairing.
 */
class SkVpnHostService : Service() {
    private var link: SkVpnLink? = null
    private val host = SkVpnHost()
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { teardown(); stopSelf(); return START_NOT_STICKY }
        if (link == null) startHost()
        return START_STICKY
    }

    private fun startHost() {
        val ctx = applicationContext
        val room = SkVpnStore.roomId(ctx)
        val secret = SkVpnStore.secret(ctx)
        if (room.isEmpty() || secret.isEmpty()) { stopSelf(); return }

        startFg(NOTIF_ID, buildNotif("Ghar wala VPN chaloo — tayyar"))

        try {
            val pm = getSystemService(PowerManager::class.java)
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "skvpn:host").apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) {}

        val key = SkVpnCrypto.deriveKey(secret, room)
        val relayKey = SkVpnCrypto.relayKey(secret, room)
        val l = SkVpnLink(
            isHost = true, roomId = room, aesKey = key, relayKey = relayKey,
            onFrame = { f -> host.onFrame(f) },
            onReset = { host.reset() },
            onStatus = { ok -> notify(if (ok) "Ghar wala VPN chaloo — tayyar" else "Relay se dobara jur raha hai…") },
        )
        host.attach(l)
        link = l
        l.start()
    }

    private fun teardown() {
        try { host.reset() } catch (e: Exception) {}
        try { link?.stop() } catch (e: Exception) {}
        link = null
        try { wake?.release() } catch (e: Exception) {}
        wake = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (e: Exception) {}
    }

    override fun onDestroy() { teardown(); super.onDestroy() }
    override fun onTaskRemoved(rootIntent: Intent?) {
        // restart so the exit stays available even if the launcher swipes the app away
        try {
            val restart = Intent(applicationContext, SkVpnHostService::class.java)
            startService(restart)
        } catch (e: Exception) {}
        super.onTaskRemoved(rootIntent)
    }

    private fun channel(): String {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CH) == null) {
                nm.createNotificationChannel(NotificationChannel(CH, "SK VPN Host", NotificationManager.IMPORTANCE_LOW))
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
        return nb.setContentTitle("SK VPN (ghar wala phone)")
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
        const val ACTION_STOP = "pk.sktech.vpn.HOST_STOP"
        private const val CH = "skvpn_host"
        private const val NOTIF_ID = 43
    }
}
