package pk.sktech.ytdl

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import java.io.File

/**
 * If the app ever closes because of an error, the reason is saved on the phone (nothing is sent
 * anywhere). On the next start it is shown once with a "Copy" button so it can be passed on.
 */
object CrashReport {
    @Volatile private var installed = false

    private fun file(ctx: Context) = File(ctx.filesDir, "last_crash.txt")

    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val app = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val version = try { app.packageManager.getPackageInfo(app.packageName, 0).versionName } catch (x: Exception) { "?" }
                file(app).writeText("SK Downloader $version · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
                    "Thread: ${thread.name}\n\n" + android.util.Log.getStackTraceString(e).take(6000))
            } catch (x: Throwable) { }
            previous?.uncaughtException(thread, e)
        }
    }

    fun showIfAny(a: Activity) {
        val f = file(a)
        if (!f.exists()) return
        val text = try { f.readText() } catch (e: Exception) { "" }
        f.delete()
        if (text.isBlank()) return
        a.runOnUiThread {
            try {
                AlertDialog.Builder(a).setTitle("The app closed last time")
                    .setMessage("Sorry! Tap Copy and send this to get it fixed:\n\n" + text.take(1500))
                    .setPositiveButton("Copy") { _, _ ->
                        a.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("SK crash", text))
                        Toast.makeText(a, "Copied", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Close", null).show()
            } catch (e: Exception) { }
        }
    }
}
