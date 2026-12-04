package pk.sktech.ytdl

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.DateUtils
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/** 🛡 Privacy Guard screen: which apps can use the camera / mic / location, special access, live alerts. */
class PrivacyActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private lateinit var list: LinearLayout
    private var showSystem = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashReport.install(applicationContext)
        showSystem = PrivacyGuard.prefs(this).getBoolean("system", false)
    }

    override fun onResume() {
        super.onResume()
        build() // again after coming back from Settings (a permission may have changed)
    }

    private fun build() {
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(24)) }
        list.addView(text("🛡 Privacy Guard", 22f, bold = true))
        list.addView(text("Which apps can use your camera, microphone and location — and an alert when one switches them on. " +
            "Tap an app to open its permission page and switch it off.", 14f, Color.LTGRAY).apply { setPadding(0, dp(4), 0, dp(12)) })

        // ---- live alerts
        val on = PrivacyGuard.enabled(this)
        list.addView(section("🔔 Live alerts"))
        list.addView(CheckBox(this).apply {
            text = "Alert me when any app turns on the camera or microphone"
            setTextColor(Color.WHITE); textSize = 15f; isChecked = on
            setOnCheckedChangeListener { _, v ->
                if (v) {
                    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
                    PrivacyGuard.start(this@PrivacyActivity); toast("🛡 Privacy Guard is on")
                } else { PrivacyGuard.stop(this@PrivacyActivity); toast("Privacy Guard is off") }
            }
        })
        if (!PrivacyGuard.hasUsageAccess(this)) {
            list.addView(text("To name the app in the alert (and show “last used”), SK Downloader needs “Usage access”. It stays on this phone.", 13f, Color.parseColor("#fbbf24")))
            list.addView(button("Allow Usage access") {
                try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:$packageName"))) }
                catch (e: Exception) { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
            })
        }
        list.addView(text("Android itself also shows a small green dot at the top when the camera or mic is in use. " +
            "Location has no live signal for other apps — so check the “Always” list below.", 12f, Color.GRAY).apply { setPadding(0, dp(6), 0, 0) })

        // ---- quick system pages
        list.addView(section("⚙ Phone settings"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        row.addView(button("📊 Android privacy dashboard (last 24 h)") { openDashboard() })
        row.addView(button("📍 Location on / off") { open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) })
        row.addView(button("🔐 All app permissions") { openPermissionManager() })
        list.addView(row)
        list.addView(text("Tip: pull down the quick settings — on Android 12+ there are “Camera access” and “Microphone access” switches that block them for EVERY app at once.", 12f, Color.GRAY))

        // ---- recent alerts
        val log = PrivacyGuard.log(this)
        if (log.length() > 0) {
            list.addView(section("🕘 Recent alerts"))
            for (i in 0 until minOf(log.length(), 15)) {
                val e = log.getJSONObject(i)
                val pkg = e.optString("pkg")
                val who = e.optString("name").ifEmpty { "an app" }
                val ago = DateUtils.getRelativeTimeSpanString(e.optLong("t"), System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                list.addView(row("${if (e.optString("what") == "camera") "📷" else "🎤"} $who", "used the ${e.optString("what")} · $ago", null) {
                    if (pkg.isNotEmpty()) open(PrivacyGuard.appSettings(pkg))
                })
            }
            list.addView(button("Clear alert list", Color.parseColor("#334155")) { PrivacyGuard.clearLog(this); build() })
            val trusted = PrivacyGuard.trusted(this)
            if (trusted.isNotEmpty()) list.addView(button("Apps marked “It's me” (${trusted.size}) — alert again", Color.parseColor("#334155")) {
                trusted.forEach { PrivacyGuard.trust(this, it, false) }; build()
            })
        }

        // ---- app lists (loaded in the background)
        list.addView(section("📱 Apps with access"))
        list.addView(CheckBox(this).apply {
            text = "Also show system apps"; setTextColor(Color.LTGRAY); isChecked = showSystem
            setOnCheckedChangeListener { _, v -> showSystem = v; PrivacyGuard.prefs(this@PrivacyActivity).edit().putBoolean("system", v).apply(); build() }
        })
        val holder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        holder.addView(text("Checking apps…", 14f, Color.LTGRAY))
        list.addView(holder)
        list.addView(button("Close", Color.parseColor("#334155")) { finish() }.apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(18)
        })

        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0f172a")); addView(list) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars()); v.setPadding(b.left, b.top, b.right, b.bottom)
            } else @Suppress("DEPRECATION") v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            insets
        }
        setContentView(scroll)

        val sys = showSystem
        bg.execute {
            val apps = try { PrivacyGuard.scan(this, sys) } catch (e: Exception) { emptyList() }
            val special = try { PrivacyGuard.specialAccess(this) } catch (e: Exception) { emptyList() }
            main.post { if (!isFinishing) fill(holder, apps, special) }
        }
    }

    private fun fill(holder: LinearLayout, apps: List<PrivacyGuard.AppRisk>, special: List<Triple<String, String, String>>) {
        holder.removeAllViews()
        val always = apps.count { it.locationAlways }
        holder.addView(text("${apps.size} apps · 📷 ${apps.count { it.camera }} camera · 🎤 ${apps.count { it.mic }} mic · 📍 ${apps.count { it.location }} location" +
            (if (always > 0) " ($always ALWAYS)" else ""), 14f, Color.LTGRAY).apply { setPadding(0, 0, 0, dp(8)) })
        if (special.isNotEmpty()) {
            holder.addView(text("⚠ Special access — check these first (spy apps use them)", 15f, Color.parseColor("#f87171"), bold = true))
            for ((pkg, name, what) in special) holder.addView(row(name, what, pkg, Color.parseColor("#3f1d1d")) {
                askSpecial(pkg, name, what)
            })
        }
        for (a in apps) {
            val tags = listOfNotNull(
                if (a.camera) "📷 Camera" else null, if (a.mic) "🎤 Mic" else null,
                if (a.locationAlways) "📍 Location ALWAYS" else if (a.location) "📍 Location (while using)" else null,
            ).joinToString(" · ")
            val used = if (a.lastUsed > 0) " · used " + DateUtils.getRelativeTimeSpanString(a.lastUsed, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                else if (PrivacyGuard.hasUsageAccess(this)) " · not used for 2 weeks — remove it?" else ""
            val bgColor = if (a.locationAlways || (a.mic && a.camera)) Color.parseColor("#3b2a12") else Color.parseColor("#1e293b")
            holder.addView(row(a.name + if (a.system) "  (system)" else "", tags + used, a.pkg, bgColor) { askApp(a) })
        }
        if (apps.isEmpty()) holder.addView(text("No app has camera, microphone or location access. 👍", 14f, Color.LTGRAY))
    }

    private fun askApp(a: PrivacyGuard.AppRisk) {
        val items = mutableListOf("🚫 Turn off camera / mic / location (permission page)" to { open(PrivacyGuard.appSettings(a.pkg)) })
        if (!a.system) items.add("🗑 Uninstall this app" to { open(Intent(Intent.ACTION_DELETE, Uri.parse("package:${a.pkg}"))) })
        dlg().setTitle(a.name).setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.setNegativeButton("Close", null).show()
    }

    private fun askSpecial(pkg: String, name: String, what: String) {
        val page = when {
            what.contains("Accessibility") -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            what.contains("notifications") -> Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
            else -> Intent().setClassName("com.android.settings", "com.android.settings.DeviceAdminSettings")
        }
        dlg().setTitle(name).setMessage("$what.\n\nIf you did not set this up yourself, switch it off — and uninstall the app if you do not know it.")
            .setPositiveButton("Switch off") { _, _ -> open(page, PrivacyGuard.appSettings(pkg)) }
            .setNeutralButton("App page") { _, _ -> open(PrivacyGuard.appSettings(pkg)) }
            .setNegativeButton("Close", null).show()
    }

    private fun openDashboard() {
        if (Build.VERSION.SDK_INT >= 31 && open(Intent("android.intent.action.REVIEW_PERMISSION_USAGE"), null, quiet = true)) return
        open(Intent(Settings.ACTION_PRIVACY_SETTINGS), Intent(Settings.ACTION_SETTINGS))
    }

    private fun openPermissionManager() {
        if (open(Intent("android.intent.action.MANAGE_PERMISSIONS"), null, quiet = true)) return
        open(Intent(Settings.ACTION_PRIVACY_SETTINGS), Intent(Settings.ACTION_SETTINGS))
    }

    private fun open(i: Intent, fallback: Intent? = null, quiet: Boolean = false): Boolean = try {
        startActivity(i); true
    } catch (e: Exception) {
        if (fallback != null) try { startActivity(fallback); true } catch (x: Exception) { if (!quiet) toast("This phone does not have that page"); false }
        else { if (!quiet) toast("This phone does not have that page"); false }
    }

    // ---------------------------------------------------------------- small UI helpers
    private fun dlg() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    private fun text(s: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun section(s: String) = text(s, 17f, bold = true).apply { setPadding(0, dp(18), 0, dp(6)) }
    private fun button(label: String, color: Int = Color.parseColor("#0284c7"), onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 15f; setTextColor(Color.WHITE)
        background = GradientDrawable().apply { setColor(color); cornerRadius = dp(12).toFloat() }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
        setOnClickListener { onClick() }
    }
    private fun row(title: String, sub: String, pkg: String?, color: Int = Color.parseColor("#1e293b"), onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GradientDrawable().apply { setColor(color); cornerRadius = dp(12).toFloat() }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        if (pkg != null) try {
            addView(ImageView(context).apply { setImageDrawable(packageManager.getApplicationIcon(pkg)) },
                LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(12); gravity = android.view.Gravity.CENTER_VERTICAL })
        } catch (e: Exception) { }
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(title, 15f, bold = true)); addView(text(sub, 13f, Color.LTGRAY))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        isClickable = true; setOnClickListener { onClick() }
    }
}
