package pk.sktech.ytdl

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * SK Find Me: shares THIS phone's live location with the family group and receives everyone else's,
 * all end-to-end encrypted (see SkLoc). Live, not polled — updates are pushed over a WebSocket, so
 * there is no refreshing and no stale "car parked 10 minutes ago". Consensual: it only shares while
 * the user turns "Share my location" on, and a permanent notification shows it is running.
 */
class LocationService : Service(), LocationListener {
    private lateinit var lm: LocationManager
    private var ws: WebSocket? = null
    private val main = Handler(Looper.getMainLooper())
    private var pinger: Runnable? = null
    private val http = OkHttpClient.Builder().dns(SkDns).pingInterval(20, TimeUnit.SECONDS).build()
    private var myId = ""; private var myName = ""
    @Volatile private var last: Location? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { stopSelf(); return START_NOT_STICKY }
        startFg()
        LocBus.running = true
        myId = RemoteClient.hex(RemoteClient(this).deviceId).take(16)
        myName = prefs(this).getString("my_name", null) ?: (Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + Build.MODEL).take(40)
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        startLocation()
        connect()
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        try {
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, 4000L, 8f, this, Looper.getMainLooper())
                    lm.getLastKnownLocation(p)?.let { if (last == null) last = it }
                }
            }
        } catch (e: Exception) {}
        // keep sending our latest fix every ~8 s so anyone who just joined sees us quickly
        pinger = object : Runnable { override fun run() { sendMine(); main.postDelayed(this, 8000) } }
        main.postDelayed(pinger!!, 3000)
    }

    override fun onLocationChanged(loc: Location) { last = loc; sendMine() }
    override fun onProviderEnabled(p: String) {}
    override fun onProviderDisabled(p: String) {}
    @Deprecated("deprecated") override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) {}

    private fun creds(): Pair<String, String>? {
        val p = prefs(this)
        val e = p.getString("email", "") ?: ""; val pw = p.getString("pw", "") ?: ""
        return if (e.isNotBlank() && pw.isNotBlank()) e to pw else null
    }

    private fun connect() {
        val (email, pw) = creds() ?: run { stopSelf(); return }
        val room = SkLoc.room(email, pw)
        ws = http.newWebSocket(Request.Builder().url("${RemoteClient.RELAY_URL}/g/$room").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { sendMine() }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { onPayload(bytes.toByteArray()) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { reconnect() }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { reconnect() }
        })
    }

    private fun reconnect() {
        if (!LocBus.running) return
        ws = null
        main.postDelayed({ if (LocBus.running && ws == null) connect() }, 3000)
    }

    private fun sendMine() {
        if (!isSharing(this)) return
        val loc = last ?: return
        val (email, pw) = creds() ?: return
        val j = JSONObject().put("id", myId).put("name", myName)
            .put("lat", loc.latitude).put("lon", loc.longitude).put("acc", loc.accuracy.toDouble())
            .put("ts", System.currentTimeMillis())
        try { ws?.send(SkLoc.seal(email, pw, j.toString().toByteArray(Charsets.UTF_8)).toByteString()) } catch (e: Exception) {}
        // show ourselves on our own map too
        LocBus.update(LocBus.Member(myId, myName, loc.latitude, loc.longitude, loc.accuracy.toDouble(), System.currentTimeMillis(), true))
    }

    private fun onPayload(data: ByteArray) {
        val (email, pw) = creds() ?: return
        val plain = SkLoc.open(email, pw, data) ?: return
        try {
            val j = JSONObject(String(plain, Charsets.UTF_8))
            val id = j.optString("id"); if (id.isBlank() || id == myId) return
            LocBus.update(LocBus.Member(id, j.optString("name", "Device"),
                j.optDouble("lat"), j.optDouble("lon"), j.optDouble("acc"), j.optLong("ts"), false))
        } catch (e: Exception) {}
    }

    private fun startFg() {
        val notif = notification()
        if (Build.VERSION.SDK_INT >= 30) {
            try { startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) } catch (e: Exception) { startForeground(NOTIF_ID, notif) }
        } else startForeground(NOTIF_ID, notif)
    }

    private fun notification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "SK Find Me", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, FindActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("SK Find Me")
            .setContentText(if (isSharing(this)) "Sharing your location with your family group" else "Watching your family group")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation).setOngoing(true).setContentIntent(open).build()
    }

    override fun onDestroy() {
        LocBus.running = false
        pinger?.let { main.removeCallbacks(it) }
        try { lm.removeUpdates(this) } catch (e: Exception) {}
        try { ws?.close(1000, null) } catch (e: Exception) {}
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 4140
        private const val CHANNEL = "sk_find"
        const val STOP = "pk.sktech.ytdl.FIND_STOP"

        fun prefs(ctx: Context) = ctx.getSharedPreferences("sk_loc", Context.MODE_PRIVATE)
        fun isConfigured(ctx: Context) = !prefs(ctx).getString("email", "").isNullOrBlank() && !prefs(ctx).getString("pw", "").isNullOrBlank()
        fun isSharing(ctx: Context) = prefs(ctx).getBoolean("share", true)
        fun setSharing(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("share", on).apply()
        fun setCreds(ctx: Context, email: String, pw: String) = prefs(ctx).edit().putString("email", email).putString("pw", pw).apply()

        fun start(ctx: Context) {
            val i = Intent(ctx, LocationService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) { ctx.startService(Intent(ctx, LocationService::class.java).setAction(STOP)) }
    }
}

/** Shared hub between the location service and the map screen. */
object LocBus {
    data class Member(val id: String, val name: String, val lat: Double, val lon: Double, val acc: Double, val ts: Long, val me: Boolean)
    @Volatile var running = false
    private val members = ConcurrentHashMap<String, Member>()
    @Volatile var listener: ((List<Member>) -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())

    fun update(m: Member) {
        members[m.id] = m
        val snap = members.values.sortedByDescending { it.ts }
        main.post { listener?.invoke(snap) }
    }
    fun snapshot(): List<Member> = members.values.sortedByDescending { it.ts }
    fun clear() = members.clear()
}
