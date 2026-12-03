package pk.sktech.ytdl

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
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
 * gear button. If the phone cannot decode a file, it closes with "unsupported" and the app
 * offers to convert it with FFmpeg and play the converted copy.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {
    private var player: ExoPlayer? = null
    private var position = 0L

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
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(label, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
        }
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
