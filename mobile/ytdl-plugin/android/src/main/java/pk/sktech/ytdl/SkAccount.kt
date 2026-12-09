package pk.sktech.ytdl

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * SK Call account — a person's own, chosen SK ID (handle) with a password.
 *
 * How it stays private and hack-safe:
 *  - The password NEVER leaves the phone. From it we derive two independent keys with PBKDF2:
 *      • a *verifier* (sent to the relay only to prove the handle is yours — the relay keeps only
 *        its hash, so even a full dump of the relay can't log in or recover the password), and
 *      • a *wrap key* (used only on this phone to AES-GCM-encrypt the contacts backup; the relay
 *        never sees it, so it can never read your contacts).
 *  - Each person's handle is unique: the first phone to claim it owns it; anyone else is told the
 *    ID is taken and must choose another.
 *  - Logging in with the same SK ID + password on ANY phone restores the same account and contacts.
 *
 * All network calls here BLOCK; call them off the main thread.
 */
class SkAccount(private val ctx: Context) {

    private val prefs = ctx.getSharedPreferences("sk_acct", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder()
        .dns(SkDns).connectTimeout(12, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

    fun isLoggedIn(): Boolean = prefs.getBoolean("in", false)
    fun handle(): String = prefs.getString("handle", "") ?: ""
    fun displayName(): String = prefs.getString("name", "") ?: ""

    data class Result(val ok: Boolean, val reason: String = "", val enc: String = "", val pub: String = "", val name: String = "", val active: Boolean = false, val online: Boolean = false)

    /** Public lookup to add a contact by their SK ID (no password). Returns null if that ID is free. */
    fun lookup(handle: String): Result? {
        val r = post(handle, JSONObject().put("op", "get"))
        if (r == null || !r.optBoolean("ok", false) || !r.optBoolean("taken", false)) return null
        return Result(true, pub = r.optString("pub", ""), name = r.optString("name", ""), online = r.optBoolean("online", false))
    }

    /** Lightweight presence check for the contacts green dot: true if that SK ID stamped lastSeen on
     *  the relay within the last ~75s (i.e. "online now"). Blocks on the network; call off the main
     *  thread. Returns false on any error (older relay that doesn't send "online" → simply no dot). */
    fun presence(handle: String): Boolean {
        val r = post(handle.trim().lowercase(), JSONObject().put("op", "get")) ?: return false
        return r.optBoolean("ok", false) && r.optBoolean("online", false)
    }

    /** Claim a brand-new SK ID. Fails (taken) if someone already owns it. */
    fun signup(handle: String, password: String, name: String, myPub: String, contactsJson: String): Result {
        val h = handle.trim().lowercase()
        val ver = verifier(h, password)
        val wrap = wrapKey(h, password)
        val body = JSONObject().put("op", "claim").put("verifier", ver).put("pub", myPub)
            .put("name", name).put("enc", seal(wrap, contactsJson))
        val r = post(h, body) ?: return Result(false, "net")
        if (r.optBoolean("taken", false)) return Result(false, "taken")
        if (!r.optBoolean("ok", false)) return Result(false, r.optString("reason", "bad"))
        saveSession(h, name, ver, wrap)
        writeCall(h, callKey(h, password))
        return Result(true, active = r.optBoolean("active", false))
    }

    /** Log in with an existing SK ID + password (on any phone). Returns decrypted contacts in enc. */
    fun login(handle: String, password: String): Result {
        val h = handle.trim().lowercase()
        val ver = verifier(h, password)
        val wrap = wrapKey(h, password)
        val r = post(h, JSONObject().put("op", "login").put("verifier", ver)) ?: return Result(false, "net")
        if (!r.optBoolean("ok", false)) return Result(false, r.optString("reason", "bad"))
        val contacts = try { open(wrap, r.optString("enc", "")) } catch (e: Exception) { "" }
        saveSession(h, r.optString("name", ""), ver, wrap)
        writeCall(h, callKey(h, password))
        return Result(true, enc = contacts, pub = r.optString("pub", ""), name = r.optString("name", ""), active = r.optBoolean("active", false))
    }

    fun logout() { clearCall(); prefs.edit().clear().apply() }

    /** Is my account activated by the admin? (polled from the relay; defaults to true on network
     *  error so a flaky connection doesn't lock a user who is actually active). */
    fun myActive(): Boolean {
        val h = handle(); if (h.isEmpty()) return false
        val r = post(h, JSONObject().put("op", "get")) ?: return true   // relay unreachable → don't lock on a flaky net
        if (!r.optBoolean("taken", false)) return true
        val active = r.optBoolean("active", false)
        // remember the last definite answer so the UI can lock instantly (before the network round-trip)
        prefs.edit().putBoolean("blocked", !active).apply()
        return active
    }

    /** Last known block state (cached by myActive). Lets the app lock at once, then confirm over the net. */
    fun blockedCached(): Boolean = prefs.getBoolean("blocked", false)

    /** "I am online" heartbeat — stamps lastSeen on the relay so the owner's admin panel sees who is
     *  online now. Cheap, no password; safe to call periodically from the presence service. */
    fun heartbeat() {
        val h = handle(); if (h.isEmpty()) return
        // also report the app version so the owner's admin panel can show it next to each SK ID
        post(h, JSONObject().put("op", "seen").put("ver", appVer()))
    }

    /** This phone's installed SK Call version (e.g. "1.0.44"); blank if it can't be read. */
    private fun appVer(): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (e: Exception) { "" }

    // ---------- admin (app owner only) ----------
    fun adminList(key: String): JSONArray? {
        val r = adminPost(JSONObject().put("op", "list").put("key", key)) ?: return null
        if (!r.optBoolean("ok", false)) return null
        return r.optJSONArray("users") ?: JSONArray()
    }
    fun adminSetActive(key: String, handle: String, active: Boolean): Boolean {
        val r = adminPost(JSONObject().put("op", "setactive").put("key", key).put("handle", handle).put("active", active)) ?: return false
        return r.optBoolean("ok", false)
    }
    /** Owner-only: delete a user's SK Call account completely (and its mailbox). ID becomes free again. */
    fun adminDelete(key: String, handle: String): Boolean {
        val r = adminPost(JSONObject().put("op", "delete").put("key", key).put("handle", handle)) ?: return false
        return r.optBoolean("ok", false)
    }
    private fun adminPost(body: JSONObject): JSONObject? = try {
        val req = Request.Builder().url("${RemoteClient.RELAY_HTTP}/admin")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        http.newCall(req).execute().use { resp -> resp.body?.string()?.let { JSONObject(it) } }
    } catch (e: Exception) { null }

    /** Publish this phone's current public key (so contacts can reach/pin you). Call on going online. */
    fun publishPub(myPub: String): Boolean = update(JSONObject().put("pub", myPub))

    /** Save the (already-encrypted-on-this-phone) contacts list to the relay as a backup. */
    fun backupContacts(contactsJson: String): Boolean {
        val wrap = savedWrap() ?: return false
        return update(JSONObject().put("enc", seal(wrap, contactsJson)))
    }

    fun setDisplayName(name: String): Boolean {
        prefs.edit().putString("name", name).apply()
        return update(JSONObject().put("name", name))
    }

    // ---------- voice-note mailbox ----------
    /** Leave an already-encrypted (base64) voice note in a contact's relay mailbox. */
    fun deposit(toHandle: String, blobB64: String): Result {
        val r = post(toHandle.lowercase(), JSONObject().put("op", "deposit").put("from", handle()).put("blob", blobB64))
            ?: return Result(false, "net")
        return if (r.optBoolean("ok", false)) Result(true) else Result(false, r.optString("reason", "bad"))
    }

    /** Fetch (and clear from the relay) my voice-note inbox. Each item: {from, blob(base64), ts}. */
    fun inbox(): JSONArray? {
        val h = handle(); val ver = prefs.getString("ver", null) ?: return null
        if (h.isEmpty()) return null
        val r = post(h, JSONObject().put("op", "inbox").put("verifier", ver)) ?: return null
        if (!r.optBoolean("ok", false)) return null
        return r.optJSONArray("msgs") ?: JSONArray()
    }

    private fun update(fields: JSONObject): Boolean {
        val h = handle(); val ver = prefs.getString("ver", null) ?: return false
        if (h.isEmpty()) return false
        val body = fields.put("op", "update").put("verifier", ver)
        val r = post(h, body) ?: return false
        return r.optBoolean("ok", false)
    }

    // ---------- storage ----------
    private fun saveSession(h: String, name: String, ver: String, wrap: ByteArray) {
        prefs.edit().putBoolean("in", true).putString("handle", h).putString("name", name)
            .putString("ver", ver).putString("wrap", RemoteClient.hex(wrap)).apply()
    }
    private fun savedWrap(): ByteArray? = prefs.getString("wrap", null)?.let { RemoteClient.hex(it) }

    /** Call-room host key, the same on all of this account's phones (so any of them can host the
     *  room at the relay). Derived from the password; never sent anywhere. */
    private fun callKey(handle: String, password: String): String =
        RemoteClient.hex(pbkdf2(password, "SKR1-callkey\n$handle"))

    private fun hostPrefs() = ctx.getSharedPreferences("sk_remote_host", Context.MODE_PRIVATE)
    private fun writeCall(h: String, key: String) {
        hostPrefs().edit().putString("call_room", RemoteClient.callRoomFromHandle(h)).putString("call_key", key).apply()
    }
    private fun clearCall() {
        hostPrefs().edit().remove("call_room").remove("call_key").putBoolean("call_online", false).apply()
    }

    // ---------- crypto ----------
    private fun pbkdf2(password: String, salt: String): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt.toByteArray(Charsets.UTF_8), 120_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
    private fun verifier(handle: String, password: String): String =
        RemoteClient.hex(pbkdf2(password, "SKR1-acct-verify\n$handle"))
    private fun wrapKey(handle: String, password: String): ByteArray =
        pbkdf2(password, "SKR1-acct-wrap\n$handle")

    /** AES-GCM: 12-byte nonce + ciphertext, base64. */
    private fun seal(key: ByteArray, plain: String): String {
        if (plain.isEmpty()) return ""
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val out = iv + c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP)
    }
    private fun open(key: ByteArray, b64: String): String {
        if (b64.isEmpty()) return ""
        val data = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, data, 0, 12))
        return String(c.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
    }

    // ---------- relay I/O ----------
    private fun post(handle: String, body: JSONObject): JSONObject? = try {
        val req = Request.Builder().url("${RemoteClient.RELAY_HTTP}/acct/$handle")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        http.newCall(req).execute().use { resp ->
            val txt = resp.body?.string() ?: return null
            JSONObject(txt)
        }
    } catch (e: Exception) { null }

    companion object {
        private val USERNAME = Regex("^[a-z0-9_.]{3,24}$")
        private val PHONEISH = Regex("^[+0-9()\\-\\s]+$")
        private val PHONE = Regex("^[0-9]{10,15}$")

        /**
         * Turn whatever the user typed into a canonical SK ID, or null if it is not valid.
         * A person may pick a username OR a mobile number as their SK ID — both options:
         *  - a mobile number (with +, spaces, dashes or brackets) becomes its 10–15 bare digits,
         *  - a username is lower-cased and must be 3–24 of a–z, 0–9, _ or .
         * Both end up as a plain handle the relay already accepts, so no ID can collide with another.
         */
        fun canonId(raw: String): String? {
            val t = raw.trim()
            if (t.isEmpty()) return null
            if (PHONEISH.matches(t)) {
                val d = t.filter { it.isDigit() }
                return if (PHONE.matches(d)) d else null
            }
            val h = t.lowercase()
            return if (USERNAME.matches(h)) h else null
        }

        /** True when this canonical SK ID is a mobile number rather than a username. */
        fun isPhone(id: String): Boolean = PHONE.matches(id)
    }
}
