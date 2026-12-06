package pk.sktech.ytdl

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * SK Find Me crypto. The family group is identified by the user's email + a group password that
 * every family device types once. From those two we derive:
 *   • a relay room id (so all the group's devices meet in the same room), and
 *   • a 256-bit AES-GCM key (so every location is end-to-end encrypted).
 *
 * The email and password themselves never leave the phone — only a one-way hash becomes the room id,
 * and the key never leaves either. So the relay (and anyone watching the network) only ever sees
 * encrypted noise and cannot tell whose group it is or where anyone is. Unlike Google's Find My,
 * the location data is not readable by the service.
 */
object SkLoc {
    private fun sha(s: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))

    private fun norm(email: String, password: String) = email.trim().lowercase() + "\n" + password

    /** 9-digit relay room for this group (same formula shape as an SK ID). */
    fun room(email: String, password: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(("SKR1-loc\n" + norm(email, password)).toByteArray(Charsets.UTF_8))
        return "%09d".format(BigInteger(1, d.copyOf(8)).mod(BigInteger.valueOf(1_000_000_000L)).toLong())
    }

    private fun key(email: String, password: String): ByteArray = sha("SKR1-lockey\n" + norm(email, password))

    /** Encrypt a location (or any text) payload for the group. Output = 12-byte nonce + AES-GCM. */
    fun seal(email: String, password: String, plain: ByteArray): ByteArray {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key(email, password), "AES"), GCMParameterSpec(128, nonce))
        return nonce + c.doFinal(plain)
    }

    /** Decrypt a group payload; null if it was not meant for this group (wrong key) or is corrupt. */
    fun open(email: String, password: String, data: ByteArray): ByteArray? = try {
        if (data.size < 13) null else {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key(email, password), "AES"), GCMParameterSpec(128, data.copyOf(12)))
            c.doFinal(data, 12, data.size - 12)
        }
    } catch (e: Exception) { null }
}
