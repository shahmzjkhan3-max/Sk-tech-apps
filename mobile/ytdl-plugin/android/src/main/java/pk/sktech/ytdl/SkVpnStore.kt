package pk.sktech.ytdl

import android.content.Context
import java.security.SecureRandom

/** Tiny saved state for SK VPN: which role this phone plays and the one-time pairing secret. */
object SkVpnStore {
    private const val PREF = "skvpn"
    private val rng = SecureRandom()
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // no I/O/0/1 to avoid typos

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** "host", "client", or "" if not chosen yet. */
    fun role(ctx: Context): String = p(ctx).getString("role", "") ?: ""
    fun setRole(ctx: Context, r: String) { p(ctx).edit().putString("role", r).apply() }

    fun roomId(ctx: Context): String = p(ctx).getString("room", "") ?: ""
    fun secret(ctx: Context): String = p(ctx).getString("secret", "") ?: ""

    fun setPairing(ctx: Context, room: String, secret: String) {
        p(ctx).edit().putString("room", room).putString("secret", secret).apply()
    }

    /** host wants to stay available across reboots */
    fun hostOn(ctx: Context): Boolean = p(ctx).getBoolean("hostOn", false)
    fun setHostOn(ctx: Context, on: Boolean) { p(ctx).edit().putBoolean("hostOn", on).apply() }

    /** Make the home phone's pairing once: a 9-digit room id + a 12-char secret. */
    fun makeHostPairing(ctx: Context): Pair<String, String> {
        var room = roomId(ctx); var secret = secret(ctx)
        if (room.length != 9 || secret.isEmpty()) {
            val sb = StringBuilder()
            sb.append(('1' + rng.nextInt(9))) // first digit 1-9
            for (i in 0 until 8) sb.append(('0' + rng.nextInt(10)))
            room = sb.toString()
            val s = StringBuilder()
            for (i in 0 until 12) s.append(ALPHABET[rng.nextInt(ALPHABET.length)])
            secret = s.toString()
            setPairing(ctx, room, secret)
        }
        return Pair(room, secret)
    }

    /** The code shown on the home phone / typed into the away phone: "123456789-ABCD..." */
    fun pairingCode(room: String, secret: String): String = "$room-$secret"

    /** Parse a typed pairing code back into (room, secret), or null if it doesn't look right. */
    fun parseCode(code: String): Pair<String, String>? {
        val t = code.trim().uppercase().replace(" ", "")
        val dash = t.indexOf('-')
        if (dash != 9) return null
        val room = t.substring(0, 9)
        val secret = t.substring(dash + 1)
        if (!room.all { it.isDigit() } || secret.length < 8) return null
        return Pair(room, secret)
    }
}
