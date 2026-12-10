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
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * SK Find Me: shares THIS phone's live location and receives others', all end-to-end encrypted.
 * Two ways to connect, which run side by side:
 *
 *  1) CONTACTS (the main way) — your SK Call contacts who are also on SK Find show up automatically.
 *     For each contact we open a private two-person relay room whose name is derived from both SK IDs
 *     (RemoteClient.pairLocRoom) and encrypt the location with a key both phones compute from their
 *     identity keys (RemoteClient.pairKey, a static-static ECDH). The key never travels, and the relay
 *     only ever forwards ciphertext — it cannot tell who is where. Tap a contact to see them.
 *
 *  2) FAMILY GROUP (optional) — a shared group name + password; everyone in it shares with the group.
 *
 * Live, not polled — updates are pushed over WebSockets. Consensual: it only shares while "Share my
 * location" is on, and a permanent notification shows it is running.
 */
class LocationService : Service(), LocationListener {
    private lateinit var lm: LocationManager
    private var groupWs: WebSocket? = null
    private val contactWs = ConcurrentHashMap<String, WebSocket>()   // contact handle -> socket
    private val main = Handler(Looper.getMainLooper())
    private var pinger: Runnable? = null
    private val http = OkHttpClient.Builder().dns(SkDns).pingInterval(20, TimeUnit.SECONDS).build()
    private val client by lazy { RemoteClient(this) }
    private var myId = ""; private var myName = ""; private var myHandle = ""
    private data class Peer(val handle: String, val name: String, val pub: String)
    @Volatile private var peers: List<Peer> = emptyList()
    @Volatile private var last: Location? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { stopSelf(); return START_NOT_STICKY }
        if (intent?.action == STOP_RING) {
            startFg()
            try { Ringer.stop() } catch (e: Exception) {}
            try { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(4141) } catch (e: Exception) {}
            if (!LocBus.running) stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == RING) {
            startFg()   // we were started via startForegroundService, so we must post a notification
            val h = intent.getStringExtra("handle")?.trim()?.lowercase()
            val wasRunning = LocBus.running
            if (!h.isNullOrBlank()) sendRing(h)
            // if we only woke up to send a ring, don't keep the location service alive afterwards
            if (!wasRunning) { main.postDelayed({ if (!LocBus.running) stopSelf() }, 3000); return START_NOT_STICKY }
            return START_STICKY
        }
        startFg()
        LocBus.running = true
        myId = RemoteClient.hex(client.deviceId).take(16)
        myHandle = ctx().getSharedPreferences("sk_acct", Context.MODE_PRIVATE).getString("handle", "")?.trim()?.lowercase() ?: ""
        myName = prefs(this).getString("my_name", null) ?: (Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + Build.MODEL).take(40)
        loadPeers()
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        startLocation()
        connectGroup()
        connectContacts()
        return START_STICKY
    }

    private fun ctx() = this

    /** This phone's model (e.g. "Samsung Galaxy Note10+"), shown in the devices list like Find My Device. */
    private fun deviceModel() = (Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + Build.MODEL).take(40)
    /** This phone's battery percentage (0-100), or -1 if unknown. Shared so the finder sees it. */
    private fun batteryPct(): Int = try {
        (getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager)
            .getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
    } catch (e: Exception) { -1 }

    /** Load SK Call contacts (handle/name/pub) — only those with a public key can be located. */
    private fun loadPeers() {
        val out = mutableListOf<Peer>()
        try {
            val a = JSONArray(getSharedPreferences("sk_call_contacts", Context.MODE_PRIVATE).getString("list", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val h = o.optString("handle").trim().lowercase()
                val pub = o.optString("pub")
                if (h.isNotBlank() && pub.isNotBlank() && h != myHandle) out.add(Peer(h, o.optString("name").ifBlank { h }, pub))
            }
        } catch (e: Exception) {}
        peers = out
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

    // ---------------------------------------------------------------- family group (optional)
    private fun connectGroup() {
        val (email, pw) = creds() ?: return
        val room = SkLoc.room(email, pw)
        groupWs = http.newWebSocket(Request.Builder().url("${RemoteClient.RELAY_URL}/g/$room").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { sendMineToGroup() }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { onGroupPayload(bytes.toByteArray()) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { reconnectGroup() }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { reconnectGroup() }
        })
    }

    private fun reconnectGroup() {
        if (!LocBus.running) return
        groupWs = null
        main.postDelayed({ if (LocBus.running && groupWs == null && creds() != null) connectGroup() }, 3000)
    }

    private fun sendMineToGroup() {
        if (!isSharing(this)) return
        val loc = last ?: return
        val (email, pw) = creds() ?: return
        val j = JSONObject().put("id", myId).put("name", myName)
            .put("lat", loc.latitude).put("lon", loc.longitude).put("acc", loc.accuracy.toDouble())
            .put("batt", batteryPct()).put("model", deviceModel())
            .put("ts", System.currentTimeMillis())
        try { groupWs?.send(SkLoc.seal(email, pw, j.toString().toByteArray(Charsets.UTF_8)).toByteString()) } catch (e: Exception) {}
    }

    private fun onGroupPayload(data: ByteArray) {
        val (email, pw) = creds() ?: return
        val plain = SkLoc.open(email, pw, data) ?: return
        try {
            val j = JSONObject(String(plain, Charsets.UTF_8))
            val id = j.optString("id"); if (id.isBlank() || id == myId) return
            LocBus.update(LocBus.Member(id, j.optString("name", "Device"),
                j.optDouble("lat"), j.optDouble("lon"), j.optDouble("acc"), j.optLong("ts"), false,
                j.optInt("batt", -1), j.optString("model")))
        } catch (e: Exception) {}
    }

    // ---------------------------------------------------------------- contacts (per-contact E2E)
    private fun connectContacts() {
        if (myHandle.isBlank()) return
        for (p in peers) {
            if (contactWs.containsKey(p.handle)) continue
            openContact(p)
        }
    }

    private fun openContact(p: Peer) {
        val room = RemoteClient.pairLocRoom(myHandle, p.handle)
        val ws = http.newWebSocket(Request.Builder().url("${RemoteClient.RELAY_URL}/g/$room").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { sendMineToContact(p) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { onContactPayload(p, bytes.toByteArray()) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { reconnectContact(p) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { reconnectContact(p) }
        })
        contactWs[p.handle] = ws
    }

    private fun reconnectContact(p: Peer) {
        if (!LocBus.running) return
        contactWs.remove(p.handle)
        main.postDelayed({ if (LocBus.running && !contactWs.containsKey(p.handle) && peers.any { it.handle == p.handle }) openContact(p) }, 3000)
    }

    private fun sendMineToContact(p: Peer) {
        if (!isSharing(this)) return
        val loc = last ?: return
        val j = JSONObject().put("from", myHandle).put("name", myName)
            .put("lat", loc.latitude).put("lon", loc.longitude).put("acc", loc.accuracy.toDouble())
            .put("batt", batteryPct()).put("model", deviceModel())
            .put("ts", System.currentTimeMillis())
        val sealed = client.sealPair(p.pub, j.toString().toByteArray(Charsets.UTF_8)) ?: return
        try { contactWs[p.handle]?.send(sealed.toByteString()) } catch (e: Exception) {}
    }

    private fun onContactPayload(p: Peer, data: ByteArray) {
        val plain = client.openPair(p.pub, data) ?: return   // not ours / corrupt
        try {
            val j = JSONObject(String(plain, Charsets.UTF_8))
            if (j.optString("from").trim().lowercase() == myHandle) return   // our own echo
            if (j.optBoolean("ring")) { main.post { notifyRing(p.name.ifBlank { j.optString("name", p.handle) }) }; return }
            // key the member on the contact handle so the name stays stable (fall back to contact's saved name)
            LocBus.update(LocBus.Member("ct:${p.handle}", p.name.ifBlank { j.optString("name", p.handle) },
                j.optDouble("lat"), j.optDouble("lon"), j.optDouble("acc"), j.optLong("ts"), false,
                j.optInt("batt", -1), j.optString("model")))
        } catch (e: Exception) {}
    }

    // ---------------------------------------------------------------- ring a contact
    /** Send a one-off "ring" to a contact over their private E2E room so their phone alerts them. */
    private fun sendRing(targetHandle: String) {
        Thread {
            try {
                val myH = getSharedPreferences("sk_acct", Context.MODE_PRIVATE).getString("handle", "")?.trim()?.lowercase() ?: ""
                if (myH.isBlank()) return@Thread
                val peer = peers.firstOrNull { it.handle == targetHandle } ?: loadPeerByHandle(targetHandle) ?: return@Thread
                val nm = prefs(this).getString("my_name", myH) ?: myH
                val j = JSONObject().put("ring", true).put("from", myH).put("name", nm).put("ts", System.currentTimeMillis())
                val sealed = client.sealPair(peer.pub, j.toString().toByteArray(Charsets.UTF_8)) ?: return@Thread
                val existing = contactWs[targetHandle]
                if (existing != null) { try { existing.send(sealed.toByteString()) } catch (e: Exception) {}; return@Thread }
                // not currently watching them — open a short-lived socket just to deliver the ring
                val room = RemoteClient.pairLocRoom(myH, targetHandle)
                http.newWebSocket(Request.Builder().url("${RemoteClient.RELAY_URL}/g/$room").build(), object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        try { webSocket.send(sealed.toByteString()) } catch (e: Exception) {}
                        main.postDelayed({ try { webSocket.close(1000, null) } catch (e: Exception) {} }, 2000)
                    }
                })
            } catch (e: Exception) {}
        }.start()
    }

    private fun loadPeerByHandle(h: String): Peer? {
        try {
            val a = JSONArray(getSharedPreferences("sk_call_contacts", Context.MODE_PRIVATE).getString("list", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                if (o.optString("handle").trim().lowercase() == h) {
                    val pub = o.optString("pub"); if (pub.isNotBlank()) return Peer(h, o.optString("name").ifBlank { h }, pub)
                }
            }
        } catch (e: Exception) {}
        return null
    }

    /** A contact "Play sound"-ed us: ring LOUDLY even on silent/vibrate (alarm stream) + a full-screen
     *  notice with a Stop button, so the phone can be found. Rings up to 45s or until Stop is pressed. */
    private fun notifyRing(who: String) {
        try { Ringer.findAlarm(this) } catch (e: Exception) {}
        main.postDelayed({ try { Ringer.stop() } catch (e: Exception) {}
            try { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(4141) } catch (e: Exception) {} }, 45000)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = "sk_find_ring"
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(ch) == null) {
            val c = NotificationChannel(ch, "SK Find ring", NotificationManager.IMPORTANCE_HIGH)
            c.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            nm.createNotificationChannel(c)
        }
        val open = PendingIntent.getActivity(this, 7, Intent(this, FindActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stopPi = PendingIntent.getService(this, 8, Intent(this, LocationService::class.java).setAction(STOP_RING),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, ch) else @Suppress("DEPRECATION") Notification.Builder(this)
        b.setContentTitle("🔊 $who aap ka phone bajaa raha hai")
            .setContentText("Phone dhoondhne ke liye awaaz baj rahi hai — band karne ke liye Stop dabayein")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setAutoCancel(true).setContentIntent(open).setFullScreenIntent(open, true)
            .addAction(Notification.Action.Builder(null, "⏹ Stop sound", stopPi).build())
        if (Build.VERSION.SDK_INT < 26) @Suppress("DEPRECATION") b.setPriority(Notification.PRIORITY_MAX)
        try { nm.notify(4141, b.build()) } catch (e: Exception) {}
    }

    // ---------------------------------------------------------------- shared
    private fun sendMine() {
        sendMineToGroup()
        for (p in peers) sendMineToContact(p)
        // show ourselves on our own map too
        val loc = last ?: return
        if (isSharing(this))
            LocBus.update(LocBus.Member(myId, myName, loc.latitude, loc.longitude, loc.accuracy.toDouble(), System.currentTimeMillis(), true))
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
            .setContentText(if (isSharing(this)) "Aapki location share ho rahi hai" else "Watching your contacts & group")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation).setOngoing(true).setContentIntent(open).build()
    }

    override fun onDestroy() {
        LocBus.running = false
        pinger?.let { main.removeCallbacks(it) }
        try { lm.removeUpdates(this) } catch (e: Exception) {}
        try { groupWs?.close(1000, null) } catch (e: Exception) {}
        for (ws in contactWs.values) try { ws.close(1000, null) } catch (e: Exception) {}
        contactWs.clear()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 4140
        private const val CHANNEL = "sk_find"
        const val STOP = "pk.sktech.ytdl.FIND_STOP"
        const val RING = "pk.sktech.ytdl.FIND_RING"
        const val STOP_RING = "pk.sktech.ytdl.FIND_STOP_RING"

        /** Alert a contact: makes their phone ring + a high-priority notice, so they open SK Find and
         *  share/check location. Only reaches them if their SK Find is running (location on). */
        fun ring(ctx: Context, handle: String) {
            val i = Intent(ctx, LocationService::class.java).setAction(RING).putExtra("handle", handle)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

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
    data class Member(val id: String, val name: String, val lat: Double, val lon: Double, val acc: Double, val ts: Long, val me: Boolean,
                      val batt: Int = -1, val model: String = "")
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
