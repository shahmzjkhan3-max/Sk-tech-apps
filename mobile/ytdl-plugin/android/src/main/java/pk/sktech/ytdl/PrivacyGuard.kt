package pk.sktech.ytdl

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.admin.DevicePolicyManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * 🛡 Privacy Guard: which apps may use the camera, microphone and location (and other risky special
 * access), and a watcher that alerts when the camera or microphone switches on — naming the app that
 * was on screen. Android does not let one app take permissions away from another, so every alert and
 * list row opens that app's own permission page, where the user switches it off.
 */
object PrivacyGuard {
    const val PREFS = "sk_guard"
    private const val CHANNEL = "privacy_alerts"
    private const val WATCH_CHANNEL = "privacy_watch"
    const val WATCH_ID = 7401
    private var alertId = 7500

    class AppRisk(
        val pkg: String, val name: String, val system: Boolean,
        val camera: Boolean, val mic: Boolean, val location: Boolean, val locationAlways: Boolean,
        val lastUsed: Long,
    ) {
        val score get() = (if (locationAlways) 4 else 0) + (if (mic) 3 else 0) + (if (camera) 3 else 0) + (if (location) 2 else 0)
    }

    private fun granted(p: PackageInfo, perm: String): Boolean {
        val req = p.requestedPermissions ?: return false
        val flags = p.requestedPermissionsFlags ?: return false
        val i = req.indexOf(perm)
        return i >= 0 && (flags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
    }

    fun hasUsageAccess(ctx: Context): Boolean = try {
        val ops = ctx.getSystemService(AppOpsManager::class.java)
        val mode = if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
            else @Suppress("DEPRECATION") ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        mode == AppOpsManager.MODE_ALLOWED
    } catch (e: Exception) { false }

    private fun lastUsedMap(ctx: Context): Map<String, Long> {
        if (!hasUsageAccess(ctx)) return emptyMap()
        return try {
            val now = System.currentTimeMillis()
            ctx.getSystemService(UsageStatsManager::class.java).queryAndAggregateUsageStats(now - 14L * 86_400_000, now)
                .mapValues { it.value.lastTimeUsed }
        } catch (e: Exception) { emptyMap() }
    }

    /** Every app that may use the camera, microphone or location right now, riskiest first. */
    fun scan(ctx: Context, includeSystem: Boolean): List<AppRisk> {
        val pm = ctx.packageManager
        @Suppress("DEPRECATION")
        val all = if (Build.VERSION.SDK_INT >= 33) pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
            else pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
        val used = lastUsedMap(ctx)
        val out = mutableListOf<AppRisk>()
        for (p in all) {
            val ai = p.applicationInfo ?: continue
            if (p.packageName == ctx.packageName) continue
            val system = (ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
            if (system && !includeSystem) continue
            val cam = granted(p, android.Manifest.permission.CAMERA)
            val mic = granted(p, android.Manifest.permission.RECORD_AUDIO)
            val loc = granted(p, android.Manifest.permission.ACCESS_FINE_LOCATION) || granted(p, android.Manifest.permission.ACCESS_COARSE_LOCATION)
            val always = Build.VERSION.SDK_INT >= 29 && loc && granted(p, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            if (!cam && !mic && !loc) continue
            out.add(AppRisk(p.packageName, ai.loadLabel(pm).toString(), system, cam, mic, loc, always, used[p.packageName] ?: 0L))
        }
        return out.sortedWith(compareByDescending<AppRisk> { it.score }.thenBy { it.name.lowercase() })
    }

    /** Special access that spy apps use: reading the screen, reading notifications, device admin. */
    fun specialAccess(ctx: Context): List<Triple<String, String, String>> {
        val pm = ctx.packageManager
        fun label(pkg: String) = try { pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString() } catch (e: Exception) { pkg }
        val out = mutableListOf<Triple<String, String, String>>()
        val cr = ctx.contentResolver
        (Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: "").split(':').filter { it.contains('/') }
            .map { it.substringBefore('/') }.distinct().forEach { out.add(Triple(it, label(it), "👁 Can read and control your screen (Accessibility)")) }
        (Settings.Secure.getString(cr, "enabled_notification_listeners") ?: "").split(':').filter { it.contains('/') }
            .map { it.substringBefore('/') }.distinct().forEach { out.add(Triple(it, label(it), "🔔 Can read all your notifications and messages")) }
        try {
            ctx.getSystemService(DevicePolicyManager::class.java).activeAdmins?.map { it.packageName }?.distinct()?.forEach {
                out.add(Triple(it, label(it), "🔒 Device admin (hard to remove)"))
            }
        } catch (e: Exception) { }
        return out.filter { it.first != ctx.packageName }
    }

    /** The app the user had on screen most recently (needs Usage access). */
    fun foregroundApp(ctx: Context): String? {
        if (!hasUsageAccess(ctx)) return null
        return try {
            val now = System.currentTimeMillis()
            val ev = ctx.getSystemService(UsageStatsManager::class.java).queryEvents(now - 15 * 60_000, now)
            val e = UsageEvents.Event()
            var last: String? = null
            @Suppress("DEPRECATION")
            val resumed = if (Build.VERSION.SDK_INT >= 29) UsageEvents.Event.ACTIVITY_RESUMED else UsageEvents.Event.MOVE_TO_FOREGROUND
            while (ev.hasNextEvent()) { ev.getNextEvent(e); if (e.eventType == resumed) last = e.packageName }
            last
        } catch (e: Exception) { null }
    }

    fun appLabel(ctx: Context, pkg: String?): String = if (pkg == null) "" else try {
        val pm = ctx.packageManager; pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
    } catch (e: Exception) { pkg }

    fun isHome(ctx: Context, pkg: String?): Boolean {
        if (pkg == null) return false
        val home = ctx.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName
        return pkg == home || pkg == "com.android.systemui"
    }

    fun appSettings(pkg: String) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ---------------------------------------------------------------- alerts log + trusted apps
    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("watch", false)
    fun trusted(ctx: Context): Set<String> = prefs(ctx).getStringSet("trusted", emptySet()) ?: emptySet()
    fun trust(ctx: Context, pkg: String, on: Boolean) {
        val s = trusted(ctx).toMutableSet(); if (on) s.add(pkg) else s.remove(pkg)
        prefs(ctx).edit().putStringSet("trusted", s).apply()
    }

    fun log(ctx: Context): JSONArray = try { JSONArray(prefs(ctx).getString("log", "[]")) } catch (e: Exception) { JSONArray() }

    private fun addLog(ctx: Context, what: String, pkg: String?, name: String) {
        val old = log(ctx)
        val a = JSONArray().put(JSONObject().put("t", System.currentTimeMillis()).put("what", what).put("pkg", pkg ?: "").put("name", name))
        for (i in 0 until minOf(old.length(), 99)) a.put(old.get(i))
        prefs(ctx).edit().putString("log", a.toString()).apply()
    }

    fun clearLog(ctx: Context) = prefs(ctx).edit().remove("log").apply()

    private fun channels(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Camera / mic alerts", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(WATCH_CHANNEL, "Privacy Guard is watching", NotificationManager.IMPORTANCE_MIN))
    }

    private fun openGuard(ctx: Context, req: Int) = PendingIntent.getActivity(ctx, req,
        Intent(ctx, PrivacyActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun watchNotification(ctx: Context): Notification {
        channels(ctx)
        return NotificationCompat.Builder(ctx, WATCH_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("🛡 Privacy Guard is on")
            .setContentText("You get an alert when an app turns on the camera or microphone.")
            .setOngoing(true).setSilent(true).setContentIntent(openGuard(ctx, 1)).build()
    }

    /** "📷 Camera is ON — WhatsApp". Tap = that app's permission page. */
    fun alert(ctx: Context, what: String) {
        val pkg = foregroundApp(ctx)?.takeUnless { it == ctx.packageName || isHome(ctx, it) }
        if (pkg != null && pkg in trusted(ctx)) return
        val name = if (pkg != null) appLabel(ctx, pkg) else ""
        addLog(ctx, what, pkg, name)
        channels(ctx)
        val text = when {
            pkg != null -> "$name is using the $what. Not you? Tap to turn its permission off."
            hasUsageAccess(ctx) -> "An app in the background is using the $what. Open Privacy Guard to check which apps are allowed."
            else -> "An app is using the $what. Give SK Downloader “Usage access” to see which app."
        }
        val id = alertId++
        val b = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(if (what == "camera") "📷 Camera is ON${if (name.isNotEmpty()) " — $name" else ""}" else "🎤 Microphone is ON${if (name.isNotEmpty()) " — $name" else ""}")
            .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
        if (pkg != null) {
            b.setContentIntent(PendingIntent.getActivity(ctx, id, appSettings(pkg), PendingIntent.FLAG_IMMUTABLE))
            b.addAction(android.R.drawable.ic_lock_lock, "🚫 Turn off", PendingIntent.getActivity(ctx, id + 1, appSettings(pkg), PendingIntent.FLAG_IMMUTABLE))
            b.addAction(android.R.drawable.ic_menu_info_details, "✓ It's me", PendingIntent.getBroadcast(ctx, id + 2,
                Intent(ctx, GuardReceiver::class.java).setAction(GuardReceiver.TRUST).putExtra("pkg", pkg).putExtra("id", id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else b.setContentIntent(openGuard(ctx, id))
        try { ctx.getSystemService(NotificationManager::class.java).notify(id, b.build()) } catch (e: Exception) { }
    }

    fun start(ctx: Context) {
        prefs(ctx).edit().putBoolean("watch", true).apply()
        try { ContextCompat.startForegroundService(ctx, Intent(ctx, GuardService::class.java)) } catch (e: Exception) { }
    }

    fun stop(ctx: Context) {
        prefs(ctx).edit().putBoolean("watch", false).apply()
        ctx.stopService(Intent(ctx, GuardService::class.java))
    }
}

/** Runs while Privacy Guard is on: listens for the camera and microphone switching on. */
class GuardService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var camCb: CameraManager.AvailabilityCallback? = null
    private var micCb: AudioManager.AudioRecordingCallback? = null
    private val busyCams = HashSet<String>()
    private var micBusy = false
    private var lastCam = 0L
    private var lastMic = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(this, PrivacyGuard.WATCH_ID, PrivacyGuard.watchNotification(this),
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        if (camCb == null) watch()
        return START_STICKY
    }

    private fun watch() {
        val started = System.currentTimeMillis()
        val cm = getSystemService(CameraManager::class.java)
        camCb = object : CameraManager.AvailabilityCallback() {
            override fun onCameraUnavailable(cameraId: String) {
                val first = busyCams.isEmpty()
                busyCams.add(cameraId)
                // the first callbacks only report the current state: ignore them
                if (first && System.currentTimeMillis() - started > 1500 && System.currentTimeMillis() - lastCam > 5000) {
                    lastCam = System.currentTimeMillis()
                    main.postDelayed({ PrivacyGuard.alert(this@GuardService, "camera") }, 600)
                }
            }
            override fun onCameraAvailable(cameraId: String) { busyCams.remove(cameraId) }
        }
        try { cm.registerAvailabilityCallback(camCb!!, main) } catch (e: Exception) { }
        val am = getSystemService(AudioManager::class.java)
        micBusy = try { am.activeRecordingConfigurations.isNotEmpty() } catch (e: Exception) { false }
        micCb = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                val busy = configs.isNotEmpty()
                if (busy && !micBusy && System.currentTimeMillis() - lastMic > 5000) {
                    lastMic = System.currentTimeMillis()
                    main.postDelayed({ PrivacyGuard.alert(this@GuardService, "microphone") }, 600)
                }
                micBusy = busy
            }
        }
        try { am.registerAudioRecordingCallback(micCb!!, main) } catch (e: Exception) { }
    }

    override fun onDestroy() {
        try { camCb?.let { getSystemService(CameraManager::class.java).unregisterAvailabilityCallback(it) } } catch (e: Exception) { }
        try { micCb?.let { getSystemService(AudioManager::class.java).unregisterAudioRecordingCallback(it) } } catch (e: Exception) { }
        super.onDestroy()
    }
}

/** Starts the guard again after the phone restarts; handles "✓ It's me" on an alert. */
class GuardReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                if (PrivacyGuard.enabled(ctx)) PrivacyGuard.start(ctx)
            TRUST -> {
                intent.getStringExtra("pkg")?.let { PrivacyGuard.trust(ctx, it, true) }
                ctx.getSystemService(NotificationManager::class.java).cancel(intent.getIntExtra("id", 0))
            }
        }
    }

    companion object { const val TRUST = "pk.sktech.ytdl.GUARD_TRUST" }
}
