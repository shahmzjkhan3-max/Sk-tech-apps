package pk.sktech.ytdl

import android.content.Context
import android.os.Build
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * SK Downloader device control. Every phone running the app checks in with the relay (a stable,
 * anonymous device id + model + app version). The owner — and only the owner, with the admin key —
 * can list every device and block / unblock it from one page. A blocked phone's app locks itself.
 *
 * Nothing private is sent: only a random device id, the phone model and the app version. The admin
 * key is NEVER shipped in the app — the owner types it in the Control page; the relay stores only its
 * hash and checks every admin call against it.
 *
 * All calls here BLOCK; call them off the main thread.
 */
class DeviceGuard(private val ctx: Context) {

    private val prefs = ctx.getSharedPreferences("sk_device", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder()
        .dns(SkDns).connectTimeout(12, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

    /** Stable per-install id, created once and kept. */
    fun deviceId(): String {
        prefs.getString("id", null)?.let { return it }
        val id = (Build.MODEL.take(4).filter { it.isLetterOrDigit() } + "-" +
            java.util.UUID.randomUUID().toString().replace("-", "")).take(40)
        prefs.edit().putString("id", id).apply()
        return id
    }

    private fun model(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(80)
    private fun appVer(): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (e: Exception) { "" }

    /** Last known answer, so the app can decide instantly at startup even before the network replies. */
    fun blockedCached(): Boolean = prefs.getBoolean("blocked", false)

    /**
     * Report this device to the relay and learn if the owner has blocked it.
     * Returns true = allowed (active), false = blocked. On a network error it keeps the last answer
     * (so being offline never blocks a device that was fine).
     */
    fun checkin(): Boolean {
        val body = JSONObject().put("op", "checkin").put("devId", deviceId())
            .put("name", Build.DEVICE ?: "").put("model", model()).put("ver", appVer())
        val r = devPost(body)
        if (r != null && r.optBoolean("ok", false)) {
            val active = r.optBoolean("active", true)
            prefs.edit().putBoolean("blocked", !active).apply()
            return active
        }
        return !blockedCached()   // no definite answer → keep last known state
    }

    private fun devPost(body: JSONObject): JSONObject? = try {
        val req = Request.Builder().url("${RemoteClient.RELAY_HTTP}/dev")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        http.newCall(req).execute().use { resp -> resp.body?.string()?.let { JSONObject(it) } }
    } catch (e: Exception) { null }

    // ---------- owner admin (needs the admin key, typed by the owner) ----------
    fun adminList(key: String): JSONArray? {
        val r = adminPost(JSONObject().put("op", "devlist").put("key", key)) ?: return null
        if (!r.optBoolean("ok", false)) return null
        return r.optJSONArray("devices") ?: JSONArray()
    }

    fun adminSetActive(key: String, devId: String, active: Boolean): Boolean {
        val r = adminPost(JSONObject().put("op", "devsetactive").put("key", key).put("devId", devId).put("active", active)) ?: return false
        return r.optBoolean("ok", false)
    }

    fun adminRemove(key: String, devId: String): Boolean {
        val r = adminPost(JSONObject().put("op", "devremove").put("key", key).put("devId", devId)) ?: return false
        return r.optBoolean("ok", false)
    }

    private fun adminPost(body: JSONObject): JSONObject? = try {
        val req = Request.Builder().url("${RemoteClient.RELAY_HTTP}/admin")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        http.newCall(req).execute().use { resp -> resp.body?.string()?.let { JSONObject(it) } }
    } catch (e: Exception) { null }
}
