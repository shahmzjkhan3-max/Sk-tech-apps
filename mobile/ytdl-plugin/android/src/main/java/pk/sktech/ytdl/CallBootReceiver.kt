package pk.sktech.ytdl

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Bring SK Call back "online for calls" after the phone reboots or the app updates — but only if the
 * user had it ON before. This is what lets a call still reach the phone even after a restart, without
 * the user having to open the app and flip the switch again.
 *
 * Best-effort: on some Android 14+ builds a microphone foreground service may not be allowed to start
 * straight from boot; CallService wraps startForeground in try/catch so this never crashes, and the
 * presence simply comes back the next time the user opens the app.
 */
class CallBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != "android.intent.action.MY_PACKAGE_REPLACED" &&
            action != "android.intent.action.QUICKBOOT_POWERON") return
        try {
            val ctx = context.applicationContext
            // Keep presence ON by default after a reboot or app update for any logged-in account —
            // unless the user explicitly turned "Available for calls" OFF. This is what makes calls
            // keep arriving after an update without the user re-toggling the switch.
            val userOff = ctx.getSharedPreferences("sk_remote_host", Context.MODE_PRIVATE).getBoolean("call_off_by_user", false)
            if (SkAccount(ctx).isLoggedIn() && !userOff) {
                CallService.ensureCallRoom(ctx)
                CallService.goOnline(ctx)
            }
        } catch (e: Exception) {}
    }
}
