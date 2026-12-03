package pk.sktech.ytdl

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs the FFmpeg program that ships with youtubedl-android (libffmpeg.so in the app's native
 * library folder, its libraries unpacked by FFmpeg.init into no_backup/youtubedl-android/packages).
 */
object Ffmpeg {
    private val running = ConcurrentHashMap<String, Process>()
    private var encoders: Set<String>? = null

    private fun command(ctx: Context, args: List<String>): ProcessBuilder {
        val bin = File(ctx.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        val pk = File(ctx.noBackupFilesDir, "youtubedl-android/packages")
        return ProcessBuilder(listOf(bin.absolutePath) + args).apply {
            redirectErrorStream(true)
            environment()["LD_LIBRARY_PATH"] = "${pk.absolutePath}/python/usr/lib:${pk.absolutePath}/ffmpeg/usr/lib"
            environment()["TMPDIR"] = ctx.cacheDir.absolutePath
            environment()["HOME"] = ctx.cacheDir.absolutePath
        }
    }

    /** Encoders this FFmpeg build has (libx264, libmp3lame, libopus, h264_mediacodec...). */
    @Synchronized
    fun encoders(ctx: Context): Set<String> {
        encoders?.let { return it }
        val out = command(ctx, listOf("-hide_banner", "-encoders")).start().inputStream.bufferedReader().readText()
        val found = Regex("^\\s*[VAS][.A-Z]{5}\\s+(\\S+)", RegexOption.MULTILINE).findAll(out).map { it.groupValues[1] }.toSet()
        encoders = found
        return found
    }

    /**
     * Runs ffmpeg; [onProgress] gets 0..100 (from "time=" against [expected] seconds, or the input's duration).
     * Returns the last lines of output when it fails, null on success.
     */
    fun run(ctx: Context, id: String, args: List<String>, expected: Double, onProgress: (Double) -> Unit): String? {
        val proc = command(ctx, listOf("-hide_banner", "-nostdin", "-y") + args).start()
        running[id] = proc
        val tail = ArrayDeque<String>()
        var total = expected
        val durRe = Regex("Duration: (\\d+):(\\d+):(\\d+(?:\\.\\d+)?)")
        val timeRe = Regex("time=(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)")
        try {
            proc.inputStream.bufferedReader().forEachLine { line ->
                if (total <= 0) durRe.find(line)?.let { total = secs(it) }
                timeRe.find(line)?.let { if (total > 0) onProgress((secs(it) / total * 100).coerceIn(0.0, 100.0)) }
                tail.addLast(line); if (tail.size > 12) tail.removeFirst()
            }
            val code = proc.waitFor()
            return if (code == 0) null else tail.filter { it.isNotBlank() }.takeLast(4).joinToString("\n").ifBlank { "FFmpeg stopped (code $code)" }
        } finally {
            running.remove(id)
        }
    }

    fun cancel(id: String): Boolean = running.remove(id)?.let { it.destroy(); true } ?: false

    private fun secs(m: MatchResult) = m.groupValues[1].toDouble() * 3600 + m.groupValues[2].toDouble() * 60 + m.groupValues[3].toDouble()
}
