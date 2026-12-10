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
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.view.Surface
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
    private var outFile: File? = null                 // legacy (API < 29) file target
    private var pendingUri: android.net.Uri? = null   // MediaStore target (API 29+) in Download/SK Downloader
    private var pfd: android.os.ParcelFileDescriptor? = null
    private var startedAt = 0L
    private val main = Handler(Looper.getMainLooper())

    // ---- call-audio mix recorder (MediaCodec video + AAC audio → MediaMuxer) ----
    // Used while a call is live so BOTH voices are taken from the call's clean PCM (no loudspeaker echo).
    private val MIX_RATE = 16000
    private var mixVenc: MediaCodec? = null
    private var mixAenc: MediaCodec? = null
    private var mixMuxer: MediaMuxer? = null
    private var mixSurface: Surface? = null
    private var mixVideoTrack = -1
    private var mixAudioTrack = -1
    @Volatile private var mixMuxerStarted = false
    private val mixLock = Any()
    @Volatile private var mixing = false
    @Volatile private var mixStartNs = 0L
    private var mixThread: Thread? = null
    private var mixVideoDrain: Thread? = null
    private var mixAudioDrain: Thread? = null
    private var mixDrainLatch: java.util.concurrent.CountDownLatch? = null
    private val mineFifo = PcmFifo(16000 * 2)   // our mic PCM, ~1 s ring
    private val farFifo = PcmFifo(16000 * 2)    // far party PCM, ~1 s ring

    /** Tiny 16-bit-aligned PCM FIFO; drops the oldest samples (in pairs) when it overflows. */
    private class PcmFifo(cap: Int) {
        private val buf = ByteArray(cap)
        private var head = 0
        private var size = 0
        @Synchronized fun write(d: ByteArray) {
            val n = d.size
            if (n <= 0) return
            if (n >= buf.size) {   // bigger than the ring: keep only the newest cap bytes
                head = 0; size = 0
                for (k in (n - buf.size) until n) { buf[size] = d[k]; size++ }
                return
            }
            var over = size + n - buf.size
            if (over > 0) { if (over % 2 == 1) over++; head = (head + over) % buf.size; size -= over }
            for (b in d) { buf[(head + size) % buf.size] = b; size++ }
        }
        @Synchronized fun read(out: ByteArray) {
            var i = 0
            while (i < out.size && size > 0) { out[i] = buf[head]; head = (head + 1) % buf.size; size--; i++ }
            while (i < out.size) { out[i] = 0; i++ }   // zero-fill underflow (keeps real-time)
        }
        @Synchronized fun clear() { head = 0; size = 0 }
    }

    private fun callActive(): Boolean = try { CallManager.get(this).inCall } catch (e: Exception) { false }

    /** Open (or re-open) the output target: Download/SK Downloader on this phone only — nothing leaves the
     *  device. Returns the thing to pass to MediaRecorder.setOutputFile (a FileDescriptor or a path). */
    private fun openOutput(stamp: String): Any {
        if (Build.VERSION.SDK_INT >= 29) {
            try { pfd?.close() } catch (e: Exception) {}
            if (pendingUri == null) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "SKCall-$stamp.mp4")
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/SK Downloader")
                    put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
                }
                pendingUri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore insert failed")
            }
            pfd = contentResolver.openFileDescriptor(pendingUri!!, "w") ?: throw IllegalStateException("open fd failed")
            return pfd!!.fileDescriptor
        } else {
            val dir = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "SK Downloader")
            dir.mkdirs()
            val f = File(dir, "SKCall-$stamp.mp4"); outFile = f
            return f.absolutePath
        }
    }
    private fun applyOutput(rec: MediaRecorder, target: Any) {
        if (target is java.io.FileDescriptor) rec.setOutputFile(target) else rec.setOutputFile(target as String)
    }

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

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

        // During a live SK call, record BOTH voices straight from the call's own CLEAN decoded PCM
        // (our mic + the far party), mixed and muxed with the screen video. This avoids the microphone
        // catching the far party's voice off the loudspeaker — that acoustic path is what put echo /
        // "barbarahat" on the far voice in recordings, and it also means the far voice records on any
        // route (earpiece / earbuds), not only on loudspeaker. Falls back to the mic recorder on any error.
        if (Build.VERSION.SDK_INT >= 26 && callActive()) {
            try { beginCallMix(mpm, w, h, dpi, stamp); return }
            catch (e: Exception) {
                teardownMix()
                try { pfd?.close() } catch (x: Exception) {}
                pfd = null; pendingUri = null; outFile = null
            }
        }

        var target = openOutput(stamp)

        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
        // IMPORTANT: set audio source (if any) BEFORE video source, and encoders AFTER output format.
        var micOk = wantMic
        if (micOk) { try { rec.setAudioSource(MediaRecorder.AudioSource.MIC) } catch (e: Exception) { micOk = false } }
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        applyOutput(rec, target)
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
                target = openOutput(stamp)   // re-open a fresh fd/file for the second recorder
                val r2 = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
                r2.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                r2.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                applyOutput(r2, target)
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
        startedAt = System.currentTimeMillis()
        toast("● Recording shuru")
    }

    private fun finishRecording(userStopped: Boolean) {
        if (!recording && recorder == null) return
        val uri = pendingUri
        val f = outFile
        cleanup()
        try {
            if (Build.VERSION.SDK_INT >= 29 && uri != null) {
                // mark the file visible in Download/SK Downloader (it was IS_PENDING while recording)
                val values = android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) }
                contentResolver.update(uri, values, null, null)
                lastFile = uri.toString()
                toast("✔ Recording save: Download/SK Downloader")
            } else if (f != null && f.exists() && f.length() > 0) {
                lastFile = f.absolutePath
                try { android.media.MediaScannerConnection.scanFile(applicationContext, arrayOf(f.absolutePath), arrayOf("video/mp4"), null) } catch (e: Exception) {}
                toast("✔ Recording save: Download/SK Downloader/${f.name}")
            } else if (userStopped) toast("Recording save na hui")
        } catch (e: Exception) { if (userStopped) toast("Recording save na hui") }
        pendingUri = null
    }

    private fun cleanup() {
        recording = false
        teardownMix()   // no-op unless the call-audio mix recorder is running; finalizes its muxer first
        try { recorder?.stop() } catch (e: Exception) {}
        try { recorder?.reset() } catch (e: Exception) {}
        try { recorder?.release() } catch (e: Exception) {}
        recorder = null
        try { display?.release() } catch (e: Exception) {}
        display = null
        try { projection?.stop() } catch (e: Exception) {}
        projection = null
        try { pfd?.close() } catch (e: Exception) {}
        pfd = null
    }

    override fun onDestroy() { cleanup(); super.onDestroy() }

    /** Record the screen with BOTH call voices mixed in from the live call's clean PCM. API 26+. */
    @android.annotation.TargetApi(26)
    private fun beginCallMix(mpm: MediaProjectionManager, w: Int, h: Int, dpi: Int, stamp: String) {
        val data = grantData ?: throw IllegalStateException("no projection grant")
        val target = openOutput(stamp)

        // video encoder fed by the screen (VirtualDisplay → input surface)
        val vfmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 24)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val venc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        venc.configure(vfmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = venc.createInputSurface()
        venc.start()
        mixVenc = venc; mixSurface = surface

        // audio encoder fed by the mixed 16 kHz mono PCM (our mic + far party)
        val afmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, MIX_RATE, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val aenc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        aenc.configure(afmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aenc.start()
        mixAenc = aenc

        mixMuxer = if (target is java.io.FileDescriptor)
            MediaMuxer(target, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        else MediaMuxer(target as String, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        mixVideoTrack = -1; mixAudioTrack = -1; mixMuxerStarted = false

        projection = mpm.getMediaProjection(grantCode, data) ?: throw IllegalStateException("projection denied")
        projection!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { finishRecording(false) }
        }, main)
        display = projection!!.createVirtualDisplay(
            "SKCallRec", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)

        mineFifo.clear(); farFifo.clear()
        mixStartNs = System.nanoTime()
        mixing = true
        mixDrainLatch = java.util.concurrent.CountDownLatch(2)
        // tap the live call's clean PCM straight into the two FIFOs
        CallSession.recTap = { pcm, mine -> if (mixing) (if (mine) mineFifo else farFifo).write(pcm) }

        mixVideoDrain = Thread { drainVideo() }.apply { isDaemon = true; start() }
        mixAudioDrain = Thread { drainAudio() }.apply { isDaemon = true; start() }
        mixThread = Thread { mixLoop() }.apply { isDaemon = true; start() }

        recording = true
        startedAt = System.currentTimeMillis()
        toast("● Recording shuru (call awaaz saaf)")
    }

    /** Pull ~20 ms frames from both FIFOs, sum them (clipped), and push into the AAC encoder in real time. */
    private fun mixLoop() {
        val frameBytes = MIX_RATE / 50 * 2   // 20 ms @ 16 kHz mono 16-bit = 640 bytes
        val mb = ByteArray(frameBytes); val fb = ByteArray(frameBytes); val out = ByteArray(frameBytes)
        var frameIndex = 0L
        try {
            while (mixing) {
                mineFifo.read(mb); farFifo.read(fb)
                var i = 0
                while (i + 1 < frameBytes) {
                    val a = (mb[i].toInt() and 0xFF) or (mb[i + 1].toInt() shl 8)
                    val b = (fb[i].toInt() and 0xFF) or (fb[i + 1].toInt() shl 8)
                    var s = a + b
                    if (s > 32767) s = 32767 else if (s < -32768) s = -32768
                    out[i] = (s and 0xFF).toByte(); out[i + 1] = ((s shr 8) and 0xFF).toByte()
                    i += 2
                }
                // PTS in the SAME timebase as the video surface frames (System.nanoTime / CLOCK_MONOTONIC),
                // absolute — not rebased — so audio and video stay in sync in the muxed file.
                feedAudio(out, frameBytes, System.nanoTime() / 1000, false)
                frameIndex++
                val targetNs = mixStartNs + frameIndex * 20_000_000L
                val sleepMs = (targetNs - System.nanoTime()) / 1_000_000L
                if (sleepMs in 1..40) try { Thread.sleep(sleepMs) } catch (e: InterruptedException) { break }
            }
        } catch (e: Exception) {}
        try { feedAudio(ByteArray(0), 0, System.nanoTime() / 1000, true) } catch (e: Exception) {}
    }

    private fun feedAudio(data: ByteArray, len: Int, ptsUs: Long, eos: Boolean) {
        val aenc = mixAenc ?: return
        val idx = try { aenc.dequeueInputBuffer(10_000) } catch (e: Exception) { return }
        if (idx < 0) return    // no free input buffer → skip this 20 ms (stays real-time)
        val ib = try { aenc.getInputBuffer(idx) } catch (e: Exception) { return } ?: return
        ib.clear()
        if (len > 0) ib.put(data, 0, len)
        try {
            aenc.queueInputBuffer(idx, 0, len, ptsUs,
                if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
        } catch (e: Exception) {}
    }

    private fun drainVideo() {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val venc = mixVenc ?: break
                val idx = try { venc.dequeueOutputBuffer(info, 15_000) } catch (e: Exception) { break }
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { addTrack(true, venc.outputFormat) }
                else if (idx >= 0) {
                    val buf = try { venc.getOutputBuffer(idx) } catch (e: Exception) { null }
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && mixMuxerStarted) {
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        synchronized(mixLock) { try { mixMuxer?.writeSampleData(mixVideoTrack, buf, info) } catch (e: Exception) {} }
                    }
                    try { venc.releaseOutputBuffer(idx, false) } catch (e: Exception) {}
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        } catch (e: Exception) {}
        mixDrainLatch?.countDown()
    }

    private fun drainAudio() {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val aenc = mixAenc ?: break
                val idx = try { aenc.dequeueOutputBuffer(info, 15_000) } catch (e: Exception) { break }
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { addTrack(false, aenc.outputFormat) }
                else if (idx >= 0) {
                    val buf = try { aenc.getOutputBuffer(idx) } catch (e: Exception) { null }
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && mixMuxerStarted) {
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        synchronized(mixLock) { try { mixMuxer?.writeSampleData(mixAudioTrack, buf, info) } catch (e: Exception) {} }
                    }
                    try { aenc.releaseOutputBuffer(idx, false) } catch (e: Exception) {}
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        } catch (e: Exception) {}
        mixDrainLatch?.countDown()
    }

    /** Add a track to the muxer; start the muxer once BOTH video and audio tracks are present. */
    private fun addTrack(video: Boolean, fmt: MediaFormat) {
        synchronized(mixLock) {
            val mux = mixMuxer ?: return
            try {
                if (video) { if (mixVideoTrack < 0) mixVideoTrack = mux.addTrack(fmt) }
                else { if (mixAudioTrack < 0) mixAudioTrack = mux.addTrack(fmt) }
                if (!mixMuxerStarted && mixVideoTrack >= 0 && mixAudioTrack >= 0) {
                    mux.start(); mixMuxerStarted = true
                }
            } catch (e: Exception) {}
        }
    }

    /** Stop the mix recorder cleanly (flush encoders, finalize the muxer). Safe to call when inactive. */
    private fun teardownMix() {
        if (!mixing && mixMuxer == null && mixVenc == null && mixAenc == null) return
        mixing = false
        CallSession.recTap = null
        try { display?.release() } catch (e: Exception) {}
        display = null
        try { projection?.stop() } catch (e: Exception) {}
        projection = null
        try { mixThread?.join(1500) } catch (e: Exception) {}
        try { mixVenc?.signalEndOfInputStream() } catch (e: Exception) {}
        try { mixDrainLatch?.await(2500, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (e: Exception) {}
        try { mixVideoDrain?.join(800) } catch (e: Exception) {}
        try { mixAudioDrain?.join(800) } catch (e: Exception) {}
        try { mixVenc?.stop() } catch (e: Exception) {}
        try { mixVenc?.release() } catch (e: Exception) {}
        try { mixAenc?.stop() } catch (e: Exception) {}
        try { mixAenc?.release() } catch (e: Exception) {}
        try { if (mixMuxerStarted) mixMuxer?.stop() } catch (e: Exception) {}
        try { mixMuxer?.release() } catch (e: Exception) {}
        try { mixSurface?.release() } catch (e: Exception) {}
        mixVenc = null; mixAenc = null; mixMuxer = null; mixSurface = null
        mixThread = null; mixVideoDrain = null; mixAudioDrain = null; mixDrainLatch = null
        mixVideoTrack = -1; mixAudioTrack = -1; mixMuxerStarted = false
        mineFifo.clear(); farFifo.clear()
    }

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
            .setContentTitle("● SK Call — recording")
            .setContentText("Screen record ho rahi hai → Download/SK Downloader. Rokne ke liye Stop.")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .setUsesChronometer(true)      // live elapsed timer in the notification
            .setWhen(System.currentTimeMillis())
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPi)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NID, n)
    }

    private fun toast(s: String) { main.post { try { Toast.makeText(applicationContext, s, Toast.LENGTH_SHORT).show() } catch (e: Exception) {} } }
}
