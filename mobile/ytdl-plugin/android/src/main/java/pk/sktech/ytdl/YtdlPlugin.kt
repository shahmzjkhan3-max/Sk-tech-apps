package pk.sktech.ytdl

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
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
    private val worker = Executors.newSingleThreadExecutor() // one download at a time
    private val editor = Executors.newSingleThreadExecutor() // one edit at a time, alongside downloads
    private val cancelledEdits = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var ready = false
    private var sharedText: String? = null
    private var openedFile: JSObject? = null

    // ---------- links shared from YouTube / Facebook / any app ----------
    override fun load() {
        readShare(activity?.intent)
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

    // ---------- secure browser ----------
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
        worker.execute {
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

    /** url, id, args (yt-dlp options from the UI). Downloads into the app's cache first. */
    @PluginMethod
    fun download(call: PluginCall) {
        val url = call.getString("url")
        val id = call.getString("id") ?: System.currentTimeMillis().toString()
        val args = call.getArray("args", JSArray())!!.toList<String>()
        if (url.isNullOrBlank()) { call.reject("No link"); return }
        call.setKeepAlive(false)
        worker.execute {
            val work = File(context.cacheDir, "dl/$id")
            try {
                ensureReady()
                work.deleteRecursively(); work.mkdirs()
                val req = YoutubeDLRequest(url)
                req.addCommands(args)
                req.addOption("--no-playlist")
                req.addOption("--no-mtime")
                req.addOption("-o", work.absolutePath + "/%(title).80B [%(id)s].%(ext)s")
                YoutubeDL.execute(req, id, false) { progress, eta, line ->
                    notifyListeners("progress", JSObject().put("id", id).put("percent", progress.toDouble())
                        .put("eta", eta).put("line", line))
                }
                val files = work.listFiles()?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") } ?: emptyList()
                if (files.isEmpty()) throw Exception("The download finished but no file was made.")
                val out = JSArray()
                for (f in files) out.put(JSObject().put("path", f.absolutePath).put("name", f.name)
                    .put("size", f.length()).put("mime", mimeOf(f.name)))
                call.resolve(JSObject().put("files", out))
            } catch (e: YoutubeDL.CanceledException) {
                work.deleteRecursively()
                call.reject("Cancelled")
            } catch (e: Exception) {
                work.deleteRecursively()
                call.reject(cleanError(e.message))
            }
        }
    }

    @PluginMethod
    fun cancel(call: PluginCall) {
        val id = call.getString("id") ?: return call.reject("No id")
        call.resolve(JSObject().put("cancelled", YoutubeDL.destroyProcessById(id)))
    }

    // ---------- where the file goes ----------
    /** Puts the file in Download/SK Downloader (shows in Files and Gallery). */
    @PluginMethod
    fun saveToDownloads(call: PluginCall) {
        val path = call.getString("path") ?: return call.reject("No file")
        worker.execute {
            try {
                val f = File(path)
                val mime = mimeOf(f.name)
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
                call.resolve(JSObject().put("uri", uri.toString()).put("name", f.name)
                    .put("where", "Download/SK Downloader"))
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
        worker.execute {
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
}
