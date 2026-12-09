package pk.sktech.ytdl

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 👥 SK Group Call — a voice call for 2–8 people at once, end-to-end encrypted.
 *
 * Everyone who enters the same group code (a group name + a group password) meets in one relay
 * broadcast room and hears everyone else. From the code we derive, one-way:
 *   • a relay room id (so the group's phones meet), and
 *   • a 256-bit AES-GCM key (so every voice packet is encrypted on the sender and only opened by
 *     group members — the relay and anyone on the network only ever see noise).
 * The code itself never leaves the phone. Nothing is recorded or stored.
 *
 * Transport is the relay's group-broadcast room (/g/<room>): each member's packet is fanned out to
 * every other member. Each phone mixes all the voices it receives into one stream, so 2–3 people
 * (up to 8) can all talk together. Voice is 16 kHz mono PCM with the platform echo canceller /
 * noise suppressor on, so it stays clear and feedback-free.
 */
class GroupCall private constructor() {
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().dns(SkDns).pingInterval(20, TimeUnit.SECONDS).build()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var alive = false
    @Volatile private var muted = false
    @Volatile private var groupKey: ByteArray? = null
    private var myId = 0
    private var myName = ""
    var groupName = ""; private set
    private var groupPass = ""

    private var micThread: Thread? = null
    private var mixThread: Thread? = null
    private var presenceThread: Thread? = null

    // video (conference): each member may turn their camera on; frames are broadcast to the room and
    // every phone shows a separate tile per member (stacked vertically in the UI).
    private var camera: CameraCapture? = null
    private var videoThread: Thread? = null
    @Volatile private var latestVideo: ByteArray? = null
    @Volatile var videoOn = false; private set

    // one jitter buffer of decoded PCM frames per remote speaker
    private val buffers = ConcurrentHashMap<Int, LinkedBlockingQueue<ShortArray>>()
    private val members = ConcurrentHashMap<Int, Member>()

    data class Member(val id: Int, @Volatile var name: String, @Volatile var lastSeen: Long, @Volatile var talking: Boolean = false)

    interface Ui {
        fun onMembers(list: List<Member>)
        fun onJoined()
        fun onLeft()
        fun onVideoTile(id: Int, jpeg: ByteArray) {}   // a member's latest camera frame (id == myId for our own)
        fun onVideoStopped(id: Int) {}                 // a member turned their camera off / left
    }
    @Volatile var ui: Ui? = null

    val inGroup get() = alive
    val isMuted get() = muted

    // ------------------------------------------------------------------ join / leave
    fun join(ctx: Context, name: String, password: String, displayName: String) {
        if (alive) leave(ctx)
        val app = ctx.applicationContext
        groupName = name.trim()
        groupPass = password
        myName = displayName.ifBlank { "Member" }.take(40)
        myId = idFrom(RemoteClient.hex(RemoteClient(app).deviceId) + "\n" + System.nanoTime())
        groupKey = key(groupName, password)
        alive = true; muted = false
        CallService.start(app, "Group call: $groupName")
        val room = room(groupName, password)
        ws = http.newWebSocket(Request.Builder().url("${RemoteClient.RELAY_URL}/g/$room").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { sendPresence() }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { onPacket(bytes.toByteArray()) }
            override fun onMessage(webSocket: WebSocket, text: String) {}
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { if (alive) reconnect(app, password) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { if (alive) reconnect(app, password) }
        })
        startMic(app)
        startMixer(app)
        startPresence()
        main.post { ui?.onJoined(); pushMembers() }
    }

    private fun reconnect(app: Context, password: String) {
        val r = room(groupName, password)
        main.postDelayed({
            if (!alive) return@postDelayed
            ws = http.newWebSocket(Request.Builder().url("${RemoteClient.RELAY_URL}/g/$r").build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { sendPresence() }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) { onPacket(bytes.toByteArray()) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { if (alive) reconnect(app, password) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { if (alive) reconnect(app, password) }
            })
        }, 1500)
    }

    fun leave(ctx: Context) {
        if (!alive) return
        alive = false
        try { seal(byteArrayOf(KIND_LEAVE) + idBytes(myId))?.let { ws?.send(it.toByteString()) } } catch (e: Exception) {}
        try { stopVideo() } catch (e: Exception) {}
        micThread = null; mixThread = null; presenceThread = null
        try { ws?.close(1000, "bye") } catch (e: Exception) {}
        ws = null; groupKey = null
        buffers.clear(); members.clear()
        CallService.stop(ctx.applicationContext)
        main.post { ui?.onLeft() }
    }

    fun setMuted(m: Boolean) { muted = m }

    fun setSpeaker(ctx: Context, on: Boolean) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try { am.mode = AudioManager.MODE_IN_COMMUNICATION } catch (e: Exception) {}
        try {
            // API 31+: route with setCommunicationDevice. Do NOT clear right before set (clear is async and
            // drops the set → audio stuck on earpiece). Set the target directly; fall back to isSpeakerphoneOn.
            if (Build.VERSION.SDK_INT >= 31) {
                val devs = am.availableCommunicationDevices
                fun pick(vararg types: Int) = devs.firstOrNull { it.type in types }
                val target = if (on) pick(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                    else (pick(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
                        ?: pick(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET)
                        ?: pick(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
                val ok = target != null && am.setCommunicationDevice(target)
                if (!ok) @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = on }
                return
            }
            @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = on }
        } catch (e: Exception) {}
    }

    // ------------------------------------------------------------------ receive
    private fun onPacket(raw: ByteArray) {
        val p = open(raw) ?: return
        if (p.size < 3) return
        val kind = p[0]
        val sid = idOf(p, 1)
        if (sid == myId) return
        when (kind) {
            KIND_AUDIO -> {
                val pcm = ShortArray((p.size - 3) / 2)
                var j = 3
                for (i in pcm.indices) { pcm[i] = ((p[j].toInt() and 0xff) or (p[j + 1].toInt() shl 8)).toShort(); j += 2 }
                val q = buffers.getOrPut(sid) { LinkedBlockingQueue() }
                while (q.size >= 10) q.poll()   // keep delay low: drop the oldest instead of letting it pile up
                q.offer(pcm)
                members[sid]?.let { it.lastSeen = System.currentTimeMillis() }
            }
            KIND_PRESENCE -> {
                val nm = String(p, 3, p.size - 3, Charsets.UTF_8).take(40)
                val m = members[sid]
                if (m == null) { members[sid] = Member(sid, nm, System.currentTimeMillis()); main.post { pushMembers() } }
                else { m.name = nm; m.lastSeen = System.currentTimeMillis() }
            }
            KIND_VIDEO -> {
                val jpeg = p.copyOfRange(3, p.size)
                members[sid]?.let { it.lastSeen = System.currentTimeMillis() }
                main.post { ui?.onVideoTile(sid, jpeg) }
            }
            KIND_LEAVE -> { members.remove(sid); buffers.remove(sid); main.post { ui?.onVideoStopped(sid); pushMembers() } }
        }
    }

    // ------------------------------------------------------------------ video (conference)
    fun startVideo(ctx: Context, front: Boolean) {
        if (!alive || videoOn) return
        videoOn = true
        setSpeaker(ctx, true)
        camera = CameraCapture(ctx, front, 35) { jpeg -> latestVideo = jpeg; main.post { ui?.onVideoTile(myId, jpeg) } }.also { it.start() }
        val t = Thread {
            while (alive && videoThread === Thread.currentThread() && videoOn) {
                val f = latestVideo
                if (f != null) {
                    val pkt = ByteArray(3 + f.size); pkt[0] = KIND_VIDEO; idBytes(myId).copyInto(pkt, 1); f.copyInto(pkt, 3)
                    seal(pkt)?.let { try { ws?.send(it.toByteString()) } catch (e: Exception) {} }
                }
                try { Thread.sleep(130) } catch (e: Exception) { break }   // ~7-8 fps broadcast — keeps a conference light
            }
        }
        videoThread = t; t.isDaemon = true; t.start()
    }

    fun stopVideo() {
        if (!videoOn) return
        videoOn = false; videoThread = null
        try { camera?.stop() } catch (e: Exception) {}
        camera = null; latestVideo = null
        main.post { ui?.onVideoStopped(myId) }
    }

    fun switchCamera() { try { camera?.switch() } catch (e: Exception) {} }

    /** Ring one more contact into THIS conference (uses the current group's code). */
    fun invite(ctx: Context, handle: String, pub: String, name: String) {
        if (!alive) return
        ConferenceInvite.ring(ctx.applicationContext, handle, pub, name, groupName, groupPass)
    }

    private fun pushMembers() {
        val now = System.currentTimeMillis()
        val stale = members.filterValues { now - it.lastSeen > 12000 }.keys
        stale.forEach { members.remove(it); buffers.remove(it) }
        val list = ArrayList<Member>()
        list.add(Member(myId, "$myName (aap)", now, !muted))
        list.addAll(members.values.sortedBy { it.name })
        ui?.onMembers(list)
    }

    // ------------------------------------------------------------------ mic → room
    private fun startMic(ctx: Context) {
        val t = Thread {
            var rec: AudioRecord? = null
            try {
                val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE))
                val id = rec.audioSessionId
                try { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(id)?.enabled = true } catch (e: Exception) {}
                try { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(id)?.enabled = true } catch (e: Exception) {}
                try { if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(id)?.enabled = true } catch (e: Exception) {}
                rec.startRecording()
                val buf = ShortArray(FRAME)
                val hdr = byteArrayOf(KIND_AUDIO) + idBytes(myId)
                while (alive && micThread === Thread.currentThread()) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0 && !muted) {
                        val out = ByteArray(3 + n * 2)
                        System.arraycopy(hdr, 0, out, 0, 3)
                        var j = 3
                        for (i in 0 until n) { out[j] = (buf[i].toInt() and 0xff).toByte(); out[j + 1] = (buf[i].toInt() shr 8).toByte(); j += 2 }
                        val sealed = seal(out) ?: continue
                        try { ws?.send(sealed.toByteString()) } catch (e: Exception) {}
                    }
                }
            } catch (e: Exception) {
            } finally { try { rec?.stop(); rec?.release() } catch (e: Exception) {} }
        }
        micThread = t; t.isDaemon = true; t.start()
    }

    // ------------------------------------------------------------------ mix all speakers → one output
    private fun startMixer(ctx: Context) {
        setSpeaker(ctx, true)
        val t = Thread {
            var track: AudioTrack? = null
            try {
                val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(min, RATE / 2)).setTransferMode(AudioTrack.MODE_STREAM).build()
                track.play()
                val mix = IntArray(FRAME)
                val out = ShortArray(FRAME)
                while (alive && mixThread === Thread.currentThread()) {
                    java.util.Arrays.fill(mix, 0)
                    var any = false
                    for ((_, q) in buffers) {
                        val f = q.poll() ?: continue
                        any = true
                        val lim = minOf(f.size, FRAME)
                        for (i in 0 until lim) mix[i] += f[i].toInt()
                    }
                    if (any) {
                        for (i in 0 until FRAME) { val v = mix[i]; out[i] = if (v > 32767) 32767 else if (v < -32768) -32768 else v.toShort() }
                        track.write(out, 0, FRAME)
                    } else {
                        try { Thread.sleep(20) } catch (e: Exception) { break }
                    }
                }
            } catch (e: Exception) {
            } finally { try { track?.stop(); track?.release() } catch (e: Exception) {} }
        }
        mixThread = t; t.isDaemon = true; t.start()
    }

    // ------------------------------------------------------------------ presence heartbeat
    private fun startPresence() {
        val t = Thread {
            while (alive && presenceThread === Thread.currentThread()) {
                sendPresence()
                main.post { pushMembers() }
                try { Thread.sleep(3000) } catch (e: Exception) { break }
            }
        }
        presenceThread = t; t.isDaemon = true; t.start()
    }

    private fun sendPresence() {
        try {
            val body = myName.toByteArray(Charsets.UTF_8)
            val p = ByteArray(3 + body.size)
            p[0] = KIND_PRESENCE; idBytes(myId).copyInto(p, 1)
            body.copyInto(p, 3)
            seal(p)?.let { ws?.send(it.toByteString()) }
        } catch (e: Exception) {}
    }

    // ------------------------------------------------------------------ crypto (self-contained, same shape as SkLoc)
    private fun seal(plain: ByteArray): ByteArray? {
        val k = groupKey ?: return null
        return try {
            val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, nonce))
            nonce + c.doFinal(plain)
        } catch (e: Exception) { null }
    }

    private fun open(data: ByteArray): ByteArray? {
        val k = groupKey ?: return null
        return try {
            if (data.size < 13) null else {
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, data.copyOf(12)))
                c.doFinal(data, 12, data.size - 12)
            }
        } catch (e: Exception) { null }
    }

    private fun idBytes(id: Int) = byteArrayOf((id shr 8).toByte(), id.toByte())
    private fun idOf(b: ByteArray, off: Int) = ((b[off].toInt() and 0xff) shl 8) or (b[off + 1].toInt() and 0xff)
    private fun idFrom(s: String): Int {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return ((d[0].toInt() and 0xff) shl 8) or (d[1].toInt() and 0xff)
    }

    companion object {
        const val RATE = 16000
        const val FRAME = 640            // 40 ms at 16 kHz
        const val KIND_AUDIO: Byte = 0
        const val KIND_PRESENCE: Byte = 1
        const val KIND_LEAVE: Byte = 2
        const val KIND_VIDEO: Byte = 3

        private fun norm(name: String, password: String) = name.trim().lowercase() + "\n" + password

        /** 9-digit relay room for this group call (distinct from SK Find Me's location rooms). */
        fun room(name: String, password: String): String {
            val d = MessageDigest.getInstance("SHA-256").digest(("SKR1-gcall\n" + norm(name, password)).toByteArray(Charsets.UTF_8))
            return "%09d".format(BigInteger(1, d.copyOf(8)).mod(BigInteger.valueOf(1_000_000_000L)).toLong())
        }

        private fun key(name: String, password: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(("SKR1-gcallkey\n" + norm(name, password)).toByteArray(Charsets.UTF_8))

        @Volatile private var inst: GroupCall? = null
        fun get(): GroupCall = inst ?: synchronized(this) { inst ?: GroupCall().also { inst = it } }
    }
}
