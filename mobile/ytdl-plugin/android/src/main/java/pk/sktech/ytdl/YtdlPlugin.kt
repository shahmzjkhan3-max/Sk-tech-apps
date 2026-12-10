package pk.sktech.ytdl

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.provider.Settings
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.result.ActivityResult
import androidx.core.content.FileProvider
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.util.concurrent.Executors

/**
 * SK Downloader engine: yt-dlp + FFmpeg running on the phone (youtubedl-android).
 * The web UI (www/app.js) builds the yt-dlp options; this plugin runs them, reports progress,
 * and puts the finished files where the user wants them.
 */
@CapacitorPlugin(name = "Ytdl")
class YtdlPlugin : Plugin() {
    private val worker get() = downloads // one download at a time (shared, so it survives the screen)
    private val io = Executors.newSingleThreadExecutor() // saving files, never stuck behind a download
    @Volatile private var alive = true // false once this screen (and its JavaScript) is gone
    @Volatile private var onScreen = true
    private val editor = Executors.newSingleThreadExecutor() // one edit at a time, alongside downloads
    private val cancelledEdits = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var ready = false
    private var sharedText: String? = null
    private var openedFile: JSObject? = null

    // ---------- links shared from YouTube / Facebook / any app ----------
    override fun load() {
        current = this
        CrashReport.install(context)
        activity?.let { CrashReport.showIfAny(it) }
        readShare(activity?.intent)
        Finder.ytSearch = { q, n, newest ->
            ensureReady()
            val req = YoutubeDLRequest((if (newest) "ytsearchdate" else "ytsearch") + "$n:$q")
            req.addOption("--flat-playlist"); req.addOption("-J"); req.addOption("--no-warnings")
            YoutubeDL.execute(req, "yts" + System.nanoTime(), false) { _, _, _ -> }.out
        }
    }

    override fun handleOnResume() { super.handleOnResume(); onScreen = true }
    override fun handleOnPause() { super.handleOnPause(); onScreen = false }
    override fun handleOnDestroy() {
        alive = false; onScreen = false
        if (current == this) current = null
        super.handleOnDestroy()
    }

    override fun handleOnNewIntent(intent: Intent) {
        super.handleOnNewIntent(intent)
        readShare(intent)
    }

    private fun readShare(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW && intent.data != null) {
            // "Open with SK Downloader" on a video / audio file
            val uri = intent.data!!
            val o = JSObject().put("uri", uri.toString()).put("mime", intent.type ?: context.contentResolver.getType(uri))
                .put("name", displayName(uri) ?: uri.lastPathSegment)
            openedFile = o
            notifyListeners("opened", o, true)
            return
        }
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        sharedText = text
        notifyListeners("shared", JSObject().put("text", text), true)
    }

    @PluginMethod
    fun takeShared(call: PluginCall) {
        call.resolve(JSObject().put("text", sharedText))
        sharedText = null
    }

    @PluginMethod
    fun takeOpened(call: PluginCall) {
        call.resolve(openedFile ?: JSObject())
        openedFile = null
    }

    // ---------- remote: see & control your computers ----------
    @PluginMethod
    fun openRemote(call: PluginCall) {
        activity.startActivity(Intent(context, RemoteActivity::class.java))
        call.resolve()
    }

    // SK Call and SK Find Me are now SEPARATE apps (pk.sktech.call / pk.sktech.find), so the
    // downloader no longer opens them. Their shared Kotlin still lives here only as the source the
    // standalone app builds copy from; it is not wired into this app.

    // ---------- host: let your OWN other phone see & control THIS phone ----------
    @PluginMethod
    fun remoteHostStatus(call: PluginCall) {
        call.resolve(JSObject()
            .put("enabled", RemoteHost.isEnabled(context))
            .put("hasPassword", RemoteHost.hasPassword(context))
            .put("accessibility", RemoteInputService.available())
            .put("running", RemoteHostService.instance != null)
            .put("skId", RemoteHost.skIdOf(context))
            .put("prettyId", RemoteHost.prettyId(context)))
    }

    @PluginMethod
    fun remoteHostSetPassword(call: PluginCall) {
        val pw = call.getString("pw") ?: ""
        if (pw.length < 4) { call.reject("Password must be at least 4 characters."); return }
        RemoteHost.setPassword(context, pw)
        call.resolve()
    }

    @PluginMethod
    fun remoteHostEnable(call: PluginCall) {
        if (!RemoteHost.hasPassword(context)) { call.reject("Set a password for this phone first."); return }
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(call, mgr.createScreenCaptureIntent(), "onHostProjection")
    }

    @ActivityCallback
    private fun onHostProjection(call: PluginCall?, result: ActivityResult) {
        if (result.resultCode != Activity.RESULT_OK || result.data == null) { call?.resolve(JSObject().put("enabled", false)); return }
        RemoteHost.setEnabled(context, true)
        RemoteHostService.start(context, result.resultCode, result.data!!)
        call?.resolve(JSObject().put("enabled", true))
    }

    @PluginMethod
    fun remoteHostStop(call: PluginCall) {
        RemoteHost.setEnabled(context, false)
        RemoteHostService.stop(context)
        call.resolve()
    }

    @PluginMethod
    fun openAccessibilitySettings(call: PluginCall) {
        activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        call.resolve()
    }

    // ---------- owner device control (block/unblock any phone running this app) ----------
    @PluginMethod
    fun deviceCheckin(call: PluginCall) {
        val g = DeviceGuard(context)
        // answer instantly from the cached state, then refresh from the relay in the background
        call.resolve(JSObject().put("active", !g.blockedCached()).put("devId", g.deviceId()))
        io.execute { try { g.checkin() } catch (e: Exception) {} }
    }

    @PluginMethod
    fun deviceStatus(call: PluginCall) {
        io.execute {
            val active = try { DeviceGuard(context).checkin() } catch (e: Exception) { !DeviceGuard(context).blockedCached() }
            call.resolve(JSObject().put("active", active))
        }
    }

    @PluginMethod
    fun deviceAdminList(call: PluginCall) {
        val key = call.getString("key") ?: ""
        io.execute {
            val arr = DeviceGuard(context).adminList(key)
            if (arr == null) call.reject("badkey")
            else call.resolve(JSObject().put("devices", JSArray(arr.toString())))
        }
    }

    @PluginMethod
    fun deviceAdminSet(call: PluginCall) {
        val key = call.getString("key") ?: ""
        val devId = call.getString("devId") ?: ""
        val active = call.getBoolean("active", true) ?: true
        io.execute {
            val ok = DeviceGuard(context).adminSetActive(key, devId, active)
            if (ok) call.resolve() else call.reject("failed")
        }
    }

    @PluginMethod
    fun deviceAdminRemove(call: PluginCall) {
        val key = call.getString("key") ?: ""
        val devId = call.getString("devId") ?: ""
        io.execute {
            val ok = DeviceGuard(context).adminRemove(key, devId)
            if (ok) call.resolve() else call.reject("failed")
        }
    }

    // ---------- secure browser ----------
    @PluginMethod
    fun openPrivacy(call: PluginCall) {
        activity.startActivity(Intent(activity, PrivacyActivity::class.java))
        call.resolve()
    }

    @PluginMethod
    fun openBrowser(call: PluginCall) {
        val intent = Intent(context, BrowserActivity::class.java)
            .putExtra("url", call.getString("url"))
            .putExtra("private", call.getBoolean("private", true))
        startActivityForResult(call, intent, "onBrowserDone")
    }

    @ActivityCallback
    private fun onBrowserDone(call: PluginCall?, result: ActivityResult) {
        val data = result.data
        call?.resolve(JSObject().put("url", data?.getStringExtra("url")).put("title", data?.getStringExtra("title")))
    }

    // ---------- player ----------
    @PluginMethod
    fun play(call: PluginCall) {
        val target = call.getString("uri") ?: return call.reject("No file")
        val uri = if (target.startsWith("/")) Uri.fromFile(File(target)) else Uri.parse(target)
        val intent = Intent(context, PlayerActivity::class.java)
            .putExtra("uri", uri.toString())
            .putExtra("title", call.getString("title") ?: "")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivityForResult(call, intent, "onPlayerDone")
    }

    @ActivityCallback
    private fun onPlayerDone(call: PluginCall?, result: ActivityResult) {
        call?.resolve(JSObject().put("error", result.data?.getStringExtra("error")))
    }

    /** Pick any video / audio file on the phone. */
    @PluginMethod
    fun pickMedia(call: PluginCall) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "audio/*"))
        }
        startActivityForResult(call, intent, "onMediaPicked")
    }

    @ActivityCallback
    private fun onMediaPicked(call: PluginCall?, result: ActivityResult) {
        if (call == null) return
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null) { call.resolve(JSObject()); return }
        try {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) { /* not all pickers allow it */ }
        call.resolve(JSObject().put("uri", uri.toString()).put("name", displayName(uri) ?: "file")
            .put("mime", context.contentResolver.getType(uri)))
    }

    /** Length in seconds and whether there is a picture (for the editor). */
    @PluginMethod
    fun mediaInfo(call: PluginCall) {
        val target = call.getString("uri") ?: return call.reject("No file")
        editor.execute {
            val r = MediaMetadataRetriever()
            try {
                if (target.startsWith("/")) r.setDataSource(target) else r.setDataSource(context, Uri.parse(target))
                val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val video = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
                call.resolve(JSObject().put("duration", ms / 1000.0).put("video", video)
                    .put("width", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))
                    .put("height", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)))
            } catch (e: Exception) {
                call.resolve(JSObject().put("duration", 0).put("video", true))
            } finally {
                try { r.release() } catch (e: Exception) {}
            }
        }
    }

    // ---------- editor (FFmpeg) ----------
    @PluginMethod
    fun encoders(call: PluginCall) {
        editor.execute {
            try {
                ensureReady()
                call.resolve(JSObject().put("list", JSArray(Ffmpeg.encoders(context).toList())))
            } catch (e: Exception) {
                call.reject("FFmpeg could not start: ${e.message}")
            }
        }
    }

    /**
     * uri (content:// or a file path), args (FFmpeg options with "{in}" / "{out}"), ext, name, id,
     * duration (expected output length, for the progress bar). Result: {path, name, size, mime}.
     */
    @PluginMethod
    fun edit(call: PluginCall) {
        val src = call.getString("uri") ?: return call.reject("No file")
        val id = call.getString("id") ?: System.currentTimeMillis().toString()
        val args = call.getArray("args", JSArray())!!.toList<String>()
        val ext = call.getString("ext") ?: "mp4"
        val name = (call.getString("name") ?: "edited").replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80)
        val expected = call.getDouble("duration") ?: 0.0
        call.setKeepAlive(false)
        editor.execute {
            val dir = File(context.cacheDir, "edit/$id")
            var copiedFile: File? = null
            try {
                ensureReady()
                dir.deleteRecursively(); dir.mkdirs()
                val input: File = if (src.startsWith("/")) File(src) else {
                    val uri = Uri.parse(src)
                    val inName = (displayName(uri) ?: "input").replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    val f = File(dir, "in_$inName")
                    context.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
                    copiedFile = f
                    f
                }
                val out = File(dir, "$name.$ext")
                val full = args.map { when (it) { "{in}" -> input.absolutePath; "{out}" -> out.absolutePath; else -> it } }
                var last = -1
                val err = Ffmpeg.run(context, id, full, expected) { pct ->
                    if (pct.toInt() != last) {
                        last = pct.toInt()
                        notifyListeners("editProgress", JSObject().put("id", id).put("percent", pct))
                    }
                }
                if (cancelledEdits.remove(id)) throw CancelledEdit()
                if (err != null || !out.exists() || out.length() == 0L) throw Exception(err ?: "No file was made")
                call.resolve(JSObject().put("path", out.absolutePath).put("name", out.name)
                    .put("size", out.length()).put("mime", mimeOf(out.name)))
            } catch (e: CancelledEdit) {
                dir.deleteRecursively(); call.reject("Cancelled")
            } catch (e: Exception) {
                dir.deleteRecursively(); call.reject(e.message ?: "Editing failed")
            } finally {
                copiedFile?.delete()
            }
        }
    }

    @PluginMethod
    fun cancelEdit(call: PluginCall) {
        val id = call.getString("id") ?: return call.reject("No id")
        cancelledEdits.add(id)
        call.resolve(JSObject().put("cancelled", Ffmpeg.cancel(id)))
    }

    private class CancelledEdit : Exception()

    // ---------- app settings copy (survives any clearing of the page storage) ----------
    @PluginMethod
    fun backupSettings(call: PluginCall) {
        val data = call.getString("data") ?: "{}"
        if (data.length > 2_000_000) { call.reject("too big"); return }
        context.getSharedPreferences("sk_app_settings", android.content.Context.MODE_PRIVATE).edit().putString("data", data).apply()
        call.resolve()
    }

    @PluginMethod
    fun restoreSettings(call: PluginCall) {
        val data = context.getSharedPreferences("sk_app_settings", android.content.Context.MODE_PRIVATE).getString("data", null)
        call.resolve(JSObject().put("data", data))
    }

    // ---------- engine ----------
    @Synchronized
    private fun ensureReady() {
        if (ready) return
        YoutubeDL.init(context)
        FFmpeg.init(context)
        ready = true
    }

    @PluginMethod
    fun init(call: PluginCall) {
        io.execute {
            try {
                ensureReady()
                call.resolve(JSObject().put("version", YoutubeDL.versionName(context) ?: YoutubeDL.version(context)))
            } catch (e: Exception) {
                call.reject("Could not start the downloader engine: ${e.message}")
            }
        }
    }

    /** Gets the newest yt-dlp so sites that changed keep working. */
    @PluginMethod
    fun update(call: PluginCall) {
        worker.execute {
            try {
                ensureReady()
                val status = YoutubeDL.updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)
                call.resolve(JSObject().put("status", status?.name ?: "UNKNOWN")
                    .put("version", YoutubeDL.versionName(context) ?: YoutubeDL.version(context)))
            } catch (e: Exception) {
                call.reject("Update failed: ${e.message}")
            }
        }
    }

    /**
     * url, id, kind, args (yt-dlp options from the UI). Downloads into the app's cache first.
     * Jobs queue up here and keep going in the background (DownloadService). If the app is closed
     * before a job ends, the file is saved to Download/SK Downloader and shown on the next start.
     */
    @PluginMethod
    fun download(call: PluginCall) {
        val url = call.getString("url")
        val id = call.getString("id") ?: System.currentTimeMillis().toString()
        val kind = call.getString("kind") ?: "video"
        val args = call.getArray("args", JSArray())!!.toList<String>()
        if (url.isNullOrBlank()) { call.reject("No link"); return }
        askNotificationPermission()
        val ctx = context.applicationContext
        val owner = this
        active[id] = Active(id, url, kind)
        DownloadService.start(ctx)
        worker.execute {
            val work = File(ctx.cacheDir, "dl/$id")
            try {
                if (cancelled.remove(id)) throw YoutubeDL.CanceledException()
                active[id]?.started = true
                emit("progress", JSObject().put("id", id).put("percent", 0.0).put("eta", -1).put("line", ""))
                DownloadService.refresh(ctx, true)
                ensureReady()
                work.deleteRecursively(); work.mkdirs()
                val req = YoutubeDLRequest(url)
                req.addCommands(args)
                req.addOption("--no-playlist")
                req.addOption("--no-mtime")
                // Network resilience: a transient "[Errno 111] Connection refused" / timeout (weak phone
                // net, or a server that briefly refuses) should auto-retry instead of failing the whole
                // download. These make yt-dlp keep trying the connection and each fragment a few times.
                req.addOption("--retries", "15")
                req.addOption("--fragment-retries", "15")
                req.addOption("--retry-sleep", "3")
                req.addOption("--socket-timeout", "30")
                req.addOption("-o", work.absolutePath + "/%(title).80B [%(id)s].%(ext)s")
                YoutubeDL.execute(req, id, false) { progress, eta, line ->
                    active[id]?.percent = progress.toDouble()
                    DownloadService.refresh(ctx)
                    emit("progress", JSObject().put("id", id).put("percent", progress.toDouble()).put("eta", eta).put("line", line))
                }
                val files = work.listFiles()?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") } ?: emptyList()
                if (files.isEmpty()) throw Exception("The download finished but no file was made.")
                if (owner.alive) {
                    val out = JSArray()
                    for (f in files) out.put(JSObject().put("path", f.absolutePath).put("name", f.name)
                        .put("size", f.length()).put("mime", mimeOf(f.name)))
                    call.resolve(JSObject().put("files", out))
                    if (!owner.onScreen) DownloadService.finished(ctx, "✅ Download finished", files.joinToString("\n") { it.name } +
                        "\nOpen SK Downloader to see it.", true)
                } else {
                    // the app was closed: save it ourselves and tell the next screen
                    for (f in files) {
                        val size = f.length()
                        val saved = writeToDownloads(ctx, f)
                        recordAway(ctx, saved.put("mime", mimeOf(f.name)).put("size", size))
                        DownloadService.finished(ctx, "✅ Downloaded", "${f.name}\nSaved in Download/SK Downloader", true,
                            Uri.parse(saved.getString("uri")), mimeOf(f.name))
                    }
                    work.deleteRecursively()
                    emit("away", JSObject().put("id", id).put("ok", true))
                }
            } catch (e: YoutubeDL.CanceledException) {
                work.deleteRecursively()
                call.reject("Cancelled")
                emit("away", JSObject().put("id", id).put("ok", false).put("error", "Cancelled"))
            } catch (e: Exception) {
                work.deleteRecursively()
                val msg = cleanError(e.message)
                call.reject(msg)
                if (!owner.alive || !owner.onScreen) DownloadService.finished(ctx, "❌ Download failed", "${Uri.parse(url).host ?: url}\n$msg", false)
                emit("away", JSObject().put("id", id).put("ok", false).put("error", msg))
            } finally {
                active.remove(id)
                cancelled.remove(id)
                DownloadService.refresh(ctx, true)
            }
        }
    }

    // ---------- 🔎 SK Finder (free, legal sources + SK engine) ----------
    @PluginMethod
    fun finderInfo(call: PluginCall) {
        finderPool.execute {
            val ok = Finder.engineAvailable()
            call.resolve(JSObject().put("engine", ok).put("error", Finder.engineError))
        }
    }

    @PluginMethod
    fun finderSearch(call: PluginCall) {
        val q = call.getString("q") ?: ""
        val src = call.getString("src") ?: "all"
        finderPool.execute {
            try { call.resolve(JSObject.fromJSONObject(Finder.search(q, src))) } catch (e: Exception) { call.reject(e.message ?: "Search failed") }
        }
    }

    @PluginMethod
    fun finderFiles(call: PluginCall) {
        val id = call.getString("id") ?: ""
        finderPool.execute {
            try { call.resolve(JSObject().put("files", Finder.archiveFiles(id))) } catch (e: Exception) {
                call.reject("Could not read the file list (${e.javaClass.simpleName})")
            }
        }
    }

    @PluginMethod
    fun finderPickTorrent(call: PluginCall) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }
        startActivityForResult(call, intent, "onTorrentPicked")
    }

    @ActivityCallback
    private fun onTorrentPicked(call: PluginCall?, result: ActivityResult) {
        if (call == null) return
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null) { call.resolve(JSObject()); return }
        call.resolve(JSObject().put("uri", uri.toString()).put("name", displayName(uri) ?: "file.torrent"))
    }

    @PluginMethod
    fun finderPause(call: PluginCall) {
        val id = call.getString("id") ?: return call.reject("No id")
        call.resolve(JSObject().put("ok", Finder.pause(id, call.getBoolean("on", true) == true)))
    }

    /** kind: url (one file) · archive (whole item, id) · magnet · torrent (uri of a .torrent file). Resolves like download(). */
    @PluginMethod
    fun finderGet(call: PluginCall) {
        val id = call.getString("id") ?: return call.reject("No id")
        val kind = call.getString("kind") ?: ""
        val title = (call.getString("title") ?: "").ifBlank { "Download" }.take(200)
        val url = call.getString("url") ?: ""
        val ident = call.getString("ident") ?: ""
        val magnet = (call.getString("magnet") ?: "").trim()
        var data: ByteArray? = null
        when (kind) {
            "url" -> if (!Finder.allowedDirect(url)) return call.reject("This address is not allowed")
            "archive" -> if (!Finder.validId(ident)) return call.reject("Bad item")
            "magnet" -> if (!Finder.validMagnet(magnet)) return call.reject("This is not a magnet link (magnet:?xt=urn:btih:…)")
            "torrent" -> {
                data = try {
                    context.contentResolver.openInputStream(Uri.parse(call.getString("uri")))!!.use { s ->
                        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(65536)
                        while (out.size() <= Finder.MAX_TORRENT_FILE) { val k = s.read(buf); if (k < 0) break; out.write(buf, 0, k) }
                        out.toByteArray()
                    }
                } catch (e: Exception) { null }
                if (data == null || data.isEmpty() || data.size > Finder.MAX_TORRENT_FILE || data[0] != 'd'.code.toByte())
                    return call.reject("Choose a .torrent file")
            }
            else -> return call.reject("Unknown kind")
        }
        askNotificationPermission()
        val ctx = context.applicationContext
        val owner = this
        val job = Finder.Job(id)
        Finder.jobs[id] = job
        active[id] = Active(id, title, "finder").apply { started = true }
        DownloadService.start(ctx)
        finderPool.execute {
            val work = File(ctx.cacheDir, "finder/$id")
            fun report(pct: Double, detail: String, paused: Boolean, name: String?) {
                active[id]?.percent = pct
                DownloadService.refresh(ctx)
                emit("progress", JSObject().put("id", id).put("percent", pct).put("eta", -1).put("line", "finder")
                    .put("detail", detail).put("paused", paused).put("name", name ?: ""))
            }
            try {
                work.deleteRecursively()
                if (kind != "url" && !Finder.engineAvailable()) throw Exception("The SK engine is not available on this phone — use the single files (📄 Files) instead.")
                report(0.0, if (kind == "url") "Starting…" else "Finding people who share it…", false, null)
                val files = when (kind) {
                    "url" -> Finder.direct(job, url, work) { p, d -> report(p, d, false, null) }
                    "archive" -> Finder.engineDownload(job, work, null, null, "https://archive.org/download/$ident/${ident}_archive.torrent") { p, d, z, _ -> report(p, d, z, null) }
                    "magnet" -> Finder.engineDownload(job, work, magnet, null, null) { p, d, z, n -> report(p, d, z, n) }
                    else -> Finder.engineDownload(job, work, null, data, null) { p, d, z, n -> report(p, d, z, n) }
                }
                if (owner.alive) {
                    val out = JSArray()
                    for (f in files) out.put(JSObject().put("path", f.absolutePath).put("name", f.name).put("size", f.length()).put("mime", mimeOf(f.name)))
                    call.resolve(JSObject().put("files", out))
                    if (!owner.onScreen) DownloadService.finished(ctx, "✅ Download finished", files.joinToString("\n") { it.name } +
                        "\nOpen SK Downloader to see it.", true)
                } else {
                    for (f in files) {
                        val size = f.length()
                        val saved = writeToDownloads(ctx, f)
                        recordAway(ctx, saved.put("mime", mimeOf(f.name)).put("size", size))
                        DownloadService.finished(ctx, "✅ Downloaded", "${f.name}\nSaved in Download/SK Downloader", true,
                            Uri.parse(saved.getString("uri")), mimeOf(f.name))
                    }
                    work.deleteRecursively()
                    emit("away", JSObject().put("id", id).put("ok", true))
                }
            } catch (e: Finder.Cancelled) {
                work.deleteRecursively()
                call.reject("Cancelled")
                emit("away", JSObject().put("id", id).put("ok", false).put("error", "Cancelled"))
            } catch (e: Exception) {
                work.deleteRecursively()
                val msg = (e.message ?: e.javaClass.simpleName).take(300)
                call.reject(msg)
                if (!owner.alive || !owner.onScreen) DownloadService.finished(ctx, "❌ Download failed", "$title\n$msg", false)
                emit("away", JSObject().put("id", id).put("ok", false).put("error", msg))
            } finally {
                active.remove(id)
                Finder.jobs.remove(id)
                DownloadService.refresh(ctx, true)
            }
        }
    }

    @PluginMethod
    fun cancel(call: PluginCall) {
        val id = call.getString("id") ?: return call.reject("No id")
        call.resolve(JSObject().put("cancelled", cancelOne(id)))
    }

    /** Downloads still running or waiting (e.g. started before the app was reopened). */
    @PluginMethod
    fun activeJobs(call: PluginCall) {
        val list = JSArray()
        active.values.toList().forEach {
            list.put(JSObject().put("id", it.id).put("url", it.url).put("kind", it.kind).put("percent", it.percent).put("started", it.started))
        }
        call.resolve(JSObject().put("jobs", list))
    }

    /** Files that were saved while the app was closed (handed over once). */
    @PluginMethod
    fun takeFinished(call: PluginCall) {
        val p = context.getSharedPreferences("sk_dl", android.content.Context.MODE_PRIVATE)
        synchronized(Companion) {
            val list = org.json.JSONArray(p.getString("away", "[]"))
            p.edit().remove("away").apply()
            val out = JSArray()
            for (i in 0 until list.length()) out.put(JSObject.fromJSONObject(list.getJSONObject(i)))
            call.resolve(JSObject().put("files", out))
        }
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        val a = activity ?: return
        if (androidx.core.content.ContextCompat.checkSelfPermission(a, android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val p = context.getSharedPreferences("sk_dl", android.content.Context.MODE_PRIVATE)
        if (p.getBoolean("askedNotif", false)) return
        p.edit().putBoolean("askedNotif", true).apply()
        androidx.core.app.ActivityCompat.requestPermissions(a, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7301)
    }

    // ---------- where the file goes ----------
    /** Puts the file in Download/SK Downloader (shows in Files and Gallery). */
    @PluginMethod
    fun saveToDownloads(call: PluginCall) {
        val path = call.getString("path") ?: return call.reject("No file")
        io.execute {
            try {
                call.resolve(writeToDownloads(context, File(path)))
            } catch (e: Exception) {
                call.reject("Could not save: ${e.message}")
            }
        }
    }

    /** Android's own "Save as" screen: the user picks the folder and can rename the file. */
    @PluginMethod
    fun saveAs(call: PluginCall) {
        val path = call.getString("path") ?: return call.reject("No file")
        val f = File(path)
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeOf(f.name)
            putExtra(Intent.EXTRA_TITLE, f.name)
        }
        startActivityForResult(call, intent, "onSaveAsPicked")
    }

    @ActivityCallback
    private fun onSaveAsPicked(call: PluginCall?, result: ActivityResult) {
        if (call == null) return
        val dest = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || dest == null) {
            call.resolve(JSObject().put("saved", false)); return
        }
        val f = File(call.getString("path")!!)
        io.execute {
            try {
                context.contentResolver.openOutputStream(dest, "w")!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                f.delete()
                call.resolve(JSObject().put("saved", true).put("uri", dest.toString()).put("name", displayName(dest) ?: f.name))
            } catch (e: Exception) {
                call.reject("Could not save: ${e.message}")
            }
        }
    }

    /** Opens a saved file in the phone's video / music / file app. */
    @PluginMethod
    fun open(call: PluginCall) {
        try {
            val uri = Uri.parse(call.getString("uri"))
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, call.getString("mime") ?: context.contentResolver.getType(uri) ?: "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(Intent.createChooser(intent, "Open with"))
            call.resolve()
        } catch (e: Exception) {
            call.reject("No app can open this file: ${e.message}")
        }
    }

    @PluginMethod
    fun share(call: PluginCall) {
        try {
            val uri = Uri.parse(call.getString("uri"))
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = call.getString("mime") ?: "*/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(intent, "Share"))
            call.resolve()
        } catch (e: Exception) {
            call.reject("Could not share: ${e.message}")
        }
    }

    /** Delete a downloaded file: works for a saved file (content URI from Downloads / "Save as")
     *  and for a not-yet-saved cache copy (raw path). */
    @PluginMethod
    fun deleteFile(call: PluginCall) {
        val uriStr = call.getString("uri")
        val path = call.getString("path")
        io.execute {
            try {
                var ok = false
                if (!path.isNullOrBlank()) {
                    val f = File(path)
                    ok = !f.exists() || f.delete()
                }
                if (!uriStr.isNullOrBlank()) {
                    val uri = Uri.parse(uriStr)
                    ok = when (uri.scheme) {
                        "file" -> uri.path?.let { val f = File(it); !f.exists() || f.delete() } ?: false
                        "content" -> try {
                            if (DocumentsContract.isDocumentUri(context, uri))
                                DocumentsContract.deleteDocument(context.contentResolver, uri)
                            else context.contentResolver.delete(uri, null, null) > 0
                        } catch (e: Exception) {
                            try { context.contentResolver.delete(uri, null, null) > 0 } catch (e2: Exception) { false }
                        }
                        else -> false
                    }
                }
                if (ok) call.resolve(JSObject().put("deleted", true))
                else call.reject("File delete nahi hui (shayad pehle hi hat chuki hai, ya phone ne ijazat nahi di).")
            } catch (e: Exception) {
                call.reject("Delete nahi ho saki: ${e.message}")
            }
        }
    }

    // ---------- helpers ----------
    private fun mimeOf(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    private fun displayName(uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (e: Exception) { null }

    private fun cleanError(msg: String?): String {
        val m = (msg ?: "Download failed").replace(Regex("\u001B\\[[0-9;]*m"), "")
        val line = m.lines().lastOrNull { it.contains("ERROR") } ?: m.lines().firstOrNull { it.isNotBlank() } ?: m
        return line.take(300)
    }

    class Active(val id: String, val url: String, val kind: String) {
        @Volatile var percent = 0.0
        @Volatile var started = false
    }

    companion object {
        /** One download at a time, shared by every screen of the app. */
        val downloads = Executors.newSingleThreadExecutor()
        /** SK Finder: searches and its downloads (several at once, alongside yt-dlp). */
        val finderPool = Executors.newCachedThreadPool()
        val active: MutableMap<String, Active> = java.util.Collections.synchronizedMap(LinkedHashMap())
        private val cancelled = java.util.Collections.synchronizedSet(HashSet<String>())
        @Volatile private var current: YtdlPlugin? = null

        /** Sends an event to the screen that is open now (if any). */
        private fun emit(event: String, data: JSObject) {
            val p = current ?: return
            if (p.alive) try { p.notifyListeners(event, data) } catch (e: Exception) { }
        }

        private fun cancelOne(id: String): Boolean {
            val job = active[id] ?: return false
            if (job.kind == "finder") return Finder.cancel(id)
            if (job.started) return YoutubeDL.destroyProcessById(id)
            cancelled.add(id)
            return true
        }

        fun cancelAll() { active.keys.toList().forEach { cancelOne(it) } }

        private fun recordAway(ctx: android.content.Context, file: JSObject) {
            val p = ctx.getSharedPreferences("sk_dl", android.content.Context.MODE_PRIVATE)
            synchronized(Companion) {
                val list = org.json.JSONArray(p.getString("away", "[]"))
                list.put(file)
                p.edit().putString("away", list.toString()).apply()
            }
        }

        private fun mimeType(name: String): String =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

        /** Puts the file in Download/SK Downloader (shows in Files and Gallery) and removes the cache copy. */
        fun writeToDownloads(context: android.content.Context, f: File): JSObject {
            val mime = mimeType(f.name)
            val uri: Uri
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, f.name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SK Downloader")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw Exception("Android refused to create the file")
                resolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } else {
                // Android 9 and older: the app's own Download folder (no permission needed)
                val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "SK Downloader").apply { mkdirs() }
                val dest = File(dir, f.name)
                f.copyTo(dest, overwrite = true)
                uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", dest)
            }
            f.delete()
            return JSObject().put("uri", uri.toString()).put("name", f.name).put("where", "Download/SK Downloader")
        }
    }
}
