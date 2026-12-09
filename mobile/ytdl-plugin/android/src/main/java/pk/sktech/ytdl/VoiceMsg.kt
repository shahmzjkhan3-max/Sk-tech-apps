package pk.sktech.ytdl

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 🎤 SK voice messages — record a short clip and send it to one person or several at once, even when
 * they are offline. The clip is encrypted on this phone to each recipient's public key (see
 * RemoteClient.sealTo) and left in their relay mailbox; only their phone can open it. Nothing is
 * stored in the clear anywhere, and the relay deletes a note the moment it is delivered.
 *
 * This class only records to / plays from local files and keeps a small on-phone list of the notes
 * that have arrived. Encryption and relay I/O live in RemoteClient + SkAccount.
 */
class VoiceMsg(private val ctx: Context) {
    private val dir = File(ctx.filesDir, "voicemsgs").apply { mkdirs() }
    private val prefs = ctx.getSharedPreferences("sk_voicemsgs", Context.MODE_PRIVATE)
    private var rec: MediaRecorder? = null
    private var recFile: File? = null
    private var recStart = 0L
    private var player: MediaPlayer? = null

    companion object { const val MAX_SECONDS = 60 }

    // ---------------------------------------------------------------- record
    fun startRecord(): Boolean {
        stopRecord()
        return try {
            val f = File(dir, "out_${System.currentTimeMillis()}.m4a")
            @Suppress("DEPRECATION")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(16000)
            r.setAudioEncodingBitRate(24000)       // ~3 KB/s → a 30 s note is ~90 KB
            r.setMaxDuration(MAX_SECONDS * 1000)
            r.setOutputFile(f.absolutePath)
            r.prepare(); r.start()
            rec = r; recFile = f; recStart = System.currentTimeMillis()
            true
        } catch (e: Exception) { cleanupRec(); false }
    }

    val recordingSeconds: Int get() = if (recStart == 0L) 0 else ((System.currentTimeMillis() - recStart) / 1000).toInt()
    val isRecording: Boolean get() = rec != null

    /** Stop and return the recorded bytes (or null if it failed / was too short). */
    fun stopRecord(): ByteArray? {
        val r = rec ?: return null
        val f = recFile
        return try {
            r.stop(); r.release(); rec = null
            val bytes = f?.readBytes()
            f?.delete(); recFile = null; recStart = 0L
            if (bytes != null && bytes.size > 500) bytes else null
        } catch (e: Exception) { cleanupRec(); null }
    }

    fun cancelRecord() { cleanupRec() }

    private fun cleanupRec() {
        try { rec?.release() } catch (e: Exception) {}
        rec = null
        try { recFile?.delete() } catch (e: Exception) {}
        recFile = null; recStart = 0L
    }

    // ---------------------------------------------------------------- inbox store
    /** Save a decrypted incoming note; returns its local id. */
    fun saveIncoming(from: String, bytes: ByteArray): String {
        val id = "in_" + System.currentTimeMillis() + "_" + (Math.random() * 1e6).toInt()
        File(dir, "$id.m4a").writeBytes(bytes)
        val arr = list()
        arr.put(JSONObject().put("id", id).put("from", from).put("kind", "voice").put("ts", System.currentTimeMillis()).put("played", false))
        save(arr)
        return id
    }

    /** Save a copy of a voice note I sent, so it shows (on the right) in that contact's thread. */
    fun saveOutgoing(to: String, bytes: ByteArray): String {
        val id = "out_" + System.currentTimeMillis() + "_" + (Math.random() * 1e6).toInt()
        File(dir, "$id.m4a").writeBytes(bytes)
        val arr = list()
        arr.put(JSONObject().put("id", id).put("from", to).put("to", to).put("dir", "out").put("kind", "voice").put("ts", System.currentTimeMillis()).put("played", true))
        save(arr)
        return id
    }

    // ---------------------------------------------------------------- text messages (WhatsApp-style)
    /** Save an incoming typed message from a contact. `mid` is the shared message id that lets us send
     *  a delivery/read receipt back to the sender for their ticks. */
    fun saveIncomingText(from: String, text: String, mid: String = ""): String {
        val id = "tin_" + System.currentTimeMillis() + "_" + (Math.random() * 1e6).toInt()
        val arr = list()
        arr.put(JSONObject().put("id", id).put("from", from).put("kind", "text").put("text", text).put("ts", System.currentTimeMillis()).put("played", false).put("mid", mid))
        save(arr); return id
    }
    /** Save a copy of a typed message I sent (shows on the right in the thread). `stat`: 0=sent ✓,
     *  1=delivered ✓✓, 2=read (blue ✓✓) — updated later by markStatus() when receipts arrive. */
    fun saveOutgoingText(to: String, text: String, mid: String = ""): String {
        val id = "tout_" + System.currentTimeMillis() + "_" + (Math.random() * 1e6).toInt()
        val arr = list()
        arr.put(JSONObject().put("id", id).put("from", to).put("to", to).put("dir", "out").put("kind", "text").put("text", text).put("ts", System.currentTimeMillis()).put("played", true).put("mid", mid).put("stat", 0))
        save(arr); return id
    }

    // ---------------------------------------------------------------- file / photo attachments
    /** Local file that holds an attachment's bytes (so the thread can re-open / re-show it later). */
    fun attFile(id: String): File = File(dir, "$id.att")
    /** Save an incoming file/photo from a contact. */
    fun saveIncomingFile(from: String, name: String, photo: Boolean, bytes: ByteArray, mid: String = ""): String {
        val id = "fin_" + System.currentTimeMillis() + "_" + (Math.random() * 1e6).toInt()
        try { attFile(id).writeBytes(bytes) } catch (e: Exception) {}
        val arr = list()
        arr.put(JSONObject().put("id", id).put("from", from).put("kind", "file").put("fname", name)
            .put("photo", photo).put("ts", System.currentTimeMillis()).put("played", false).put("mid", mid))
        save(arr); return id
    }
    /** Save a copy of a file/photo I sent (shows on the right in the thread). */
    fun saveOutgoingFile(to: String, name: String, photo: Boolean, bytes: ByteArray, mid: String = ""): String {
        val id = "fout_" + System.currentTimeMillis() + "_" + (Math.random() * 1e6).toInt()
        try { attFile(id).writeBytes(bytes) } catch (e: Exception) {}
        val arr = list()
        arr.put(JSONObject().put("id", id).put("from", to).put("to", to).put("dir", "out").put("kind", "file")
            .put("fname", name).put("photo", photo).put("ts", System.currentTimeMillis()).put("played", true).put("mid", mid).put("stat", 0))
        save(arr); return id
    }

    // ---------------------------------------------------------------- delivery / read ticks
    /** Update an outgoing message's tick state by its shared message id. Status only ever moves forward
     *  (sent → delivered → read), so a late/duplicate receipt can never pull a blue tick back to grey. */
    fun markStatus(mid: String, status: Int) {
        if (mid.isBlank()) return
        val a = list(); var changed = false
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optString("dir") == "out" && o.optString("mid") == mid && o.optInt("stat", 0) < status) { o.put("stat", status); changed = true }
        }
        if (changed) save(a)
    }

    /** Incoming messages from this contact that still need a "read" receipt sent to them. Returns their
     *  shared message ids; call markReadSent() for each once the receipt is deposited. */
    fun incomingNeedingReadReceipt(handle: String): List<String> {
        val a = list(); val out = ArrayList<String>()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val mid = o.optString("mid")
            if (o.optString("from") == handle && o.optString("dir") != "out" && mid.isNotBlank() && !o.optBoolean("readSent")) out.add(mid)
        }
        return out
    }
    fun markReadSent(mid: String) {
        if (mid.isBlank()) return
        val a = list(); var changed = false
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optString("mid") == mid && o.optString("dir") != "out") { o.put("readSent", true); changed = true } }
        if (changed) save(a)
    }

    // ---------------------------------------------------------------- call log (WhatsApp-style)
    /**
     * Record a finished call in the contact's thread. out = we placed it; video = it was a video call;
     * missed = an incoming call we never answered; durSec = talk time (0 if it never connected).
     * A missed incoming call is left unplayed so it shows as unread (and bumps the badge).
     */
    fun saveCall(handle: String, out: Boolean, video: Boolean, missed: Boolean, durSec: Int): String {
        val id = "call_" + System.currentTimeMillis() + "_" + (Math.random() * 1e6).toInt()
        val o = JSONObject()
            .put("id", id).put("from", handle).put("kind", "call")
            .put("call", if (video) "video" else "voice")
            .put("missed", missed).put("dur", durSec)
            .put("ts", System.currentTimeMillis())
            .put("played", !(missed && !out))
        if (out) o.put("to", handle).put("dir", "out")
        val arr = list(); arr.put(o); save(arr); return id
    }

    fun list(): JSONArray = try { JSONArray(prefs.getString("list", "[]")) } catch (e: Exception) { JSONArray() }
    fun unplayedCount(): Int { val a = list(); var n = 0; for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (!o.optBoolean("played") && o.optString("dir") != "out" && o.optString("kind") != "call") n++ }; return n }
    /** Notes exchanged with one contact (incoming from them + outgoing to them), oldest first. */
    fun listFor(handle: String): JSONArray {
        val a = list(); val out = JSONArray()
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optString("from") == handle || o.optString("to") == handle) out.put(o) }
        return out
    }
    /** Every call across all contacts (for the Call Log tab), newest first. */
    fun listCalls(): JSONArray {
        val a = list(); val calls = ArrayList<JSONObject>()
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optString("kind") == "call") calls.add(o) }
        calls.sortByDescending { it.optLong("ts") }
        val out = JSONArray(); for (o in calls) out.put(o); return out
    }
    /** Count of missed, not-yet-seen calls (for the Call Log badge). */
    fun missedCount(): Int { val a = list(); var n = 0; for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optString("kind") == "call" && o.optBoolean("missed") && !o.optBoolean("played")) n++ }; return n }

    fun fileFor(id: String): File = File(dir, "$id.m4a")

    /** Mark every missed call as seen (clears the Call-log badge once the user opens the log). */
    fun markCallsSeen() {
        val a = list(); var changed = false
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optString("kind") == "call" && !o.optBoolean("played")) { o.put("played", true); changed = true } }
        if (changed) save(a)
    }

    fun markPlayed(id: String) {
        val a = list()
        for (i in 0 until a.length()) if (a.getJSONObject(i).optString("id") == id) a.getJSONObject(i).put("played", true)
        save(a)
    }

    fun delete(id: String) {
        try { fileFor(id).delete() } catch (e: Exception) {}
        try { attFile(id).delete() } catch (e: Exception) {}
        val a = list(); val out = JSONArray()
        for (i in 0 until a.length()) if (a.getJSONObject(i).optString("id") != id) out.put(a.getJSONObject(i))
        save(out)
    }

    private fun save(a: JSONArray) = prefs.edit().putString("list", a.toString()).apply()

    // ---------------------------------------------------------------- playback
    fun play(id: String, onDone: () -> Unit) {
        stopPlay()
        try {
            val p = MediaPlayer()
            p.setDataSource(fileFor(id).absolutePath)
            p.setOnCompletionListener { stopPlay(); onDone() }
            p.prepare(); p.start()
            player = p
            markPlayed(id)
        } catch (e: Exception) { onDone() }
    }

    fun stopPlay() { try { player?.stop(); player?.release() } catch (e: Exception) {}; player = null }
}
