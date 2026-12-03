package pk.sktech.ytdl

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.os.Handler
import android.os.Looper
import android.graphics.drawable.GradientDrawable
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

/**
 * Full-screen video / audio player (Media3 ExoPlayer): MP4, MKV, WEBM, MOV, AVI, FLV, TS, 3GP,
 * MP3, M4A, AAC, OPUS, OGG, FLAC, WAV, AMR... Seek, speed, audio / subtitle tracks from the
 * gear button. Gestures: double-tap left / right = 10 s back / forward, slide left-right = seek,
 * slide up-down on the left = brightness, on the right = volume. If the phone cannot decode a file, it closes with "unsupported" and the app
 * offers to convert it with FFmpeg and play the converted copy.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {
    private var player: ExoPlayer? = null
    private var position = 0L
    private lateinit var hint: TextView
    private val ui = Handler(Looper.getMainLooper())
    private val hideHint = Runnable { hint.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        position = savedInstanceState?.getLong("pos") ?: 0L
        val uri = Uri.parse(intent.getStringExtra("uri") ?: return finish())
        val title = intent.getStringExtra("title") ?: ""

        val renderers = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true) // try other decoders before giving up
        val p = ExoPlayer.Builder(this, renderers).build()
        player = p
        val view = PlayerView(this).apply {
            this.player = p
            keepScreenOn = true
            setShowNextButton(false); setShowPreviousButton(false)
            setShowSubtitleButton(true)
            setBackgroundColor(Color.BLACK)
        }
        val label = TextView(this).apply {
            text = title; setTextColor(Color.WHITE); textSize = 15f; maxLines = 2
            setShadowLayer(4f, 0f, 0f, Color.BLACK); setPadding(dp(16), dp(14), dp(16), dp(10))
        }
        view.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v -> label.visibility = v })
        hint = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 20f; visibility = View.GONE
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply { setColor(Color.argb(170, 0, 0, 0)); cornerRadius = dp(14).toFloat() }
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(label, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
            addView(hint, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        }
        setupGestures(view, p)
        setContentView(root)
        hideSystemBars()

        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val unsupported = error.errorCode in listOf(
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FAILED,
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
                )
                done(if (unsupported) "unsupported" else (error.message ?: error.errorCodeName))
            }

            override fun onTracksChanged(tracks: Tracks) {
                // a video or sound track the phone can't decode: offer conversion instead of silence / black screen
                for (type in listOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)) {
                    if (tracks.containsType(type) && !tracks.isTypeSupported(type)) { done("unsupported"); return }
                }
            }
        })
        p.setMediaItem(MediaItem.fromUri(uri))
        p.prepare()
        if (position > 0) p.seekTo(position)
        p.playWhenReady = true
    }


    // ---------- touch gestures ----------
    private enum class Drag { NONE, SEEK, BRIGHTNESS, VOLUME }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupGestures(view: PlayerView, p: ExoPlayer) {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        var drag = Drag.NONE
        var startPos = 0L; var target = 0L
        var startVol = 0; var startBright = 0.5f
        var startX = 0f; var startY = 0f

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                drag = Drag.NONE
                startX = e.x; startY = e.y
                startPos = p.currentPosition
                startVol = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                startBright = window.attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                tapSkip = 0
                view.performClick() // show / hide the play controls
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val side = if (e.x < view.width / 2f) -1 else 1
                if (side != lastSide) tapSkip = 0
                lastSide = side
                tapSkip += 10_000
                val to = (p.currentPosition + side * 10_000).coerceIn(0, duration(p))
                p.seekTo(to)
                show(if (side < 0) "⏪  ${tapSkip / 1000} s" else "${tapSkip / 1000} s  ⏩")
                ui.removeCallbacks(resetTaps); ui.postDelayed(resetTaps, 900)
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                val totalX = e2.x - startX
                val totalY = e2.y - startY
                if (drag == Drag.NONE) {
                    drag = when {
                        Math.abs(totalX) > dp(24) && Math.abs(totalX) > Math.abs(totalY) -> Drag.SEEK
                        Math.abs(totalY) > dp(24) -> if (startX < view.width / 2f) Drag.BRIGHTNESS else Drag.VOLUME
                        else -> return true
                    }
                    if (drag == Drag.SEEK) view.hideController()
                }
                when (drag) {
                    Drag.SEEK -> {
                        // a full screen-width slide = 90 seconds
                        val delta = (totalX / view.width * 90_000).toLong()
                        target = (startPos + delta).coerceIn(0, duration(p))
                        val d = (target - startPos) / 1000
                        show("${if (d >= 0) "+" else "−"}${Math.abs(d)} s\n${clock(target)} / ${clock(duration(p))}")
                    }
                    Drag.VOLUME -> {
                        val v = (startVol - totalY / (view.height * 0.7f) * maxVol).toInt().coerceIn(0, maxVol)
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                        show("🔊  ${v * 100 / maxVol}%")
                    }
                    Drag.BRIGHTNESS -> {
                        val b = (startBright - totalY / (view.height * 0.7f)).coerceIn(0.02f, 1f)
                        window.attributes = window.attributes.apply { screenBrightness = b }
                        show("☀  ${(b * 100).toInt()}%")
                    }
                    Drag.NONE -> {}
                }
                return true
            }
        })
        view.setOnTouchListener { _, ev ->
            detector.onTouchEvent(ev)
            if ((ev.action == MotionEvent.ACTION_UP || ev.action == MotionEvent.ACTION_CANCEL) && drag == Drag.SEEK) {
                p.seekTo(target)
                drag = Drag.NONE
            }
            true
        }
    }

    private var tapSkip = 0L
    private var lastSide = 0
    private val resetTaps = Runnable { tapSkip = 0; lastSide = 0 }

    private fun show(text: String) {
        hint.text = text
        hint.gravity = Gravity.CENTER
        hint.visibility = View.VISIBLE
        ui.removeCallbacks(hideHint)
        ui.postDelayed(hideHint, 800)
    }

    private fun duration(p: ExoPlayer) = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE

    private fun clock(ms: Long): String {
        if (ms == Long.MAX_VALUE) return "--:--"
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    private fun done(error: String?) {
        setResult(RESULT_OK, Intent().apply { if (error != null) putExtra("error", error) })
        finish()
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putLong("pos", player?.currentPosition ?: 0L)
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = done(null)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
