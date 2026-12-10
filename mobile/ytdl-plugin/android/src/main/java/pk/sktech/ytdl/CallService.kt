package pk.sktech.ytdl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Keeps SK Call alive:
 *  • "Available for calls" (presence): runs the call-mode listener so your other phones can ring you.
 *  • During a live call: a foreground service with the microphone (and later camera) so Android
 *    never kills the call in the background.
 *
 * The listener reuses SK Remote's end-to-end-encrypted transport in call mode (a separate relay room
 * and port), so it never collides with screen-control, and the relay only ever sees ciphertext.
 */
class CallService : Service() {
    private var host: RemoteHost? = null
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var guard: Runnable? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    /** Watch for the network coming back (Wi-Fi⇄mobile switch, flight-mode off, waking from Doze).
     *  The moment connectivity returns, force the presence socket to reconnect immediately instead of
     *  waiting ~20s for okhttp to notice the old socket died — that 20s gap is exactly when WhatsApp-
     *  style "call aayi hi nahi" happens. Also re-stamp lastSeen so the caller sees us online again. */
    private fun startNetWatch() {
        if (netCb != null) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { kick() }
                override fun onCapabilitiesChanged(network: Network, caps: android.net.NetworkCapabilities) { kick() }
                private fun kick() {
                    try { host?.reconnectNow() } catch (e: Exception) {}
                    io.execute { try { val a = SkAccount(applicationContext); if (a.isLoggedIn()) a.heartbeat() } catch (e: Exception) {} }
                }
            }
            val req = NetworkRequest.Builder()
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            cm.registerNetworkCallback(req, cb)
            netCb = cb
        } catch (e: Exception) {}
    }

    private fun stopNetWatch() {
        val cb = netCb ?: return
        try { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(cb) } catch (e: Exception) {}
        netCb = null
    }

    /** While we keep this phone reachable, poll the registry: if the admin has BLOCKED this account,
     *  drop offline immediately (stop hosting, end any call) so a blocked user truly can't be reached
     *  or call out — even with the app in the background. Flaky-net answers default to "active", so a
     *  bad connection never falsely blocks. */
    private var guardTicks = 0
    private fun startGuard() {
        if (guard != null) return
        guardTicks = 0
        val r = object : Runnable {
            override fun run() {
                io.execute {
                    val a = SkAccount(applicationContext)
                    if (a.isLoggedIn()) {
                        a.heartbeat()                                   // stamp lastSeen so the owner sees "online now"
                        if (!a.myActive()) main.post { onBlocked() }
                    }
                }
                // Every ~2 min, refresh the presence socket even if the network never "changed". In Doze a
                // socket can go half-dead without okhttp noticing, so a caller silently misses this phone;
                // tearing it down here lets relayLoop reconnect at once (sub-second gap) and keeps the phone
                // genuinely reachable while the app is closed. (Battery-optimisation exemption is what keeps
                // this guard itself running in the background — see askBatteryExemption in CallActivity.)
                guardTicks++
                if (guardTicks % 3 == 0 && isOnline(applicationContext)) { try { host?.reconnectNow() } catch (e: Exception) {} }
                main.postDelayed(this, 45_000)
            }
        }
        guard = r
        main.postDelayed(r, 8_000)   // first check soon after going online
    }

    private fun stopGuard() { guard?.let { main.removeCallbacks(it) }; guard = null }

    private fun onBlocked() {
        setOnline(this, false)
        try { CallManager.get(this).hangup("Account blocked by admin") } catch (e: Exception) {}
        stopHost()
        cancelIncoming(this)
        stopGuard()
        postBlockedNotice(this)
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            OFFLINE -> {
                setOnline(this, false)
                stopGuard()
                stopNetWatch()
                stopHost()
                if (!CallManager.get(this).inCall && !GroupCall.get().inGroup) { stopSelf(); return START_NOT_STICKY }
            }
            CALL -> {
                startFg(intent.getStringExtra("text") ?: "Call")
                ensureHostIfOnline()
                if (isOnline(this)) { startGuard(); startNetWatch() }
                return START_STICKY
            }
            ENDCALL -> {
                CallManager.get(this).hangup("Ended from the notification")
                if (!isOnline(this) && !GroupCall.get().inGroup) { stopSelf(); return START_NOT_STICKY }
            }
            DECLINE -> {
                CallManager.get(this).hangup("Declined")
                cancelIncoming(this)
                if (!isOnline(this) && !GroupCall.get().inGroup) { stopSelf(); return START_NOT_STICKY }
            }
            else -> { // ONLINE
                setOnline(this, true)
                startFg("Available for calls")
                ensureHost()
                startGuard()
                startNetWatch()
                return START_STICKY
            }
        }
        startFg(if (isOnline(this)) "Available for calls" else "Call")
        return START_STICKY
    }

    private fun ensureHostIfOnline() { if (isOnline(this)) ensureHost() }

    private fun ensureHost() {
        // Make sure this phone hosts the SAME call room the caller dials — callRoomFromHandle(myHandle).
        // This is normally written at login, but re-assert it here so calls also work for sessions that
        // were logged in on an older build (otherwise the host lands in a device-id room no one reaches).
        ensureCallRoom(this)
        if (host == null) host = RemoteHost(applicationContext, null, RemoteClient.CALL_PORT, callMode = true, discover = false).also { it.start() }
    }

    private fun stopHost() { try { host?.stop() } catch (e: Exception) {} ; host = null }

    private fun has(perm: String) = checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    private fun startFg(text: String) {
        val notif = notification(text)
        if (Build.VERSION.SDK_INT >= 29) {
            // IMPORTANT (Android 14+): only declare a foreground-service type for a permission we
            // actually hold. A voice call has no CAMERA permission, and asking for the camera FGS
            // type without it throws and crashes the app the moment a call starts. So we add the
            // camera type only when the camera permission is really granted (i.e. during video).
            var type = 0
            if (has(Manifest.permission.RECORD_AUDIO)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (Build.VERSION.SDK_INT >= 30 && has(Manifest.permission.CAMERA)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            try {
                if (type != 0) startForeground(NOTIF_ID, notif, type) else startForeground(NOTIF_ID, notif)
            } catch (e: Exception) {
                try { startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) }
                catch (e2: Exception) { try { startForeground(NOTIF_ID, notif) } catch (e3: Exception) {} }
            }
        } else startForeground(NOTIF_ID, notif)
    }

    /** Re-publish the foreground notification with the camera type once a video call turns the camera on. */
    fun refreshType() { startFg(if (CallManager.get(this).inCall) "In call" else if (isOnline(this)) "Available for calls" else "Call") }

    private fun notification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "SK Call", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        b.setContentTitle("SK Call").setContentText(text).setSmallIcon(android.R.drawable.ic_menu_call)
            .setOngoing(true).setContentIntent(open)
        if (CallManager.get(this).inCall) {
            val end = PendingIntent.getService(this, 2, Intent(this, CallService::class.java).setAction(ENDCALL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(Notification.Action.Builder(0, "Hang up", end).build())
        }
        return b.build()
    }

    /** If the user swipes SK Call out of recents while "online", keep presence alive (WhatsApp-style):
     *  ask Android to restart this foreground service so incoming calls still arrive with the app closed. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            if (isOnline(this) || CallManager.get(this).inCall || GroupCall.get().inGroup) {
                val restart = Intent(applicationContext, CallService::class.java)
                    .setAction(if (isOnline(this)) ONLINE else CALL).putExtra("text", "Available for calls")
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(restart) else startService(restart)
            }
        } catch (e: Exception) {}
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() { stopGuard(); stopNetWatch(); stopHost(); super.onDestroy() }

    companion object {
        private const val NOTIF_ID = 4130
        private const val INCOMING_ID = 4131
        private const val CHANNEL = "sk_call"
        private const val INCOMING_CHANNEL = "sk_call_incoming"
        const val ONLINE = "pk.sktech.ytdl.CALL_ONLINE"
        const val OFFLINE = "pk.sktech.ytdl.CALL_OFFLINE"
        const val CALL = "pk.sktech.ytdl.CALL_ACTIVE"
        const val ENDCALL = "pk.sktech.ytdl.CALL_END"
        const val DECLINE = "pk.sktech.ytdl.CALL_DECLINE"

        /** High-priority full-screen notification so an incoming call shows + wakes the screen even when
         *  the app is closed/backgrounded (Android blocks background startActivity, but allows this). The
         *  ring sound itself comes from Ringer; this channel stays silent to avoid a double ring. */
        fun postIncoming(ctx: Context, peer: String) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(INCOMING_CHANNEL) == null) {
                val ch = NotificationChannel(INCOMING_CHANNEL, "Incoming calls", NotificationManager.IMPORTANCE_HIGH)
                ch.setSound(null, null); ch.enableVibration(false)
                ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                nm.createNotificationChannel(ch)
            }
            fun act(code: Int, extraAccept: Boolean) = PendingIntent.getActivity(ctx, code,
                Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("incoming", true).putExtra("peer", peer).putExtra("accept", extraAccept),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val full = act(10, false)
            val accept = act(11, true)
            val decline = PendingIntent.getService(ctx, 12, Intent(ctx, CallService::class.java).setAction(DECLINE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, INCOMING_CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(ctx)
            b.setContentTitle("SK Call").setContentText("Incoming call — $peer")
                .setSmallIcon(android.R.drawable.ic_menu_call)
                .setCategory(Notification.CATEGORY_CALL)
                .setOngoing(true).setAutoCancel(true)
                .setContentIntent(full).setFullScreenIntent(full, true)
                .addAction(Notification.Action.Builder(0, "Accept", accept).build())
                .addAction(Notification.Action.Builder(0, "Decline", decline).build())
            if (Build.VERSION.SDK_INT < 26) @Suppress("DEPRECATION") b.setPriority(Notification.PRIORITY_MAX)
            try { nm.notify(INCOMING_ID, b.build()) } catch (e: Exception) {}
        }

        fun cancelIncoming(ctx: Context) {
            try { (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(INCOMING_ID) } catch (e: Exception) {}
        }

        private const val BLOCKED_ID = 4132
        /** Tell the user their account was blocked by the admin (shown even if the app is in the background). */
        fun postBlockedNotice(ctx: Context) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null)
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "SK Call", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(ctx, 3, Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(ctx)
            b.setContentTitle("SK Call").setContentText("Aapka account owner ne block kar diya hai — calls band.")
                .setSmallIcon(android.R.drawable.ic_menu_call).setAutoCancel(true).setContentIntent(open)
            try { nm.notify(BLOCKED_ID, b.build()) } catch (e: Exception) {}
        }

        private const val MISSED_ID = 4133
        /** WhatsApp-style "Missed call" notice (shown even with the app closed); tapping opens SK Call. */
        fun postMissed(ctx: Context, who: String, video: Boolean) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null)
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "SK Call", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(ctx, 5, Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(ctx)
            b.setContentTitle(if (video) "Missed video call" else "Missed call")
                .setContentText(who)
                .setSmallIcon(android.R.drawable.sym_call_missed).setAutoCancel(true).setContentIntent(open)
            try { nm.notify(MISSED_ID, b.build()) } catch (e: Exception) {}
        }

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("sk_remote_host", Context.MODE_PRIVATE)

        /** Guarantee call_room = callRoomFromHandle(myHandle) and a stable call_key exist, so this phone
         *  hosts exactly the room a caller dials. Safe to call repeatedly (idempotent). */
        fun ensureCallRoom(ctx: Context) {
            val h = ctx.getSharedPreferences("sk_acct", Context.MODE_PRIVATE).getString("handle", "") ?: ""
            if (h.isBlank()) return
            val p = prefs(ctx)
            val want = RemoteClient.callRoomFromHandle(h)
            val e = p.edit()
            if (p.getString("call_room", null) != want) e.putString("call_room", want)
            if (p.getString("call_key", null) == null)
                e.putString("call_key", java.security.SecureRandom().let { r -> val b = ByteArray(32); r.nextBytes(b); b.joinToString("") { "%02x".format(it) } })
            e.apply()
        }

        fun isOnline(ctx: Context) = prefs(ctx).getBoolean("call_online", false)
        private fun setOnline(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("call_online", on).apply()

        private fun send(ctx: Context, action: String, text: String? = null) {
            val i = Intent(ctx, CallService::class.java).setAction(action)
            if (text != null) i.putExtra("text", text)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun goOnline(ctx: Context) = send(ctx, ONLINE)
        fun goOffline(ctx: Context) = send(ctx, OFFLINE)
        /** Called by CallManager when a call begins. */
        fun start(ctx: Context, text: String) = send(ctx, CALL, text)
        /** Called by CallManager when a call ends. */
        fun stop(ctx: Context) {
            if (isOnline(ctx)) send(ctx, ONLINE) else ctx.startService(Intent(ctx, CallService::class.java).setAction(OFFLINE))
        }
    }
}
