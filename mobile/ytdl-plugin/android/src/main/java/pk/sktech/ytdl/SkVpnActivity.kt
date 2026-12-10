package pk.sktech.ytdl

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * SK VPN screen. One app for both phones:
 *   - the away phone picks "Use VPN", pastes the pairing code once, then just taps ON/OFF.
 *   - the home phone picks "Home phone", shows a pairing code once, and stays available.
 * No other settings. The pairing code is the only secret and never leaves the two phones.
 */
class SkVpnActivity : Activity() {
    private val REQ_VPN = 7001
    private val REQ_NOTIF = 7002

    private fun prefOn(): Boolean = getSharedPreferences("skvpn", Context.MODE_PRIVATE).getBoolean("clientOn", false)
    private fun setPrefOn(on: Boolean) = getSharedPreferences("skvpn", Context.MODE_PRIVATE).edit().putBoolean("clientOn", on).apply()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        askNotifications()
        render()
    }

    override fun onResume() { super.onResume(); render() }

    private fun render() {
        val role = SkVpnStore.role(this)
        when (role) {
            "client" -> clientScreen()
            "host" -> hostScreen()
            else -> roleScreen()
        }
    }

    // ---- role chooser ----

    private fun roleScreen() {
        val root = column()
        root.addView(title("SK VPN"))
        root.addView(note("Pehli baar: ye phone kya karega?"))
        root.addView(bigButton("Main is phone par VPN chalaunga\n(safar / bahar wala phone)") {
            SkVpnStore.setRole(this, "client"); render()
        })
        root.addView(space(14))
        root.addView(bigButton("Ye ghar wala phone hai\n(VPN yahin se niklegi — Pakistan)") {
            SkVpnStore.setRole(this, "host"); render()
        })
        setContentView(wrap(root))
    }

    // ---- away phone ----

    private fun clientScreen() {
        val room = SkVpnStore.roomId(this)
        val root = column()
        root.addView(title("SK VPN"))

        if (room.isEmpty()) {
            root.addView(note("Ghar wale phone par jo pairing code bana hai, wo yahan likh kar 'Jorho' dabayein (sirf ek dafa)."))
            val field = EditText(this).apply {
                hint = "123456789-ABCD…"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#888888"))
            }
            root.addView(field)
            root.addView(bigButton("Jorho") {
                val parsed = SkVpnStore.parseCode(field.text.toString())
                if (parsed == null) { toast("Code theek nahi. Poora code daalein."); return@bigButton }
                SkVpnStore.setPairing(this, parsed.first, parsed.second)
                render()
            })
        } else {
            val on = prefOn()
            root.addView(note(if (on) "VPN CHALOO hai. Ab jo bhi app kholenge wo Pakistan se chalegi, aur aapki asli IP chhupi rahegi." else "VPN band hai. Chaloo karne ke liye neeche button dabayein."))
            root.addView(statusBig(if (on) "● CHALOO" else "○ BAND", if (on) "#34C759" else "#888888"))
            root.addView(space(10))
            root.addView(bigButton(if (on) "VPN BAND karein" else "VPN CHALOO karein") {
                if (on) stopClient() else startClient()
            })
            root.addView(space(18))
            root.addView(smallButton("Pairing code badlo") {
                SkVpnStore.setPairing(this, "", ""); setPrefOn(false); render()
            })
        }
        root.addView(space(10))
        root.addView(smallButton("Role badlo") { SkVpnStore.setRole(this, ""); render() })
        setContentView(wrap(root))
    }

    private fun startClient() {
        val prep = try { VpnService.prepare(this) } catch (e: Exception) { null }
        if (prep != null) startActivityForResult(prep, REQ_VPN)
        else onVpnAllowed()
    }

    private fun onVpnAllowed() {
        try {
            val svc = Intent(this, SkVpnService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc) else startService(svc)
            setPrefOn(true)
        } catch (e: Exception) { toast("VPN start nahi ho saki") }
        render()
    }

    private fun stopClient() {
        try { startService(Intent(this, SkVpnService::class.java).setAction(SkVpnService.ACTION_STOP)) } catch (e: Exception) {}
        setPrefOn(false); render()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            if (resultCode == Activity.RESULT_OK) onVpnAllowed()
            else toast("VPN ki ijaazat nahi di gayi")
        }
    }

    // ---- home phone ----

    private fun hostScreen() {
        val (room, secret) = SkVpnStore.makeHostPairing(this)
        val code = SkVpnStore.pairingCode(room, secret)
        val on = SkVpnStore.hostOn(this)
        val root = column()
        root.addView(title("SK VPN — Ghar wala phone"))
        root.addView(note("Ye code bahar wale phone mein ek dafa daalna hai. Phir yahan kuch nahi karna — bas phone on rahe."))
        root.addView(codeBox(code))
        root.addView(bigButton("Code copy karein") {
            try {
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("SK VPN", code))
                toast("Copy ho gaya")
            } catch (e: Exception) {}
        })
        root.addView(space(16))
        root.addView(statusBig(if (on) "● CHALOO" else "○ BAND", if (on) "#34C759" else "#888888"))
        root.addView(bigButton(if (on) "Host BAND karein" else "Host CHALOO karein") {
            if (on) stopHost() else startHost()
        })
        root.addView(space(10))
        root.addView(smallButton("Role badlo") { SkVpnStore.setRole(this, ""); render() })
        setContentView(wrap(root))
    }

    private fun startHost() {
        SkVpnStore.setHostOn(this, true)
        try {
            val svc = Intent(this, SkVpnHostService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc) else startService(svc)
        } catch (e: Exception) { toast("Host start nahi ho saki") }
        render()
    }

    private fun stopHost() {
        SkVpnStore.setHostOn(this, false)
        try { startService(Intent(this, SkVpnHostService::class.java).setAction(SkVpnHostService.ACTION_STOP)) } catch (e: Exception) {}
        render()
    }

    // ---- notifications permission ----

    private fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
                }
            } catch (e: Exception) {}
        }
    }

    // ---- tiny UI helpers (no XML) ----

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun wrap(inner: View): View {
        val sv = ScrollView(this)
        sv.setBackgroundColor(Color.parseColor("#0B0B0F"))
        sv.addView(inner, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return sv
    }

    private fun column(): LinearLayout {
        val l = LinearLayout(this)
        l.orientation = LinearLayout.VERTICAL
        l.setPadding(dp(22), dp(36), dp(22), dp(36))
        return l
    }

    private fun title(s: String): TextView = TextView(this).apply {
        text = s; setTextColor(Color.WHITE); textSize = 26f; setTypeface(typeface, Typeface.BOLD)
        setPadding(0, 0, 0, dp(16))
    }

    private fun note(s: String): TextView = TextView(this).apply {
        text = s; setTextColor(Color.parseColor("#C8C8D0")); textSize = 16f
        setPadding(0, 0, 0, dp(16))
    }

    private fun statusBig(s: String, color: String): TextView = TextView(this).apply {
        text = s; setTextColor(Color.parseColor(color)); textSize = 30f
        setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(8))
    }

    private fun codeBox(s: String): TextView = TextView(this).apply {
        text = s; setTextColor(Color.WHITE); textSize = 22f
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD); gravity = Gravity.CENTER
        setBackgroundColor(Color.parseColor("#1C1C24")); setPadding(dp(16), dp(20), dp(16), dp(20))
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(16); layoutParams = lp
    }

    private fun bigButton(s: String, onClick: () -> Unit): Button = Button(this).apply {
        text = s; textSize = 17f; setAllCaps(false)
        setTextColor(Color.WHITE); setBackgroundColor(Color.parseColor("#2563EB"))
        setPadding(dp(16), dp(18), dp(16), dp(18))
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(10); layoutParams = lp
        setOnClickListener { onClick() }
    }

    private fun smallButton(s: String, onClick: () -> Unit): Button = Button(this).apply {
        text = s; textSize = 14f; setAllCaps(false)
        setTextColor(Color.parseColor("#C8C8D0")); setBackgroundColor(Color.parseColor("#1C1C24"))
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(8); layoutParams = lp
        setOnClickListener { onClick() }
    }

    private fun space(h: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(h))
    }
}
