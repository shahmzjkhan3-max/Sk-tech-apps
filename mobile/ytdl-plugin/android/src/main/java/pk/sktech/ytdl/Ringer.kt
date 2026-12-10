package pk.sktech.ytdl

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * The phone's call sounds, kept at app scope so they ring even when the call screen is closed:
 *  • incoming()  — the loud default ringtone (looping) + a repeating vibrate, for a call coming in.
 *  • ringback()  — the soft "trring… trring…" the CALLER hears while the other phone rings.
 *  • stop()      — silence everything the moment the call connects, is declined, or ends.
 * Uses only the standard system ringtone/vibrator, so it never touches the user's sound settings.
 */
object Ringer {
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private var tone: ToneGenerator? = null
    private var audioMgr: AudioManager? = null
    private var savedAlarmVol = -1

    /**
     * SK Find "Play sound": ring THIS phone LOUDLY even if it is on silent / vibrate / DND.
     * Plays on the ALARM stream (which bypasses the ringer's silent mode), after raising the alarm
     * volume to max for the duration — the user's volume is restored by stop(). Used to locate a phone.
     */
    @Synchronized fun findAlarm(ctx: Context) {
        stop()
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioMgr = am
            savedAlarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM)
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (e: Exception) {}
        try {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(ctx, RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getActualDefaultRingtoneUri(ctx, RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(ctx, uri)?.apply {
                if (Build.VERSION.SDK_INT >= 21) audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)                       // ALARM ignores silent/vibrate
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                if (Build.VERSION.SDK_INT >= 28) try { isLooping = true } catch (e: Exception) {}
                play()
            }
        } catch (e: Exception) {}
        try {
            val v = if (Build.VERSION.SDK_INT >= 31)
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            else @Suppress("DEPRECATION") ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            vibrator = v
            val pattern = longArrayOf(0, 800, 500)
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pattern, 0))
            else @Suppress("DEPRECATION") v.vibrate(pattern, 0)
        } catch (e: Exception) {}
    }

    @Synchronized fun incoming(ctx: Context) {
        stop()
        try {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(ctx, RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(ctx, uri)?.apply {
                if (Build.VERSION.SDK_INT >= 21) audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                if (Build.VERSION.SDK_INT >= 28) try { isLooping = true } catch (e: Exception) {}
                play()
            }
        } catch (e: Exception) {}
        try {
            val v = if (Build.VERSION.SDK_INT >= 31)
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            else @Suppress("DEPRECATION") ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            vibrator = v
            val pattern = longArrayOf(0, 700, 900)   // buzz 0.7s, pause 0.9s, repeat
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pattern, 0))
            else @Suppress("DEPRECATION") v.vibrate(pattern, 0)
        } catch (e: Exception) {}
    }

    @Synchronized fun ringback(ctx: Context) {
        stop()
        try {
            tone = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 60).also {
                it.startTone(ToneGenerator.TONE_SUP_RINGTONE)   // standard ringback, repeats until stopped
            }
        } catch (e: Exception) {}
    }

    @Synchronized fun stop() {
        try { ringtone?.stop() } catch (e: Exception) {}
        ringtone = null
        try { vibrator?.cancel() } catch (e: Exception) {}
        vibrator = null
        try { tone?.stopTone(); tone?.release() } catch (e: Exception) {}
        tone = null
        // restore the user's alarm volume after a findAlarm()
        try { audioMgr?.let { if (savedAlarmVol >= 0) it.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVol, 0) } } catch (e: Exception) {}
        savedAlarmVol = -1; audioMgr = null
    }
}
