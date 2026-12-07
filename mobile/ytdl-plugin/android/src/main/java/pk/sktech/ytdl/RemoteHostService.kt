package pk.sktech.ytdl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Host mode: shares THIS phone's screen (and keeps SK Remote running) so your own other phone can
 * see and control it. A notification is always shown while this runs — Android requires it, and it
 * makes sure a phone can never be watched secretly.
 *
 * The network side and encryption are in RemoteHost; control (taps, typing) is RemoteInputService.
 */
class RemoteHostService : Service() {
    private var projection: MediaProjection? = null
    private var vdisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var host: RemoteHost? = null

    @Volatile private var latest: Bitmap? = null
    val frameSeq = AtomicLong(0)   // bumped on every new screen image
    var screenW = 0; private set
    var screenH = 0; private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { stopSelf(); return START_NOT_STICKY }
        startForeground(NOTIF_ID, notification("Starting…"))
        instance = this
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data = intent?.let { if (Build.VERSION.SDK_INT >= 33) it.getParcelableExtra("data", Intent::class.java) else @Suppress("DEPRECATION") it.getParcelableExtra("data") }
        if (code != 0 && data != null) startCapture(code, data)
        if (host == null) host = RemoteHost(applicationContext, this).also { it.start() }
        updateNotification(sessions = host?.sessionCount() ?: 0)
        return START_STICKY
    }

    private fun startCapture(code: Int, data: Intent) {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mgr.getMediaProjection(code, data) ?: return
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopCapture() }
        }, null)
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            dm.widthPixels = b.width(); dm.heightPixels = b.height()
            dm.densityDpi = resources.configuration.densityDpi
        } else {
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        }
        // capture at a sane size (half the real pixels is plenty and much lighter)
        var w = dm.widthPixels; var h = dm.heightPixels
        val cap = 1280
        if (maxOf(w, h) > cap) { val s = cap.toFloat() / maxOf(w, h); w = (w * s).toInt() / 2 * 2; h = (h * s).toInt() / 2 * 2 }
        screenW = w; screenH = h
        val ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        reader = ir
        ir.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try { latest = toBitmap(img); frameSeq.incrementAndGet() } catch (e: Exception) { } finally { img.close() }
        }, null)
        vdisplay = proj.createVirtualDisplay("sk-remote", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, ir.surface, null, null)
    }

    private fun toBitmap(img: Image): Bitmap {
        val plane = img.planes[0]
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val w = img.width; val h = img.height
        val rowPadding = rowStride - pixelStride * w
        val bmp = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(plane.buffer)
        return if (rowPadding == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, w, h)
    }

    /** Current screen as JPEG, shrunk to maxWidth. null only before the first frame. */
    fun encode(maxWidth: Int, quality: Int): ByteArray? {
        var b = latest ?: return null
        if (b.width > maxWidth) {
            val nh = (b.height.toLong() * maxWidth / b.width).toInt().coerceAtLeast(1)
            b = Bitmap.createScaledBitmap(b, maxWidth, nh, true)
        }
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(20, 95), out)
        return out.toByteArray()
    }

    private fun stopCapture() {
        stopAudioCapture()
        try { vdisplay?.release() } catch (e: Exception) {}
        try { reader?.close() } catch (e: Exception) {}
        try { projection?.stop() } catch (e: Exception) {}
        vdisplay = null; reader = null; projection = null; latest = null
    }

    // ---------------------------------------------------------------- audio (this phone's sound → viewer)
    // Captured with AudioPlaybackCapture (Android 10+): it grabs what apps are PLAYING (media/games),
    // NOT the microphone, and not DRM-protected audio. Frames fan out to every viewer that turned Sound on.
    val audioRate = 44100
    val audioChannels = 2
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private val audioListeners = CopyOnWriteArrayList<(ByteArray) -> Unit>()

    /** A viewer turned Sound on. Returns false if this phone can't capture audio (too old / no projection). */
    fun addAudioListener(l: (ByteArray) -> Unit): Boolean {
        if (Build.VERSION.SDK_INT < 29 || projection == null) return false
        audioListeners.add(l)
        if (audioListeners.size == 1) startAudioCapture()
        return audioRecord != null
    }

    fun removeAudioListener(l: (ByteArray) -> Unit) {
        audioListeners.remove(l)
        if (audioListeners.isEmpty()) stopAudioCapture()
    }

    private fun startAudioCapture() {
        if (Build.VERSION.SDK_INT < 29) return
        val proj = projection ?: return
        try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val mask = AudioFormat.CHANNEL_IN_STEREO
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(audioRate)
                .setChannelMask(mask)
                .build()
            val min = AudioRecord.getMinBufferSize(audioRate, mask, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(cfg)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(min, audioRate)) // ~0.25 s stereo
                .build()
            rec.startRecording()
            audioRecord = rec
            audioThread = Thread {
                val buf = ByteArray(3528) // ~20 ms of 44.1 kHz stereo 16-bit
                try {
                    while (audioThread === Thread.currentThread()) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n > 0) { val f = buf.copyOf(n); for (cb in audioListeners) try { cb(f) } catch (e: Exception) {} }
                        else if (n < 0) break
                    }
                } catch (e: Exception) {}
            }.apply { isDaemon = true; start() }
        } catch (e: Exception) { audioRecord = null }
    }

    private fun stopAudioCapture() {
        audioThread = null
        try { audioRecord?.stop() } catch (e: Exception) {}
        try { audioRecord?.release() } catch (e: Exception) {}
        audioRecord = null
    }

    fun updateNotification(sessions: Int) {
        val text = if (sessions > 0) "In use by your other phone ($sessions connected)" else "Ready — waiting for your other phone"
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, notification(text))
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "SK Remote (sharing this phone)", NotificationManager.IMPORTANCE_LOW))
        }
        val stop = PendingIntent.getService(this, 1, Intent(this, RemoteHostService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("SK Remote — this phone is shareable")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(0, "Stop sharing", stop).build())
            .build()
    }

    override fun onDestroy() {
        stopCapture()
        try { host?.stop() } catch (e: Exception) {}
        host = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile var instance: RemoteHostService? = null
        private const val NOTIF_ID = 4120
        private const val CHANNEL = "sk_remote_host"
        const val STOP = "pk.sktech.ytdl.STOP_HOST"

        fun start(ctx: Context, code: Int, data: Intent) {
            val i = Intent(ctx, RemoteHostService::class.java).putExtra("code", code).putExtra("data", data)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) { ctx.startService(Intent(ctx, RemoteHostService::class.java).setAction(STOP)) }
    }
}
