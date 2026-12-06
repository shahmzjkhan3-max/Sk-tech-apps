package pk.sktech.ytdl

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/**
 * 📍 SK Find Me — a private, end-to-end-encrypted "find my family" map. Everyone in the family types
 * the same email + group password once; their phones then share live location with each other only,
 * encrypted so the service cannot read it. Live (pushed, never polled) so there is no lag or stale
 * dot. Consensual by design: a phone only appears when its owner turns sharing on.
 */
class FindActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var listView: LinearLayout? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!LocationService.isConfigured(this)) setupScreen() else mapScreen()
    }

    override fun onDestroy() { LocBus.listener = null; super.onDestroy() }

    // =============================================================== setup
    private fun setupScreen() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0b1220")); setPadding(dp(20), dp(24), dp(20), dp(20)) }
        root.addView(tv("📍 SK Find Me", 24f, bold = true))
        root.addView(tv("Apne gharane ke devices ko ek private, encrypted map par dekhein. Har device par yahi email aur group password daalein — sab ek group mein aa jayenge. Data sirf aapke beech encrypted rahega (Google ki tarah leak nahi).", 14f, Color.LTGRAY).apply { setPadding(0, dp(6), 0, dp(16)) })
        val email = EditText(this).apply { hint = "Email (group ki pehchaan)"; setText(LocationService.prefs(this@FindActivity).getString("email", "")); inputType = InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS or InputType.TYPE_CLASS_TEXT; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE) }
        val pw = EditText(this).apply { hint = "Group password (sab same rakhein)"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE) }
        val nameE = EditText(this).apply { hint = "Is device ka naam (e.g. Abba, Ammi, Ali)"; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE) }
        root.addView(email); root.addView(pw); root.addView(nameE)
        root.addView(bigBtn("Start", "#2563eb") {
            val e = email.text.toString().trim(); val p = pw.text.toString()
            if (e.length < 3 || p.length < 4) { toast("Email aur kam az kam 4 character ka password daalein"); return@bigBtn }
            LocationService.setCreds(this, e, p)
            LocationService.prefs(this).edit().putString("my_name", nameE.text.toString().trim().ifBlank { null }).apply()
            requestLocThenStart()
            mapScreen()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        setContentView(root)
    }

    // =============================================================== map
    private fun mapScreen() {
        requestLocThenStart()
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0b1220")) }
        val w = WebView(this).apply {
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true
            setBackgroundColor(Color.parseColor("#0b1220"))
            loadDataWithBaseURL("https://skfind.local/", MAP_HTML, "text/html", "utf-8", null)
        }
        web = w
        root.addView(w, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Color.argb(220, 11, 18, 32)); setPadding(dp(10), dp(8), dp(10), dp(8)) }
        bar.addView(tv("📍 Find Me", 18f, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val shareBtn = Button(this)
        fun paintShare() { shareBtn.text = if (LocationService.isSharing(this)) "📡 Sharing: On" else "🚫 Sharing: Off" }
        shareBtn.setTextColor(Color.WHITE); shareBtn.isAllCaps = false
        shareBtn.setOnClickListener {
            val on = !LocationService.isSharing(this); LocationService.setSharing(this, on); paintShare()
            toast(if (on) "Aapki location share ho rahi hai" else "Aapki location share band (doosre ab bhi nazar aayenge)")
            LocationService.start(this)
        }
        paintShare()
        bar.addView(shareBtn)
        bar.addView(Button(this).apply { text = "⚙"; setTextColor(Color.WHITE); isAllCaps = false; setOnClickListener { setupScreen() } })
        root.addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.argb(220, 11, 18, 32)); setPadding(dp(8), dp(8), dp(8), dp(8)) }
        listView = list
        root.addView(list, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))

        setContentView(root)
        LocBus.listener = { members -> main.post { render(members) } }
        render(LocBus.snapshot())
    }

    private fun render(members: List<LocBus.Member>) {
        // push to the map
        val arr = JSONArray()
        for (m in members) arr.put(JSONObject().put("id", m.id).put("name", m.name).put("lat", m.lat).put("lon", m.lon).put("acc", m.acc).put("me", m.me).put("ts", m.ts))
        web?.evaluateJavascript("setMembers(${arr});", null)
        // list under the map
        val list = listView ?: return
        list.removeAllViews()
        if (members.isEmpty()) { list.addView(tv("Abhi koi device nahi. Doosre phone par bhi yahi email+password daalein aur Sharing on karein.", 13f, Color.LTGRAY)); return }
        for (m in members) {
            list.addView(tv("${if (m.me) "📱 " else "👤 "}${m.name}  ·  ${ago(m.ts)}", 15f).apply {
                setPadding(dp(8), dp(8), dp(8), dp(8)); setOnClickListener { web?.evaluateJavascript("focusOn('${m.id}');", null) }
            })
        }
    }

    private fun ago(ts: Long): String {
        val s = (System.currentTimeMillis() - ts) / 1000
        return when { s < 15 -> "abhi"; s < 60 -> "${s}s pehle"; s < 3600 -> "${s / 60} min pehle"; else -> "${s / 3600} ghante pehle" }
    }

    // =============================================================== permissions
    private fun requestLocThenStart() {
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 81)
            return
        }
        maybeBackground()
        LocationService.start(this)
    }

    private fun maybeBackground() {
        if (Build.VERSION.SDK_INT in 29..98 && checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            try { requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 82) } catch (e: Exception) {}
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 81) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) { maybeBackground(); LocationService.start(this) }
            else toast("Location permission ke baghair Find Me nahi chalega")
        } else if (requestCode == 82) {
            LocationService.start(this)
        }
    }

    // =============================================================== helpers
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()
    private fun tv(s: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    private fun bigBtn(label: String, color: String, onClick: (View) -> Unit) = Button(this).apply {
        text = label; textSize = 17f; setTextColor(Color.WHITE); isAllCaps = false
        background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Color.parseColor(color)) }
        setPadding(dp(18), dp(14), dp(18), dp(14)); setOnClickListener(onClick)
    }

    companion object {
        private val MAP_HTML = """
<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css"/>
<style>html,body,#map{height:100%;margin:0;background:#0b1220}</style>
<script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script></head>
<body><div id="map"></div><script>
var map=L.map('map',{zoomControl:true}).setView([24.86,67.0],11);
L.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png',{maxZoom:19,attribution:'© OpenStreetMap'}).addTo(map);
var markers={}, firstFit=true;
function setMembers(list){
  var ids={};
  list.forEach(function(m){
    ids[m.id]=1;
    var ll=[m.lat,m.lon];
    if(markers[m.id]){markers[m.id].setLatLng(ll);}
    else{markers[m.id]=L.marker(ll).addTo(map);}
    markers[m.id].bindPopup('<b>'+(m.me?'📱 ':'')+escapeHtml(m.name)+'</b>');
  });
  for(var id in markers){ if(!ids[id]){ map.removeLayer(markers[id]); delete markers[id]; } }
  if(firstFit && list.length){ firstFit=false;
    if(list.length==1){ map.setView([list[0].lat,list[0].lon],16); }
    else{ map.fitBounds(list.map(function(m){return [m.lat,m.lon];}),{padding:[40,40]}); }
  }
}
function focusOn(id){ if(markers[id]){ map.setView(markers[id].getLatLng(),16); markers[id].openPopup(); } }
function escapeHtml(s){ return (s||'').replace(/[&<>"']/g,function(c){return {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c];}); }
</script></body></html>
""".trimIndent()
    }
}
