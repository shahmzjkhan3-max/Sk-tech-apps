package pk.sktech.ytdl

/**
 * Tiny, dependency-free voice codec so SK Call works on weak networks.
 *
 * The microphone gives 16 kHz 16-bit PCM (~256 kbps) — far too much for a poor mobile link, so calls
 * lag and stutter. We drop to 8 kHz (telephone band; speech stays clear) and pack it with IMA ADPCM
 * (4 bits/sample) → ~32 kbps, about 8× less data, which a bad network can actually carry.
 *
 * The codec is STATEFUL (the ADPCM predictor carries across frames). SK Call's audio runs over a
 * reliable, ordered WebSocket (no dropped or reordered packets), so encoder and decoder stay perfectly
 * in step — and there are no per-frame resets, which is what used to cause the crackling ("kharkharahat").
 * One encoder + one decoder instance per call direction. Audio stays end-to-end encrypted on the wire.
 */
private val ADPCM_INDEX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)
private val ADPCM_STEP = intArrayOf(
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66,
    73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 210, 230, 253, 279, 307, 337, 371, 408, 449,
    494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272,
    2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442,
    11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767)

/** Encodes the outgoing microphone stream. Keep ONE per call. */
class VoiceEncoder {
    private var predictor = 0
    private var index = 0

    /** 16 kHz PCM bytes (little-endian, `len` valid bytes) → compressed 8 kHz ADPCM bytes. */
    fun encode(pcm16: ByteArray, len: Int): ByteArray {
        var half = (len / 2) / 2
        half = half and 1.inv()            // keep it even so bytes pack exactly (no stray half-nibble)
        if (half < 2) return ByteArray(0)
        val out = ByteArray(half / 2)
        var oi = 0
        var hi = false
        var cache = 0
        for (i in 0 until half) {
            // downsample 16 kHz → 8 kHz: average each sample pair (cheap anti-alias)
            val a = (pcm16[i * 4].toInt() and 0xff) or (pcm16[i * 4 + 1].toInt() shl 8)
            val b = (pcm16[i * 4 + 2].toInt() and 0xff) or (pcm16[i * 4 + 3].toInt() shl 8)
            val sample = (a + b) / 2
            var step = ADPCM_STEP[index]
            var diff = sample - predictor
            var sign = 0
            if (diff < 0) { sign = 8; diff = -diff }
            var code = 0
            var vp = step shr 3
            if (diff >= step) { code = 4; diff -= step; vp += step }
            if (diff >= (step shr 1)) { code = code or 2; diff -= step shr 1; vp += step shr 1 }
            if (diff >= (step shr 2)) { code = code or 1; vp += step shr 2 }
            predictor = (if (sign != 0) predictor - vp else predictor + vp).coerceIn(-32768, 32767)
            code = code or sign
            index = (index + ADPCM_INDEX[code]).coerceIn(0, 88)
            if (!hi) { cache = code and 0x0f; hi = true }
            else { out[oi++] = (((code and 0x0f) shl 4) or cache).toByte(); hi = false }
        }
        return out
    }
}

/** Decodes the incoming stream back to 16 kHz PCM for AudioTrack. Keep ONE per call. */
class VoiceDecoder {
    private var predictor = 0
    private var index = 0

    fun decode(data: ByteArray): ByteArray {
        if (data.isEmpty()) return ByteArray(0)
        val samples = data.size * 2                    // two 4-bit codes per byte
        val pcm8 = ShortArray(samples)
        var si = 0
        for (b in data) {
            val byte = b.toInt() and 0xff
            var nib = 0
            while (nib < 2) {
                val code = if (nib == 0) byte and 0x0f else (byte shr 4) and 0x0f
                val step = ADPCM_STEP[index]
                var vp = step shr 3
                if (code and 4 != 0) vp += step
                if (code and 2 != 0) vp += step shr 1
                if (code and 1 != 0) vp += step shr 2
                predictor = (if (code and 8 != 0) predictor - vp else predictor + vp).coerceIn(-32768, 32767)
                index = (index + ADPCM_INDEX[code]).coerceIn(0, 88)
                pcm8[si++] = predictor.toShort()
                nib++
            }
        }
        // upsample 8 kHz → 16 kHz with linear interpolation (smooth, no metallic edge)
        val out = ByteArray(pcm8.size * 2 * 2)
        var oi = 0
        for (i in pcm8.indices) {
            val a = pcm8[i].toInt()
            val b = if (i + 1 < pcm8.size) pcm8[i + 1].toInt() else a
            val mid = (a + b) / 2
            out[oi++] = (a and 0xff).toByte(); out[oi++] = ((a shr 8) and 0xff).toByte()
            out[oi++] = (mid and 0xff).toByte(); out[oi++] = ((mid shr 8) and 0xff).toByte()
        }
        return out
    }
}
