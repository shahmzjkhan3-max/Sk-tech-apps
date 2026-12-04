package pk.sktech.ytdl

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The browser's own data, kept only inside this app (never synced or shared):
 * history, bookmarks, open tabs and saved logins. Passwords are encrypted with a key that lives
 * in the phone's Android Keystore (hardware-backed where available) and cannot leave the phone.
 */
class BrowserStore(ctx: Context) {
    private val dir = File(ctx.filesDir, "browser").apply { mkdirs() }
    private val prefs = ctx.getSharedPreferences("sk_browser", Context.MODE_PRIVATE)

    // ---------- history ----------
    data class Visit(val url: String, val title: String, val time: Long)

    private val historyFile = File(dir, "history.json")
    private var historyCache: MutableList<Visit>? = null

    fun history(): MutableList<Visit> {
        historyCache?.let { return it }
        val list = mutableListOf<Visit>()
        try {
            val a = JSONArray(historyFile.readText())
            for (i in 0 until a.length()) a.getJSONObject(i).let { list.add(Visit(it.getString("u"), it.optString("t"), it.getLong("d"))) }
        } catch (e: Exception) { }
        historyCache = list
        return list
    }

    fun addVisit(url: String, title: String?) {
        if (!url.startsWith("http") || url.startsWith("https://sk.home")) return
        val list = history()
        if (list.firstOrNull()?.url == url) { list[0] = Visit(url, title ?: list[0].title, System.currentTimeMillis()) }
        else list.add(0, Visit(url, title ?: url, System.currentTimeMillis()))
        while (list.size > 3000) list.removeAt(list.size - 1)
        saveHistory()
    }

    fun clearHistory() { history().clear(); saveHistory() }

    fun removeVisit(v: Visit) { history().remove(v); saveHistory() }

    private fun saveHistory() {
        val a = JSONArray()
        history().forEach { a.put(JSONObject().put("u", it.url).put("t", it.title).put("d", it.time)) }
        historyFile.writeText(a.toString())
    }

    // ---------- bookmarks ----------
    data class Mark(val url: String, val title: String)

    fun bookmarks(): MutableList<Mark> {
        val list = mutableListOf<Mark>()
        try {
            val a = JSONArray(prefs.getString("bookmarks", "[]"))
            for (i in 0 until a.length()) a.getJSONObject(i).let { list.add(Mark(it.getString("u"), it.optString("t"))) }
        } catch (e: Exception) { }
        return list
    }

    fun isBookmarked(url: String?) = url != null && bookmarks().any { it.url == url }

    fun toggleBookmark(url: String, title: String): Boolean {
        val list = bookmarks()
        val had = list.removeAll { it.url == url }
        if (!had) list.add(0, Mark(url, title))
        val a = JSONArray(); list.forEach { a.put(JSONObject().put("u", it.url).put("t", it.title)) }
        prefs.edit().putString("bookmarks", a.toString()).apply()
        return !had
    }

    // ---------- open tabs (normal tabs only; incognito tabs are never written down) ----------
    data class SavedTab(val url: String, val desktop: Boolean)

    fun saveTabs(tabs: List<SavedTab>, current: Int) {
        val a = JSONArray(); tabs.forEach { a.put(JSONObject().put("u", it.url).put("d", it.desktop)) }
        prefs.edit().putString("tabs", a.toString()).putInt("tabIndex", current).apply()
    }

    fun savedTabs(): Pair<List<SavedTab>, Int> {
        val list = mutableListOf<SavedTab>()
        try {
            val a = JSONArray(prefs.getString("tabs", "[]"))
            for (i in 0 until a.length()) a.getJSONObject(i).let { list.add(SavedTab(it.getString("u"), it.optBoolean("d"))) }
        } catch (e: Exception) { }
        return list to prefs.getInt("tabIndex", 0)
    }

    // ---------- saved logins (encrypted) ----------
    data class Login(val host: String, val user: String, val pass: String)

    private val loginFile = File(dir, "logins.json")

    fun logins(): MutableList<Login> {
        val list = mutableListOf<Login>()
        try {
            val a = JSONArray(loginFile.readText())
            for (i in 0 until a.length()) a.getJSONObject(i).let {
                list.add(Login(it.getString("h"), it.optString("u"), decrypt(it.getString("p"))))
            }
        } catch (e: Exception) { }
        return list
    }

    fun loginsFor(host: String) = logins().filter { it.host == host }

    private var hostCache: Set<String>? = null

    /** Sites that have a saved login (no decryption needed). */
    fun loginHosts(): Set<String> {
        hostCache?.let { return it }
        val set = HashSet<String>()
        try {
            val a = JSONArray(loginFile.readText())
            for (i in 0 until a.length()) set.add(a.getJSONObject(i).getString("h"))
        } catch (e: Exception) { }
        hostCache = set
        return set
    }

    fun saveLogin(l: Login) {
        val list = logins()
        list.removeAll { it.host == l.host && it.user == l.user }
        list.add(0, l)
        writeLogins(list)
    }

    fun deleteLogin(l: Login) {
        val list = logins(); list.removeAll { it.host == l.host && it.user == l.user }; writeLogins(list)
    }

    fun deleteAllLogins() = writeLogins(emptyList())

    fun clearBookmarks() = prefs.edit().remove("bookmarks").apply()

    private fun writeLogins(list: List<Login>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("h", it.host).put("u", it.user).put("p", encrypt(it.pass))) }
        loginFile.writeText(a.toString())
        hostCache = null
    }

    fun neverSave(host: String) = prefs.getStringSet("neverSave", emptySet())!!.contains(host)
    fun addNeverSave(host: String) = prefs.edit().putStringSet("neverSave", prefs.getStringSet("neverSave", emptySet())!! + host).apply()

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val out = c.iv + c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(enc: String): String {
        val all = Base64.decode(enc, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, all, 0, 12))
        return String(c.doFinal(all, 12, all.size - 12), Charsets.UTF_8)
    }

    companion object {
        private const val KEY_ALIAS = "sk_browser_logins"
    }
}
