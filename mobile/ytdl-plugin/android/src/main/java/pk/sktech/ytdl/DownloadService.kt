package pk.sktech.ytdl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps downloads running while the app is in the background or closed, with a progress
 * notification ("Cancel" stops them). Stops itself when nothing is left to download.
 */
class DownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) YtdlPlugin.cancelAll()
        val n = progressNotification(this)
        try {
            ServiceCompat.startForeground(this, PROGRESS_ID, n,
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
            running = true
        } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        if (YtdlPlugin.active.isEmpty()) { running = false; stopSelf() }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) { // Android 15 daily limit for this kind of service
        running = false; stopSelf()
    }

    override fun onDestroy() { running = false; super.onDestroy() }

    companion object {
        private const val CHANNEL = "downloads"
        private const val DONE_CHANNEL = "downloads_done"
        private const val PROGRESS_ID = 7101
        private const val ACTION_CANCEL = "pk.sktech.ytdl.CANCEL_DOWNLOADS"
        @Volatile private var running = false
        @Volatile private var lastUpdate = 0L
        private var doneId = 7200

        private fun channels(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads in progress", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(DONE_CHANNEL, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT))
        }

        private fun openApp(ctx: Context): PendingIntent? {
            val i = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: return null
            i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(ctx, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        private fun progressNotification(ctx: Context): Notification {
            channels(ctx)
            val jobs = YtdlPlugin.active.values.toList()
            val now = jobs.firstOrNull { it.started }
            val pct = now?.percent?.toInt()?.coerceIn(0, 100) ?: 0
            val title = when {
                now == null -> "Waiting to download…"
                jobs.size > 1 -> "Downloading 1 of ${jobs.size} · $pct%"
                else -> "Downloading · $pct%"
            }
            val cancel = PendingIntent.getService(ctx, 1, Intent(ctx, DownloadService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(now?.let { (if (it.kind == "audio") "🎵 " else "🎬 ") + (Uri.parse(it.url).host ?: it.url) } ?: "SK Downloader")
                .setProgress(100, pct, now == null || pct == 0)
                .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
                .setContentIntent(openApp(ctx))
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancel)
                .build()
        }

        /** Starts the service (call while the app is on screen). */
        fun start(ctx: Context) {
            try { ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java)) } catch (e: Exception) { }
        }

        /** Updates the progress notification (at most twice a second) or stops when all is done. */
        fun refresh(ctx: Context, force: Boolean = false) {
            if (YtdlPlugin.active.isEmpty()) {
                if (running) { running = false; ctx.stopService(Intent(ctx, DownloadService::class.java)) }
                return
            }
            val t = System.currentTimeMillis()
            if (!running || (!force && t - lastUpdate < 500)) return
            lastUpdate = t
            try { ctx.getSystemService(NotificationManager::class.java).notify(PROGRESS_ID, progressNotification(ctx)) } catch (e: Exception) { }
        }

        /** "✅ Downloaded" / "❌ failed" message, used when the app is not on screen. */
        fun finished(ctx: Context, title: String, text: String, ok: Boolean, file: Uri? = null, mime: String? = null) {
            channels(ctx)
            val tap = if (file != null) PendingIntent.getActivity(ctx, doneId,
                Intent(Intent.ACTION_VIEW).setDataAndType(file, mime ?: "*/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) else openApp(ctx)
            val n = NotificationCompat.Builder(ctx, DONE_CHANNEL)
                .setSmallIcon(if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
                .setContentTitle(title).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true).setContentIntent(tap).build()
            try { ctx.getSystemService(NotificationManager::class.java).notify(doneId++, n) } catch (e: Exception) { }
        }
    }
}
