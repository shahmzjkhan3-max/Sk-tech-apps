package pk.sktech.ytdl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Screen / call recorder. Uses MediaProjection to record whatever is on screen (so a video call records
 * BOTH camera feeds exactly as you see them) into an MP4 in the app's Movies folder. Audio comes from the
 * microphone — on loudspeaker that also picks up the other person's voice. Runs as its own foreground
 * service (type mediaProjection) so Android keeps it alive and the call itself is never interrupted.
 *
 * Start:  ScreenRecordService.start(ctx, resultCode, data, withMic)
 * Stop:   ScreenRecordService.stop(ctx)   (or the "Stop" action on its notification)
 */
class ScreenRecordService : Service() {

    companion object {
        private const val CH = "sk_screen_rec"
        private const val NID = 4242
        const val ACTION_STOP = "pk.sktech.ytdl.SCREENREC_STOP"

        @Volatile var recording = false; private set
        @Volatile var lastFile: String? = null; private set
        // the one-time MediaProjection grant from the system permission dialog (set right before start)
        private var grantCode = 0
        private var grantData: Intent? = null
        private var wantMic = true

        fun start(ctx: Context, resultCode: Int, data: Intent, withMic: Boolean) {
            grantCode = resultCode; grantData = data; wantMic = withMic
            val i = Intent(ctx, ScreenRecordService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            try { ctx.startService(Intent(ctx, ScreenRecordService::class.java).setAction(ACTION_STOP)) }
            catch (e: Exception) {}
        }
    }

    private var projection: MediaProjection? = null
    private var recorder: MediaRecorder? = null
    private var display: VirtualDisplay? = null
    private var outFile: File? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { finishRecording(true); stopSelf(); return START_NOT_STICKY }
        try { goForeground() } catch (e: Exception) { toast("Recording notification na bani"); stopSelf(); return START_NOT_STICKY }
        try {
            begin()
        } catch (e: Exception) {
            toast("Recording shuru na ho saki: ${e.message ?: ""}")
            cleanup(); stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        val code = grantCode; val data = grantData
            ?: throw IllegalStateException("no projection grant")
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        // screen size (cap the long edge so the file stays reasonable and the encoder is happy)
        val dm = resources.displayMetrics
        var w = dm.widthPixels; var h = dm.heightPixels; val dpi = dm.densityDpi
        val cap = 1280
        if (maxOf(w, h) > cap) {
            val scale = cap.toFloat() / maxOf(w, h)
            w = (w * scale).toInt() / 2 * 2    // keep even dimensions (H.264 requirement)
            h = (h * scale).toInt() / 2 * 2
        } else { w = w / 2 * 2; h = h / 2 * 2 }

        val dir = File(getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES) ?: filesDir, "SK Call recordings")
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val f = File(dir, "SKCall-$stamp.mp4"); outFile = f

        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
        // IMPORTANT: set audio source (if any) BEFORE video source, and encoders AFTER output format.
        var micOk = wantMic
        if (micOk) { try { rec.setAudioSource(MediaRecorder.AudioSource.MIC) } catch (e: Exception) { micOk = false } }
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        rec.setOutputFile(f.absolutePath)
        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        rec.setVideoSize(w, h)
        rec.setVideoFrameRate(24)
        rec.setVideoEncodingBitRate(4_000_000)
        if (micOk) { rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC); rec.setAudioEncodingBitRate(128_000); rec.setAudioSamplingRate(44_100) }
        try {
            rec.prepare()
        } catch (e: Exception) {
            // mic may be busy (an active call already owns it) — retry video-only so recording still works
            if (micOk) {
                try { rec.reset() } catch (x: Exception) {}
                val r2 = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
                r2.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                r2.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r2.setOutputFile(f.absolutePath)
                r2.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                r2.setVideoSize(w, h); r2.setVideoFrameRate(24); r2.setVideoEncodingBitRate(4_000_000)
                r2.prepare()
                recorder = r2
            } else throw e
        }
        if (recorder == null) recorder = rec
        val r = recorder!!

        projection = mpm.getMediaProjection(code, data)
            ?: throw IllegalStateException("projection denied")
        // Android 14 requires a registered callback before createVirtualDisplay
        projection!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { finishRecording(false) }
        }, main)
        display = projection!!.createVirtualDisplay(
            "SKCallRec", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
        )
        r.start()
        recording = true
        toast("● Recording shuru")
    }

    private fun finishRecording(userStopped: Boolean) {
        if (!recording && recorder == null) return
        val f = outFile
        cleanup()
        if (f != null && f.exists() && f.length() > 0) {
            lastFile = f.absolutePath
            // make it show up in the gallery
            try {
                android.media.MediaScannerConnection.scanFile(applicationContext, arrayOf(f.absolutePath), arrayOf("video/mp4"), null)
            } catch (e: Exception) {}
            toast("✔ Recording save: ${f.name}")
        } else if (userStopped) toast("Recording save na hui")
    }

    private fun cleanup() {
        recording = false
        try { recorder?.stop() } catch (e: Exception) {}
        try { recorder?.reset() } catch (e: Exception) {}
        try { recorder?.release() } catch (e: Exception) {}
        recorder = null
        try { display?.release() } catch (e: Exception) {}
        display = null
        try { projection?.stop() } catch (e: Exception) {}
        projection = null
    }

    override fun onDestroy() { cleanup(); super.onDestroy() }

    private fun goForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            if (nm.getNotificationChannel(CH) == null)
                nm.createNotificationChannel(NotificationChannel(CH, "SK Call recording", NotificationManager.IMPORTANCE_LOW))
        }
        val stopPi = android.app.PendingIntent.getService(
            this, 1, Intent(this, ScreenRecordService::class.java).setAction(ACTION_STOP),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) android.app.PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val n: Notification = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else @Suppress("DEPRECATION") Notification.Builder(this))
            .setContentTitle("SK Call — recording")
            .setContentText("Screen record ho rahi hai. Rokne ke liye tap karein.")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPi)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NID, n)
    }

    private fun toast(s: String) { main.post { try { Toast.makeText(applicationContext, s, Toast.LENGTH_SHORT).show() } catch (e: Exception) {} } }
}
