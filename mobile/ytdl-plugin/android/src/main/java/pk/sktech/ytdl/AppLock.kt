package pk.sktech.ytdl

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent

/**
 * 🔒 App Lock — like WhatsApp's. When turned on, the app asks for the phone's own unlock
 * (fingerprint / face / PIN / pattern) every time it is opened or brought back from the background.
 *
 * It uses the device's built-in secure lock (KeyguardManager), so there is no separate password to
 * remember and the biometric/PIN never passes through this app. Incoming calls are NOT blocked by it,
 * so you can always answer. `unlocked` lives only in memory and resets whenever the app goes to the
 * background, so re-opening always re-asks.
 */
object AppLock {
    private const val PREFS = "sk_lock"

    /** In-memory: true only for the current foreground session; cleared when the app is backgrounded. */
    @Volatile var unlocked = false

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun enabled(c: Context) = p(c).getBoolean("on", false)
    fun setEnabled(c: Context, on: Boolean) = p(c).edit().putBoolean("on", on).apply()

    /** True only if the phone actually has a secure lock set (needed before App Lock can work). */
    fun deviceSecure(c: Context) =
        (c.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isDeviceSecure

    /** The system "confirm your lock" screen, or null if the phone has no secure lock right now. */
    fun intent(c: Context, title: String, desc: String): Intent? {
        val km = c.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return if (km.isDeviceSecure) km.createConfirmDeviceCredentialIntent(title, desc) else null
    }
}
