package pk.sktech.ytdl

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption for the SK VPN pipe.
 *
 * Both phones derive the SAME AES-256 key from the one-time pairing code (the secret the home phone
 * shows once, typed into the away phone once). The relay never learns the code, so it can only move
 * sealed noise — it never sees any site, address or packet. Every frame is sealed with a fresh random
 * nonce using AES-GCM, which also authenticates it: a frame an attacker tampered with (or one sent
 * without the code) fails to open and is dropped.
 */
object SkVpnCrypto {
    private val rng = SecureRandom()

    /** AES-256 key from the pairing secret, salted with the room id so two pairings never collide. */
    fun deriveKey(secret: String, roomId: String): SecretKey {
        val salt = ("SKVPNv1:$roomId").toByteArray(Charsets.UTF_8)
        val spec = PBEKeySpec(secret.toCharArray(), salt, 120_000, 256)
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val raw = f.generateSecret(spec).encoded
        return SecretKeySpec(raw, "AES")
    }

    /** The relay room key (64 hex) the HOST registers for its line — derived, so reconnects match. */
    fun relayKey(secret: String, roomId: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val h = md.digest("SKVPN-relay:$roomId:$secret".toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(64)
        for (b in h) sb.append("%02x".format(b.toInt() and 0xff))
        return sb.toString()
    }

    /** Seal a plaintext frame: output = [12-byte nonce][ciphertext+tag]. */
    fun seal(key: SecretKey, plain: ByteArray): ByteArray {
        val iv = ByteArray(12); rng.nextBytes(iv)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ct = c.doFinal(plain)
        val out = ByteArray(12 + ct.size)
        System.arraycopy(iv, 0, out, 0, 12)
        System.arraycopy(ct, 0, out, 12, ct.size)
        return out
    }

    /** Open a sealed message; returns null if it is too short, tampered, or sealed with another key. */
    fun open(key: SecretKey, msg: ByteArray): ByteArray? {
        if (msg.size < 12 + 16) return null
        return try {
            val iv = msg.copyOfRange(0, 12)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            c.doFinal(msg, 12, msg.size - 12)
        } catch (e: Exception) {
            null
        }
    }
}
