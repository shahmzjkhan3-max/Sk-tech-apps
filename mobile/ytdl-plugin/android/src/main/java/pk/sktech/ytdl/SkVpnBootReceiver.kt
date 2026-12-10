package pk.sktech.ytdl

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Brings the home-phone exit back by itself after a reboot or an app update, so the wife's phone
 * never needs anything touched after the first pairing. The away (client) VPN is NOT auto-started —
 * Android requires the user to confirm a system VPN, so that one is turned on by hand.
 */
class SkVpnBootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        val a = intent?.action
        if (a != Intent.ACTION_BOOT_COMPLETED && a != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (SkVpnStore.role(ctx) == "host" && SkVpnStore.hostOn(ctx)) {
            val svc = Intent(ctx, SkVpnHostService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(svc) else ctx.startService(svc)
            } catch (e: Exception) {}
        }
    }
}
