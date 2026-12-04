package pk.sktech.ytdl

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.session_handle
import org.libtorrent4j.swig.settings_pack
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * SK Finder (phone): search free, legal sources — Internet Archive and Wikimedia Commons —
 * and download single files directly, or whole items / magnet links / .torrent files with the
 * SK engine (libtorrent4j). Same behaviour as finder.py on the computer.
 */
object Finder {
    private const val UA = "SK-Finder/1.0 (personal downloader)"
    const val MAX_TORRENT_FILE = 10 * 1024 * 1024
    private val ID_RE = Regex("[A-Za-z0-9._-]{1,120}")
    private val MAGNET_RE = Regex("^magnet:\\?(?=.*xt=urn:(btih|btmh):)[^\\s<>\"']{20,4000}$", RegexOption.IGNORE_CASE)
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    }
    private val archiveTypes = mapOf("archive" to null, "archive_movies" to "movies", "archive_audio" to "audio",
        "archive_texts" to "texts", "archive_software" to "software")
    private val icons = mapOf("movies" to "🎬", "video" to "🎬", "audio" to "🎵", "etree" to "🎵", "texts" to "📖",
        "software" to "🎮", "image" to "🖼")

    /** YouTube search, provided by the plugin (it owns yt-dlp): (words, how many, newest first) -> raw entries JSON. */
    @Volatile var ytSearch: ((String, Int, Boolean) -> String)? = null
    private val YT_ID = Regex("[A-Za-z0-9_-]{11}")

    fun searchYoutube(q: String, rows: Int, newest: Boolean): List<JSONObject> {
        val run = ytSearch ?: throw Exception("engine not ready")
        val entries = JSONObject(run(q, rows, newest)).optJSONArray("entries") ?: JSONArray()
        val out = mutableListOf<JSONObject>()
        for (i in 0 until entries.length()) {
            val e = entries.optJSONObject(i) ?: continue
            val id = e.optString("id")
            if (!YT_ID.matches(id)) continue
            val d = e.optDouble("duration", 0.0).let { if (it.isNaN()) 0 else it.toInt() }
            val len = if (d <= 0) "" else if (d >= 3600) "%d:%02d:%02d".format(d / 3600, d / 60 % 60, d % 60) else "%d:%02d".format(d / 60, d % 60)
            val link = "https://www.youtube.com/watch?v=$id"
            out.add(JSONObject().put("source", "YouTube").put("src", "youtube").put("id", id)
                .put("title", str(e.opt("title")).ifEmpty { id }.take(200)).put("kind", "video").put("icon", "🎥")
                .put("year", "").put("by", str(e.opt("channel")).ifEmpty { str(e.opt("uploader")) }.take(80))
                .put("size", len).put("bytes", 0).put("popular", e.optLong("view_count", 0)).put("views", true)
                .put("page", link).put("video", link).put("files", false).put("engine", false))
        }
        return out
    }

    fun validId(id: String) = ID_RE.matches(id)
    fun validMagnet(m: String) = MAGNET_RE.matches(m.trim())

    /** Direct downloads only from these sites. */
    fun allowedDirect(url: String): Boolean {
        val u = url.toHttpUrlOrNull() ?: return false
        val h = u.host.lowercase()
        return u.isHttps && listOf("archive.org", "upload.wikimedia.org").any { h == it || h.endsWith(".$it") }
    }

    fun human(n: Double): String {
        var v = n
        for (unit in listOf("B", "KB", "MB", "GB", "TB")) {
            if (v < 1024 || unit == "TB") return if (unit == "B" || unit == "KB") "%.0f %s".format(v, unit) else "%.1f %s".format(v, unit)
            v /= 1024
        }
        return ""
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun getBytes(url: String, limit: Int = 8 * 1024 * 1024): ByteArray {
        http.newCall(Request.Builder().url(url).header("User-Agent", UA).build()).execute().use { r ->
            if (!r.isSuccessful) throw Exception("HTTP ${r.code}")
            val body = r.body ?: throw Exception("empty answer")
            val b = body.byteStream().use { it.readNBytesCompat(limit + 1) }
            if (b.size > limit) throw Exception("answer too big")
            return b
        }
    }

    private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(65536)
        while (out.size() < n) {
            val k = read(buf, 0, minOf(buf.size, n - out.size()))
            if (k < 0) break
            out.write(buf, 0, k)
        }
        return out.toByteArray()
    }

    private fun getJson(url: String): JSONObject {
        val bytes = try { getBytes(url) } catch (e: java.io.IOException) { Thread.sleep(1500); getBytes(url) } // one retry
        return JSONObject(String(bytes, Charsets.UTF_8))
    }

    private fun str(o: Any?): String = when (o) {
        null, JSONObject.NULL -> ""
        is JSONArray -> if (o.length() > 0) o.opt(0)?.toString() ?: "" else ""
        else -> o.toString()
    }

    // ------------------------------------------------------------------ search

    // words that say WHAT is wanted ("movie", "مووی") or WHEN ("latest", "نئی") rather than a title
    private val movieWords = setOf("movie", "movies", "film", "films", "cinema", "picture", "drama", "dramas", "series", "video", "videos",
        "مووی", "موویز", "مووىز", "فلم", "فلمیں", "فلمز", "فیلم", "ڈرامہ", "ڈرامے", "ویڈیو", "سیریز")
    private val fillerWords = setOf("full", "hd", "download", "ڈاؤن", "لوڈ")
    private val newWords = setOf("latest", "new", "newest", "recent", "lates", "letest", "لیٹسٹ", "نیو", "نئی", "نیا", "نئے", "تازہ")

    fun searchArchive(qIn: String, mediatype: String?, rows: Int, newestIn: Boolean = false): List<JSONObject> {
        var q = qIn; var newest = newestIn
        if (q.isEmpty()) { q = if (mediatype == "movies") "collection:feature_films" else "*"; newest = true }
        var query = "($q) AND NOT mediatype:collection AND NOT mediatype:account"
        if (mediatype != null) query += " AND mediatype:$mediatype"
        val fl = listOf("identifier", "title", "mediatype", "downloads", "item_size", "year", "creator").joinToString("") { "&fl[]=$it" }
        val sort = if (newest) "&sort[]=${enc("year desc")}&sort[]=${enc("addeddate desc")}" else ""
        val data = getJson("https://archive.org/advancedsearch.php?q=${enc(query)}&rows=$rows&page=1&output=json$fl$sort")
        val docs = data.optJSONObject("response")?.optJSONArray("docs") ?: JSONArray()
        val out = mutableListOf<JSONObject>()
        for (i in 0 until docs.length()) {
            val d = docs.getJSONObject(i)
            val id = d.optString("identifier")
            if (!validId(id)) continue
            val mt = d.optString("mediatype")
            val size = d.optDouble("item_size", 0.0).let { if (it.isNaN()) 0.0 else it }
            out.add(JSONObject().put("source", "Internet Archive").put("src", "archive").put("id", id)
                .put("title", str(d.opt("title")).ifEmpty { id }.take(200)).put("kind", mt).put("icon", icons[mt] ?: "📄")
                .put("year", str(d.opt("year")).take(4)).put("by", str(d.opt("creator")).take(80))
                .put("size", if (size > 0) human(size) else "").put("bytes", size).put("popular", d.optLong("downloads", 0))
                .put("page", "https://archive.org/details/$id").put("files", true).put("engine", true))
        }
        return out
    }

    /** At least half of the searched words must be in the name (Commons also matches text inside PDFs). */
    private fun titleMatches(q: String, title: String): Boolean {
        val words = Regex("\\w+").findAll(q.lowercase()).map { it.value }.filter { it.length > 2 }.toList()
        val t = title.lowercase()
        return words.isEmpty() || words.count { it in t } * 2 >= words.size
    }

    fun searchCommons(q: String, rows: Int, mediaOnly: Boolean = false): List<JSONObject> {
        val data = getJson("https://commons.wikimedia.org/w/api.php?action=query&format=json&generator=search&gsrnamespace=6" +
            "&gsrsearch=${enc(q)}&gsrlimit=${rows * 2}&prop=imageinfo&iiprop=${enc("url|size|mime")}")
        val pages = data.optJSONObject("query")?.optJSONObject("pages") ?: return emptyList()
        val list = pages.keys().asSequence().map { pages.getJSONObject(it) }.sortedBy { it.optInt("index") }
        val out = mutableListOf<JSONObject>()
        for (p in list) {
            val info = p.optJSONArray("imageinfo")?.optJSONObject(0) ?: continue
            val url = info.optString("url")
            if (!allowedDirect(url)) continue
            val mime = info.optString("mime")
            val kind = when { mime.startsWith("video") -> "video"; mime.startsWith("audio") -> "audio"; mime.startsWith("image") -> "image"; else -> "data" }
            val title = p.optString("title").removePrefix("File:")
            if (!titleMatches(q, title) || (mediaOnly && kind != "video" && kind != "audio")) continue
            val size = info.optDouble("size", 0.0)
            out.add(JSONObject().put("source", "Wikimedia Commons").put("src", "commons").put("id", url).put("title", title.take(200))
                .put("kind", kind).put("icon", icons[kind] ?: "📄").put("year", "").put("by", "").put("size", human(size)).put("bytes", size)
                .put("popular", 0).put("page", "https://commons.wikimedia.org/wiki/" + enc(p.optString("title")))
                .put("url", url).put("files", false).put("engine", false))
        }
        return out.take(rows)
    }

    private val searchPool = Executors.newFixedThreadPool(3)

    fun search(text: String, srcIn: String): JSONObject {
        val all = text.trim().split(Regex("\\s+")).joinToString(" ").take(200)
        val results = JSONArray()
        val problems = JSONArray()
        if (all.isEmpty()) return JSONObject().put("results", results).put("problems", problems)
        // "latest movie" -> movies only, newest first; the remaining words are the title
        val words = all.split(" ")
        fun low(w: String) = w.lowercase().trim('.', ',', '!', '?')
        val newest = words.any { low(it) in newWords }
        var src = srcIn
        val movie = words.any { low(it) in movieWords }
        if (movie && src == "archive") src = "archive_movies"
        val q = words.filter { low(it) !in movieWords && low(it) !in newWords && low(it) !in fillerWords }.joinToString(" ")
        val jobs = linkedMapOf<String, () -> List<JSONObject>>()
        when {
            src == "all" -> {
                if (q.isNotEmpty()) jobs["YouTube"] = { searchYoutube(q, 20, newest) }
                jobs["Internet Archive"] = { searchArchive(q, if (movie) "movies" else null, 25, newest) }
                if (q.isNotEmpty() && !movie) jobs["Wikimedia Commons"] = { searchCommons(q, 15, mediaOnly = true) }
            }
            src == "youtube" -> jobs["YouTube"] = { searchYoutube(q.ifEmpty { all }, 40, newest) }
            src in archiveTypes -> jobs["Internet Archive"] = { searchArchive(q, archiveTypes[src], 40, newest) }
            src == "commons" -> jobs["Wikimedia Commons"] = { searchCommons(q, 40) }
            else -> throw Exception("Unknown source")
        }
        val futures = jobs.mapValues { (_, fn) -> searchPool.submit<List<JSONObject>> { fn() } }
        for ((name, f) in futures) {
            try { f.get(50, TimeUnit.SECONDS).forEach { results.put(it) } } catch (e: Exception) {
                problems.put("$name: ${(e.cause ?: e).javaClass.simpleName}")
            }
        }
        return JSONObject().put("results", results).put("problems", problems)
    }

    private val skipFormats = setOf("Metadata", "Item Tile", "Archive BitTorrent", "JSON", "Thumbnail", "Columbia Peaks",
        "Spectrogram", "PNG Thumbnail", "Item Image")
    private val iaJunk = listOf("_meta.xml", "_files.xml", "_meta.sqlite", "_reviews.xml", ".torrent", "__ia_thumb.jpg")

    fun archiveFiles(id: String): JSONArray {
        if (!validId(id)) throw Exception("bad id")
        val files = getJson("https://archive.org/metadata/$id").optJSONArray("files") ?: JSONArray()
        val list = mutableListOf<JSONObject>()
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            val name = f.optString("name"); val fmt = f.optString("format")
            if (name.isEmpty() || fmt in skipFormats || iaJunk.any { name.endsWith(it) } || name.contains("__ia_thumb") || name.startsWith("history/")) continue
            val bytes = f.optString("size").toLongOrNull() ?: 0L
            list.add(JSONObject().put("name", name).put("format", fmt).put("size", if (bytes > 0) human(bytes.toDouble()) else "")
                .put("bytes", bytes).put("original", f.optString("source") == "original")
                .put("url", "https://archive.org/download/$id/" + name.split("/").joinToString("/") { enc(it).replace("+", "%20") }))
        }
        list.sortWith(compareBy<JSONObject>({ !it.getBoolean("original") }, { -it.getLong("bytes") }))
        return JSONArray(list.take(300))
    }

    // ------------------------------------------------------------------ downloads

    class Job(val id: String) {
        @Volatile var cancelled = false
        @Volatile var handle: TorrentHandle? = null
    }
    val jobs = ConcurrentHashMap<String, Job>()

    class Cancelled : Exception("Cancelled")

    /** Moves every finished file into [work]/out (flat, unique names), skipping Archive's own small files. */
    private fun collect(work: File): List<File> {
        val out = File(work, ".out").apply { mkdirs() }
        val files = work.walkTopDown().filter { it.isFile && !it.absolutePath.startsWith(out.absolutePath) }
            .filter { f -> iaJunk.none { f.name.endsWith(it) } && !f.name.endsWith(".parts") && !f.name.startsWith(".") }.toList()
        val result = mutableListOf<File>()
        for (f in files) {
            var dest = File(out, f.name)
            var n = 1
            while (dest.exists()) { dest = File(out, "${f.nameWithoutExtension} ($n)${if (f.extension.isEmpty()) "" else "." + f.extension}"); n++ }
            if (!f.renameTo(dest)) { f.copyTo(dest); f.delete() }
            result.add(dest)
        }
        return result
    }

    /** One file over https (Archive / Commons only). progress(percent, detail). */
    fun direct(job: Job, url: String, work: File, progress: (Double, String) -> Unit): List<File> {
        if (!allowedDirect(url)) throw Exception("This address is not allowed")
        work.mkdirs()
        val name = (url.toHttpUrlOrNull()?.pathSegments?.lastOrNull() ?: "file").replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "file" }
        http.newCall(Request.Builder().url(url).header("User-Agent", UA).build()).execute().use { r ->
            if (!allowedDirect(r.request.url.toString())) throw Exception("Redirected to a site that is not allowed")
            if (!r.isSuccessful) throw Exception("The site answered HTTP ${r.code}")
            val body = r.body ?: throw Exception("Empty answer")
            val total = body.contentLength()
            val f = File(work, name)
            var done = 0L
            val t0 = System.currentTimeMillis()
            var last = 0L
            body.byteStream().use { input ->
                f.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (job.cancelled) throw Cancelled()
                        val k = input.read(buf)
                        if (k < 0) break
                        out.write(buf, 0, k)
                        done += k
                        val now = System.currentTimeMillis()
                        if (now - last > 700) {
                            last = now
                            val speed = done * 1000.0 / maxOf(now - t0, 100)
                            progress(if (total > 0) done * 100.0 / total else 0.0,
                                (if (total > 0) "${human(done.toDouble())} of ${human(total.toDouble())}" else human(done.toDouble())) + " · ${human(speed)}/s")
                        }
                    }
                }
            }
        }
        return collect(work)
    }

    // ---------- SK engine (libtorrent4j)
    @Volatile private var session: SessionManager? = null
    @Volatile var engineError: String? = null

    @Synchronized
    fun engine(): SessionManager? {
        session?.let { return it }
        if (engineError != null) return null
        return try {
            val sp = SettingsPack()
                .listenInterfaces("0.0.0.0:0,[::]:0")
                .setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
                .setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
                .setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), true)
                .setString(settings_pack.string_types.user_agent.swigValue(), "SK Downloader")
            sp.setEnableDht(true)
            val sm = SessionManager(false)
            sm.start(SessionParams(sp))
            session = sm
            sm
        } catch (e: Throwable) { // native library missing (e.g. x86 emulator)
            engineError = "${e.javaClass.simpleName}: ${e.message}"
            null
        }
    }

    fun engineAvailable() = engine() != null

    private fun remove(job: Job, delete: Boolean) {
        val h = job.handle ?: return
        job.handle = null
        try {
            val s = session ?: return
            if (delete) s.swig().remove_torrent(h.swig(), session_handle.delete_files) else s.swig().remove_torrent(h.swig())
        } catch (e: Throwable) { }
    }

    /**
     * Whole Archive item ([torrentUrl]), a magnet link or .torrent bytes. Stops sharing when done.
     * progress(percent, detail, paused, name)
     */
    fun engineDownload(job: Job, work: File, magnet: String?, data: ByteArray?, torrentUrl: String?,
                       progress: (Double, String, Boolean, String?) -> Unit): List<File> {
        val sm = engine() ?: throw Exception("The SK engine is not available on this phone")
        work.mkdirs()
        val bytes = when {
            torrentUrl != null -> { if (!allowedDirect(torrentUrl)) throw Exception("This address is not allowed"); getBytes(torrentUrl, MAX_TORRENT_FILE) }
            else -> data
        }
        val atp = if (magnet != null) AddTorrentParams.parseMagnetUri(magnet) else AddTorrentParams().apply { torrentInfo = TorrentInfo.bdecode(bytes!!) }
        atp.savePath = work.absolutePath
        val ec = error_code()
        val th = sm.swig().add_torrent(atp.swig(), ec)
        if (ec.value() != 0) throw Exception(ec.message())
        val h = TorrentHandle(th)
        job.handle = h
        var quietSince = System.currentTimeMillis()
        try {
            while (true) {
                if (job.cancelled) throw Cancelled()
                val s = h.status()
                val st = s.state()
                if (s.hasMetadata() && (s.isSeeding || s.isFinished || st == TorrentStatus.State.SEEDING || st == TorrentStatus.State.FINISHED) &&
                    s.progress() >= 0.999f) break
                if (s.downloadRate() > 0 || s.numPeers() > 0) quietSince = System.currentTimeMillis()
                val paused = s.flags().and_(TorrentFlags.PAUSED).non_zero()
                var detail = if (s.hasMetadata()) "${human(s.totalWantedDone().toDouble())} of ${human(s.totalWanted().toDouble())} · ${s.numPeers()} people"
                    else "Getting details… ${s.numPeers()} people"
                if (s.downloadRate() > 0) detail += " · ${human(s.downloadRate().toDouble())}/s"
                if (!s.hasMetadata() && System.currentTimeMillis() - quietSince > 120_000)
                    detail = "Nobody is sharing this right now — it may start later. Keep it going or cancel."
                progress(s.progress() * 100.0, detail, paused, s.name().ifEmpty { null })
                Thread.sleep(1000)
            }
            progress(100.0, "Moving files…", false, null)
            remove(job, false)
            Thread.sleep(500)
            val files = collect(work)
            if (files.isEmpty()) throw Exception("Finished, but no file was found")
            return files
        } catch (e: Exception) {
            remove(job, true)
            throw e
        }
    }

    fun pause(id: String, on: Boolean): Boolean {
        val h = jobs[id]?.handle ?: return false
        if (on) { h.unsetFlags(TorrentFlags.AUTO_MANAGED); h.pause() } else h.resume()
        return true
    }

    fun cancel(id: String): Boolean {
        val j = jobs[id] ?: return false
        j.cancelled = true
        return true
    }
}
