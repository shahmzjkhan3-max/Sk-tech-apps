package pk.sktech.ytdl

/**
 * Tiny, dependency-free voice codec so SK Call works on weak networks.
 *
 * The microphone gives us 16 kHz 16-bit PCM (~256 kbps). That is far too much for a poor mobile link,
 * so calls lag and stutter. Here we drop to 8 kHz (telephone band — speech stays clear) and pack it with
 * IMA ADPCM (4 bits/sample). Result: ~32 kbps, about 8× less data, which a bad network can actually carry.
 *
 * Each 40 ms frame is encoded independently (its own predictor in a 4-byte header), so a lost or late
 * packet never corrupts the frames that follow — exactly what you want on a lossy link. Everything stays
 * end-to-end encrypted on the wire; this only changes how the audio bytes are packed.
 */
object VoiceCodec {
    private val INDEX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)
    private val STEP = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66,
        73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 210, 230, 253, 279, 307, 337, 371, 408, 449,
        494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272,
        2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442,
        11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767)

    /** 16 kHz PCM bytes (little-endian, `len` valid bytes) → compressed 8 kHz ADPCM frame. */
    fun encode(pcm16: ByteArray, len: Int): ByteArray {
        val samples16 = len / 2
        val half = samples16 / 2
        if (half < 1) return ByteArray(4)
        // downsample 16 kHz → 8 kHz by averaging sample pairs (cheap anti-alias)
        val s = ShortArray(half)
        for (i in 0 until half) {
            val a = (pcm16[i * 4].toInt() and 0xff) or (pcm16[i * 4 + 1].toInt() shl 8)
            val b = (pcm16[i * 4 + 2].toInt() and 0xff) or (pcm16[i * 4 + 3].toInt() shl 8)
            s[i] = ((a + b) / 2).toShort()
        }
        val out = ByteArray(4 + (s.size - 1 + 1) / 2)
        var predictor = s[0].toInt()
        var index = 0
        out[0] = (predictor and 0xff).toByte()
        out[1] = ((predictor shr 8) and 0xff).toByte()
        out[2] = index.toByte()
        out[3] = 0
        var step = STEP[index]
        var oi = 4
        var hi = false
        var cache = 0
        for (i in 1 until s.size) {
            var diff = s[i].toInt() - predictor
            var sign = 0
            if (diff < 0) { sign = 8; diff = -diff }
            var code = 0
            var vp = step shr 3
            if (diff >= step) { code = 4; diff -= step; vp += step }
            if (diff >= (step shr 1)) { code = code or 2; diff -= step shr 1; vp += step shr 1 }
            if (diff >= (step shr 2)) { code = code or 1; vp += step shr 2 }
            predictor = (if (sign != 0) predictor - vp else predictor + vp).coerceIn(-32768, 32767)
            code = code or sign
            index = (index + INDEX[code]).coerceIn(0, 88)
            step = STEP[index]
            if (!hi) { cache = code and 0x0f; hi = true }
            else { out[oi++] = (((code and 0x0f) shl 4) or cache).toByte(); hi = false }
        }
        if (hi) out[oi++] = cache.toByte()
        return out
    }

    /** Compressed 8 kHz ADPCM frame → 16 kHz PCM bytes (little-endian) ready for AudioTrack. */
    fun decode(data: ByteArray): ByteArray {
        if (data.size < 4) return ByteArray(0)
        var predictor = (((data[0].toInt() and 0xff) or (data[1].toInt() shl 8)).toShort()).toInt()
        var index = (data[2].toInt() and 0xff).coerceIn(0, 88)
        var step = STEP[index]
        val nibbles = (data.size - 4) * 2
        val s = ShortArray(1 + nibbles)
        s[0] = predictor.toShort()
        var si = 1
        var di = 4
        var hi = false
        var cur = 0
        for (k in 0 until nibbles) {
            val code: Int
            if (!hi) { cur = data[di].toInt() and 0xff; code = cur and 0x0f; hi = true }
            else { code = (cur shr 4) and 0x0f; hi = false; di++ }
            var vp = step shr 3
            if (code and 4 != 0) vp += step
            if (code and 2 != 0) vp += step shr 1
            if (code and 1 != 0) vp += step shr 2
            predictor = (if (code and 8 != 0) predictor - vp else predictor + vp).coerceIn(-32768, 32767)
            index = (index + INDEX[code]).coerceIn(0, 88)
            step = STEP[index]
            s[si++] = predictor.toShort()
        }
        // upsample 8 kHz → 16 kHz with linear interpolation (smooth, no metallic edge)
        val out = ByteArray(s.size * 2 * 2)
        var oi = 0
        for (i in s.indices) {
            val a = s[i].toInt()
            val b = if (i + 1 < s.size) s[i + 1].toInt() else a
            val mid = (a + b) / 2
            out[oi++] = (a and 0xff).toByte(); out[oi++] = ((a shr 8) and 0xff).toByte()
            out[oi++] = (mid and 0xff).toByte(); out[oi++] = ((mid shr 8) and 0xff).toByte()
        }
        return out
    }
}
