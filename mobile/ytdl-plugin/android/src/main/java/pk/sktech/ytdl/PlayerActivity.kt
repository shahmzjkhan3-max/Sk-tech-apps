package pk.sktech.ytdl

import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.util.Rational
import androidx.core.content.ContextCompat
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import java.util.Locale

/**
 * Full-screen video / audio player (Media3 ExoPlayer): MP4, MKV, WEBM, MOV, AVI, FLV, TS, 3GP,
 * MP3, M4A, AAC, OPUS, OGG, FLAC, WAV, AMR...
 * Top bar: picture size, audio language, captions (built-in tracks or a subtitle file, size),
 * sound effects (equalizer, bass, surround, loudness), speed.
 * Gestures: double-tap left / right = 10 s back / forward, slide sideways = seek, slide up/down
 * left = brightness, right = volume, press and hold = 2x speed until the finger is lifted.
 * Remembers where each file was stopped and asks to continue or start over.
 * If the phone cannot decode a file it closes with "unsupported" and the app converts it.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {
    private var player: ExoPlayer? = null
    private lateinit var view: PlayerView
    private lateinit var hint: TextView
    private lateinit var speedButton: Button
    private val ui = Handler(Looper.getMainLooper())
    private val hideHint = Runnable { hint.visibility = View.GONE }
    private val prefs by lazy { getSharedPreferences("sk_player", Context.MODE_PRIVATE) }
    private val resume by lazy { getSharedPreferences("sk_resume", Context.MODE_PRIVATE) }
    private lateinit var mediaUri: Uri
    private var subtitleUri: Uri? = null
    private var subtitleName = ""
    private var askedResume = false
    private var speed = 1f
    private var holdFast = false
    private lateinit var topBar: View
    private var inPip = false
    private var pipExitAt = 0L
    private var pipReceiver: BroadcastReceiver? = null

    // sound effects (kept so they can be changed and released)
    private var eq: Equalizer? = null
    private var bass: BassBoost? = null
    private var virt: Virtualizer? = null
    private var loud: LoudnessEnhancer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mediaUri = Uri.parse(intent.getStringExtra("uri") ?: return finish())
        val title = intent.getStringExtra("title") ?: ""
        val startAt = savedInstanceState?.getLong("pos") ?: -1L
        if (startAt >= 0) askedResume = true

        val renderers = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true) // try other decoders before giving up
        val p = ExoPlayer.Builder(this, renderers).build()
        player = p
        // remembered choices
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().apply {
            prefs.getString("audioLang", null)?.let { setPreferredAudioLanguage(it) }
            prefs.getString("textLang", null)?.let { setPreferredTextLanguage(it) }
            setTrackTypeDisabled(C.TRACK_TYPE_TEXT, prefs.getBoolean("captionsOff", false))
        }.build()

        view = PlayerView(this).apply {
            this.player = p
            keepScreenOn = true
            setShowNextButton(false); setShowPreviousButton(false)
            setShowSubtitleButton(true)
            setBackgroundColor(Color.BLACK)
            resizeMode = prefs.getInt("resize", AspectRatioFrameLayout.RESIZE_MODE_FIT)
        }
        styleCaptions()

        // ----- top bar: title + option buttons -----
        val label = TextView(this).apply {
            text = title; setTextColor(Color.WHITE); textSize = 15f; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(4f, 0f, 0f, Color.BLACK); setPadding(dp(14), 0, dp(14), dp(4))
        }
        // icon-only controls (no text labels); each still has a tooltip for a long-press
        speedButton = chip("⏩", "Speed") { speedDialog() }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(dp(8), 0, dp(8), 0)
            addView(chip("✕", "Band karein") { done(null) })
            addView(chip("⛶", "Size / aspect") { sizeDialog() })
            addView(chip("🗣", "Audio language") { audioDialog() })
            addView(chip("CC", "Captions") { captionDialog() })
            addView(chip("🎚", "Sound") { soundDialog() })
            addView(speedButton)
            addView(chip("⧉", "Mini player") { enterPip(manual = true) }.apply { setOnLongClickListener { pipSettingDialog(); true } })
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(10))
            // keep the controls below the status bar / notch when the bar is shown
            val basePadTop = dp(12)
            setOnApplyWindowInsetsListener { v, insets ->
                val t = if (Build.VERSION.SDK_INT >= 30)
                    insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()).top
                else insets.systemWindowInsetTop
                v.setPadding(v.paddingLeft, basePadTop + t, v.paddingRight, v.paddingBottom)
                insets
            }
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.argb(200, 0, 0, 0), Color.TRANSPARENT))
            addView(label)
            addView(HorizontalScrollView(this@PlayerActivity).apply { isHorizontalScrollBarEnabled = false; addView(buttons) })
        }
        topBar = top
        view.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v -> top.visibility = if (inPip) View.GONE else v })
        hint = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 20f; visibility = View.GONE; gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply { setColor(Color.argb(170, 0, 0, 0)); cornerRadius = dp(14).toFloat() }
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(top, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
            addView(hint, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        }
        setupGestures(p)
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
                if (subtitleUri != null && !unsupported) {
                    toast("That subtitle file could not be read"); subtitleUri = null; load(p.currentPosition); return
                }
                done(if (unsupported) "unsupported" else (error.message ?: error.errorCodeName))
            }

            override fun onTracksChanged(tracks: Tracks) {
                // a video or sound track the phone can't decode: offer conversion instead of silence / black screen
                for (type in listOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)) {
                    if (tracks.containsType(type) && !tracks.isTypeSupported(type)) { done("unsupported"); return }
                }
                // captions inside the file are not marked "show by default": turn the first one on
                // (unless the user switched captions off), so downloaded captions just appear
                if (!prefs.getBoolean("captionsOff", false) && tracks.containsType(C.TRACK_TYPE_TEXT) &&
                    !tracks.isTypeSelected(C.TRACK_TYPE_TEXT)) {
                    val g = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_TEXT && it.isSupported } ?: return
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0)).build()
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && !askedResume) { askedResume = true; askResume(p) }
                if (state == Player.STATE_ENDED) resume.edit().remove(key()).apply()
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) { applySound() }

            override fun onIsPlayingChanged(isPlaying: Boolean) { updatePip() }
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) { updatePip() }
        })
        load(if (startAt >= 0) startAt else 0)
        p.playWhenReady = true
        applySound()
    }

    private fun load(position: Long) {
        val p = player ?: return
        val item = MediaItem.Builder().setUri(mediaUri).apply {
            subtitleUri?.let { s ->
                setSubtitleConfigurations(listOf(
                    MediaItem.SubtitleConfiguration.Builder(s)
                        .setMimeType(subtitleMime(subtitleName))
                        .setLabel(subtitleName).setLanguage("und")
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
                ))
            }
        }.build()
        p.setMediaItem(item, position)
        p.prepare()
    }

    // ---------- continue where you stopped ----------
    private fun key() = "p:" + mediaUri.toString().takeLast(300)

    private fun askResume(p: ExoPlayer) {
        val saved = resume.getLong(key(), 0L)
        val dur = p.duration
        if (saved < 5_000 || (dur > 0 && saved > dur - 5_000)) return
        p.pause()
        AlertDialog.Builder(this)
            .setTitle("Continue watching?")
            .setMessage("You stopped at ${clock(saved)}${if (dur > 0) " of ${clock(dur)}" else ""}.")
            .setPositiveButton("▶ Continue from ${clock(saved)}") { _, _ -> p.seekTo(saved); p.play() }
            .setNegativeButton("⏮ Start over") { _, _ -> p.seekTo(0); p.play() }
            .setOnCancelListener { p.play() }
            .show()
    }

    private fun savePosition() {
        val p = player ?: return
        val pos = p.currentPosition
        val dur = p.duration
        if (p.playbackState == Player.STATE_ENDED || (dur > 0 && pos > dur - 5_000)) { resume.edit().remove(key()).apply(); return }
        if (pos > 5_000) resume.edit().putLong(key(), pos).apply()
        // keep the list small
        if (resume.all.size > 300) resume.edit().clear().putLong(key(), pos).apply()
    }

    // ---------- picture size ----------
    private fun sizeDialog() {
        val modes = listOf(
            "Fit to screen (whole picture)" to AspectRatioFrameLayout.RESIZE_MODE_FIT,
            "Fill / zoom (no black bars, edges cut)" to AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
            "Stretch to screen" to AspectRatioFrameLayout.RESIZE_MODE_FILL,
            "Fit width" to AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH,
            "Fit height" to AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT,
        )
        val now = modes.indexOfFirst { it.second == view.resizeMode }
        AlertDialog.Builder(this).setTitle("⛶ Picture size")
            .setSingleChoiceItems(modes.map { it.first }.toTypedArray(), now) { d, i ->
                view.resizeMode = modes[i].second
                prefs.edit().putInt("resize", modes[i].second).apply()
                d.dismiss()
            }.show()
    }

    // ---------- audio language ----------
    private class Choice(val label: String, val group: Tracks.Group?, val index: Int, val selected: Boolean)

    private fun choices(type: Int): List<Choice> {
        val p = player ?: return emptyList()
        val out = mutableListOf<Choice>()
        for (g in p.currentTracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val f = g.getTrackFormat(i)
                val lang = f.language?.takeIf { it != "und" }?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH).ifBlank { it } }
                val extra = when {
                    type == C.TRACK_TYPE_AUDIO && f.channelCount > 2 -> " · surround ${f.channelCount}ch"
                    type == C.TRACK_TYPE_AUDIO && f.channelCount == 2 -> " · stereo"
                    else -> ""
                }
                val name = listOfNotNull(f.label, lang).distinct().joinToString(" — ").ifBlank { "Track ${out.size + 1}" }
                out.add(Choice(name + extra, g, i, g.isTrackSelected(i)))
            }
        }
        return out
    }

    private fun audioDialog() {
        val list = choices(C.TRACK_TYPE_AUDIO)
        if (list.size <= 1) {
            AlertDialog.Builder(this).setTitle("🗣 Language")
                .setMessage(if (list.isEmpty()) "This file has no sound track." else "This video has only one language: ${list[0].label}.\n\nTip: when downloading, choose “Audio language → All languages” to get every language a video has.")
                .setPositiveButton("OK", null).show()
            return
        }
        AlertDialog.Builder(this).setTitle("🗣 Audio language")
            .setSingleChoiceItems(list.map { it.label }.toTypedArray(), list.indexOfFirst { it.selected }) { d, i ->
                val c = list[i]
                val p = player!!
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(c.group!!.mediaTrackGroup, c.index)).build()
                c.group.getTrackFormat(c.index).language?.let { prefs.edit().putString("audioLang", it).apply() }
                d.dismiss()
            }.show()
    }

    // ---------- captions ----------
    private fun captionDialog() {
        val p = player ?: return
        val list = choices(C.TRACK_TYPE_TEXT)
        val off = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val labels = mutableListOf("Off")
        labels += list.map { it.label }
        labels += listOf("📂 Load a subtitle file (SRT, VTT, ASS)…", "🔠 Caption size")
        val now = if (off) 0 else list.indexOfFirst { it.selected }.let { if (it < 0) -1 else it + 1 }
        AlertDialog.Builder(this).setTitle("CC Captions" + if (list.isEmpty()) " (none in this file)" else "")
            .setSingleChoiceItems(labels.toTypedArray(), now) { d, i ->
                d.dismiss()
                when {
                    i == 0 -> {
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                        prefs.edit().putBoolean("captionsOff", true).apply()
                    }
                    i <= list.size -> {
                        val c = list[i - 1]
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(TrackSelectionOverride(c.group!!.mediaTrackGroup, c.index)).build()
                        prefs.edit().putBoolean("captionsOff", false).apply()
                        c.group.getTrackFormat(c.index).language?.let { prefs.edit().putString("textLang", it).apply() }
                    }
                    i == list.size + 1 -> pickSubtitle()
                    else -> captionSizeDialog()
                }
            }.show()
    }

    private fun captionSizeDialog() {
        val sizes = arrayOf("Small", "Normal", "Large", "Extra large")
        val scales = floatArrayOf(0.8f, 1f, 1.3f, 1.7f)
        val now = scales.indexOfFirst { it == prefs.getFloat("capScale", 1f) }
        AlertDialog.Builder(this).setTitle("🔠 Caption size")
            .setSingleChoiceItems(sizes, now) { d, i -> prefs.edit().putFloat("capScale", scales[i]).apply(); styleCaptions(); d.dismiss() }
            .show()
    }

    /** White text on a dark box: readable on any picture. */
    private fun styleCaptions() {
        val sub: SubtitleView = view.subtitleView ?: return
        sub.setApplyEmbeddedStyles(false)
        sub.setStyle(CaptionStyleCompat(Color.WHITE, Color.argb(150, 0, 0, 0), Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, Typeface.DEFAULT_BOLD))
        sub.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * prefs.getFloat("capScale", 1f))
    }

    private fun pickSubtitle() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }
        try { startActivityForResult(i, PICK_SUB) } catch (e: Exception) { toast("No file picker found") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val u = data?.data
        if (requestCode != PICK_SUB || resultCode != RESULT_OK || u == null) return
        val name = try {
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (e: Exception) { null } ?: "subtitles.srt"
        if (subtitleMime(name) == null) { toast("Choose an .srt, .vtt, .ass or .ttml file"); return }
        subtitleUri = u; subtitleName = name
        val p = player ?: return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        prefs.edit().putBoolean("captionsOff", false).apply()
        load(p.currentPosition)
        p.play()
        toast("Captions: $name")
    }

    private fun subtitleMime(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
        "srt" -> MimeTypes.APPLICATION_SUBRIP
        "vtt", "webvtt" -> MimeTypes.TEXT_VTT
        "ass", "ssa" -> MimeTypes.TEXT_SSA
        "ttml", "xml", "dfxp" -> MimeTypes.APPLICATION_TTML
        else -> null
    }

    // ---------- sound effects ----------
    private fun applySound() {
        val sid = player?.audioSessionId ?: return
        if (sid == C.AUDIO_SESSION_ID_UNSET || sid == 0) return
        releaseSound()
        try {
            val preset = prefs.getInt("eqPreset", -1)
            if (preset >= 0) eq = Equalizer(0, sid).apply { if (preset < numberOfPresets) usePreset(preset.toShort()); enabled = true }
        } catch (e: Exception) { }
        try {
            val b = prefs.getInt("bass", 0)
            if (b > 0) bass = BassBoost(0, sid).apply { setStrength((b * 330).toShort()); enabled = true }
        } catch (e: Exception) { }
        try {
            if (prefs.getBoolean("surround", false)) virt = Virtualizer(0, sid).apply { setStrength(800); enabled = true }
        } catch (e: Exception) { }
        try {
            val l = prefs.getInt("boost", 0)
            if (l > 0) loud = LoudnessEnhancer(sid).apply { setTargetGain(l * 500); enabled = true }
        } catch (e: Exception) { }
    }

    private fun releaseSound() {
        listOf(eq, bass, virt, loud).forEach { try { it?.release() } catch (e: Exception) { } }
        eq = null; bass = null; virt = null; loud = null
    }

    private fun soundDialog() {
        val items = arrayOf(
            "🎼 Equalizer: " + presetName(prefs.getInt("eqPreset", -1)),
            "🥁 Bass boost: " + LEVELS[prefs.getInt("bass", 0)],
            "🎧 Surround (3D sound): " + if (prefs.getBoolean("surround", false)) "On" else "Off",
            "📢 Volume boost: " + LEVELS[prefs.getInt("boost", 0)],
            "↺ Reset all to normal",
        )
        AlertDialog.Builder(this).setTitle("🎚 Sound effects").setItems(items) { _, i ->
            when (i) {
                0 -> presetDialog()
                1 -> levelDialog("🥁 Bass boost", "bass")
                2 -> { prefs.edit().putBoolean("surround", !prefs.getBoolean("surround", false)).apply(); applySound(); soundDialog() }
                3 -> levelDialog("📢 Volume boost (careful with headphones)", "boost")
                4 -> { prefs.edit().putInt("eqPreset", -1).putInt("bass", 0).putBoolean("surround", false).putInt("boost", 0).apply(); applySound(); toast("Sound back to normal") }
            }
        }.show()
    }

    private fun presetNames(): List<String> = try {
        val sid = player?.audioSessionId ?: 0
        val e = Equalizer(0, sid)
        val names = (0 until e.numberOfPresets).map { e.getPresetName(it.toShort()) }
        e.release(); names
    } catch (e: Exception) { emptyList() }

    private fun presetName(i: Int) = if (i < 0) "Off (normal)" else presetNames().getOrNull(i) ?: "Off (normal)"

    private fun presetDialog() {
        val names = presetNames()
        if (names.isEmpty()) { toast("This phone does not offer an equalizer"); return }
        val all = listOf("Off (normal)") + names
        AlertDialog.Builder(this).setTitle("🎼 Equalizer")
            .setSingleChoiceItems(all.toTypedArray(), prefs.getInt("eqPreset", -1) + 1) { d, i ->
                prefs.edit().putInt("eqPreset", i - 1).apply(); applySound(); d.dismiss(); soundDialog()
            }.show()
    }

    private fun levelDialog(title: String, key: String) {
        AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(LEVELS, prefs.getInt(key, 0)) { d, i ->
                prefs.edit().putInt(key, i).apply(); applySound(); d.dismiss(); soundDialog()
            }.show()
    }

    // ---------- speed ----------
    private fun speedDialog() {
        val speeds = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f)
        AlertDialog.Builder(this).setTitle("⏩ Speed")
            .setSingleChoiceItems(speeds.map { fmt(it) + "x" + if (it == 1f) " (normal)" else "" }.toTypedArray(), speeds.indexOfFirst { it == speed }) { d, i ->
                setSpeed(speeds[i]); d.dismiss()
            }.show()
    }

    private fun setSpeed(s: Float) {
        speed = s
        player?.setPlaybackSpeed(s)
        // icon-only at normal speed; show the multiplier only when it is not 1x
        speedButton.text = if (s == 1f) "⏩" else "⏩${fmt(s)}x"
    }

    private fun fmt(f: Float) = if (f == f.toInt().toFloat()) f.toInt().toString() else f.toString()

    // ---------- touch gestures ----------
    private enum class Drag { NONE, SEEK, BRIGHTNESS, VOLUME }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupGestures(p: ExoPlayer) {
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

            // press and hold: 2x speed until the finger is lifted
            override fun onLongPress(e: MotionEvent) {
                if (drag != Drag.NONE || !p.isPlaying) return
                holdFast = true
                p.setPlaybackSpeed(2f)
                hint.text = "⏩⏩  2x"
                hint.visibility = View.VISIBLE
                ui.removeCallbacks(hideHint)
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (holdFast) return true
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
        detector.setIsLongpressEnabled(true)
        view.setOnTouchListener { _, ev ->
            detector.onTouchEvent(ev)
            if (ev.action == MotionEvent.ACTION_UP || ev.action == MotionEvent.ACTION_CANCEL) {
                if (holdFast) { holdFast = false; p.setPlaybackSpeed(speed); show("▶  ${fmt(speed)}x") }
                if (drag == Drag.SEEK) p.seekTo(target)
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
        savePosition()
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

    private fun chip(label: String, tip: String? = null, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 16f; isAllCaps = false; setTextColor(Color.WHITE)
        background = GradientDrawable().apply { setColor(Color.argb(120, 255, 255, 255)); cornerRadius = dp(20).toFloat() }
        minHeight = dp(40); minimumHeight = dp(40); minWidth = dp(44); minimumWidth = dp(44)
        gravity = Gravity.CENTER
        setPadding(dp(10), 0, dp(10), 0)
        if (tip != null) {
            contentDescription = tip
            if (Build.VERSION.SDK_INT >= 26) tooltipText = tip
            setOnLongClickListener { toast(tip); true }
        }
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, dp(40)).apply { marginEnd = dp(8) }
        setOnClickListener { onClick() }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putLong("pos", player?.currentPosition ?: 0L)
    }

    override fun onPause() {
        super.onPause()
        savePosition()
    }

    override fun onResume() {
        super.onResume()
        pipExitAt = 0
    }

    override fun onStop() {
        super.onStop()
        // the small window was closed with its ✕: stop and close the player
        if (inPip || System.currentTimeMillis() - pipExitAt < 1500) { done(null); return }
        player?.pause()
    }

    // ---------- small floating window (picture-in-picture) ----------
    private fun pipSupported() = Build.VERSION.SDK_INT >= 26 && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    private fun autoPip() = prefs.getBoolean("pip", true)
    private fun hasVideo() = (player?.videoSize?.width ?: 0) > 0

    private fun pipParams(): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < 26) return null
        val p = player ?: return null
        val playing = p.isPlaying
        fun act(icon: Int, title: String, code: Int) = RemoteAction(
            Icon.createWithResource(this, icon), title, title,
            PendingIntent.getBroadcast(this, code, Intent(PIP_ACTION).setPackage(packageName).putExtra("a", code),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        )
        val b = PictureInPictureParams.Builder().setActions(listOf(
            act(android.R.drawable.ic_media_rew, "Back 10 s", 1),
            if (playing) act(android.R.drawable.ic_media_pause, "Pause", 2) else act(android.R.drawable.ic_media_play, "Play", 2),
            act(android.R.drawable.ic_media_ff, "Forward 10 s", 3),
        ))
        val v = p.videoSize
        if (v.width > 0 && v.height > 0) {
            val r = (v.width * v.pixelWidthHeightRatio / v.height).coerceIn(0.42f, 2.38f)
            b.setAspectRatio(Rational((r * 1000).toInt(), 1000))
        }
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(playing && autoPip() && hasVideo()).setSeamlessResizeEnabled(true)
        return b.build()
    }

    private fun updatePip() {
        if (!pipSupported()) return
        try { pipParams()?.let { setPictureInPictureParams(it) } } catch (e: Exception) { }
    }

    private fun enterPip(manual: Boolean = false) {
        if (!pipSupported()) { if (manual) toast("This phone does not support the small video window"); return }
        if (!hasVideo()) { if (manual) toast("The small window is for videos"); return }
        try { pipParams()?.let { enterPictureInPictureMode(it) } } catch (e: Exception) {
            if (manual) toast("Allow “Picture-in-picture” for SK Downloader in phone Settings → Apps")
        }
    }

    private fun pipSettingDialog() {
        AlertDialog.Builder(this).setTitle("⧉ Small window")
            .setSingleChoiceItems(arrayOf("Open the small window when I press Home", "Only when I tap ⧉ Mini"), if (autoPip()) 0 else 1) { d, i ->
                prefs.edit().putBoolean("pip", i == 0).apply(); updatePip(); d.dismiss()
            }.show()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android 8-11 (12+ does this by itself through setAutoEnterEnabled)
        if (Build.VERSION.SDK_INT in 26..30 && autoPip() && player?.isPlaying == true) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        view.useController = !inPip
        if (inPip) {
            topBar.visibility = View.GONE; hint.visibility = View.GONE
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val p = player ?: return
                    when (i.getIntExtra("a", 0)) {
                        1 -> p.seekTo(maxOf(0L, p.currentPosition - 10_000))
                        2 -> if (p.isPlaying) p.pause() else p.play()
                        3 -> p.seekTo(minOf(duration(p), p.currentPosition + 10_000))
                    }
                    updatePip()
                }
            }
            ContextCompat.registerReceiver(this, r, IntentFilter(PIP_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
            pipReceiver = r
        } else {
            pipExitAt = System.currentTimeMillis()
            pipReceiver?.let { try { unregisterReceiver(it) } catch (e: Exception) { } }
            pipReceiver = null
            hideSystemBars()
        }
    }

    override fun onDestroy() {
        pipReceiver?.let { try { unregisterReceiver(it) } catch (e: Exception) { } }
        releaseSound()
        player?.release()
        player = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = done(null)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val PICK_SUB = 41
        private const val PIP_ACTION = "pk.sktech.ytdl.PIP"
        private val LEVELS = arrayOf("Off", "Low", "Medium", "High")
    }
}
