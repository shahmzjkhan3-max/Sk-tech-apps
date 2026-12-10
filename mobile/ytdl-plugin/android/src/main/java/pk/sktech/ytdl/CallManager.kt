package pk.sktech.ytdl

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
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
import org.json.JSONObject

/**
 * SK Call — voice / video / chat between two phones that both run this app.
 *
 * It rides the SAME end-to-end-encrypted channel as SK Remote (ECDH + AES-GCM over the SK relay or
 * the local network), so the relay only ever sees ciphertext — nobody in the middle can hear the
 * call, watch the video, or read the messages. A call is never recorded or stored anywhere. Each
 * call uses fresh ephemeral keys. Only a phone paired with this phone's password (and allowed once)
 * can reach it.
 *
 * Audio: 16 kHz mono PCM, captured with VOICE_COMMUNICATION so the platform's echo canceller,
 * noise suppressor and gain control are used — clear, feedback-free, low-bandwidth.
 */

/** One encrypted call channel — same shape whether we are the caller (Connection) or callee (HostChannel). */
interface CallWire {
    fun send(type: Int, data: ByteArray)
    fun sendJson(j: JSONObject)
    fun recv(): ByteArray
    fun close()
}

private fun wireOf(ch: RemoteHost.HostChannel) = object : CallWire {
    override fun send(type: Int, data: ByteArray) = ch.send(type, data)
    override fun sendJson(j: JSONObject) = ch.sendJson(j)
    override fun recv(): ByteArray = ch.recv()
    override fun close() = ch.close()
}

internal fun wireOf(conn: RemoteClient.Connection) = object : CallWire {
    override fun send(type: Int, data: ByteArray) = conn.send(type, data)
    override fun sendJson(j: JSONObject) = conn.send(j)
    override fun recv(): ByteArray = conn.recv()
    override fun close() = conn.close()
}

/** What the on-screen call UI (CallActivity) listens to. All callbacks arrive on the main thread. */
interface CallUi {
    fun onRinging(peer: String, incoming: Boolean)
    fun onConnected()
    fun onEnded(reason: String?)
    fun onChat(text: String)
    fun onPeerMedia(mic: Boolean, cam: Boolean)
    fun onVideoFrame(jpeg: ByteArray)
    fun onLocalVideoFrame(jpeg: ByteArray)
    fun onFile(name: String, photo: Boolean, bytes: ByteArray)
    /** This 1:1 call just turned into a conference (we joined the group) — open the conference screen. */
    fun onConference() {}
    /** An incoming call is actually a conference invite from `from` — the ring screen can say so. */
    fun onConferenceInvite(from: String) {}
}

class CallManager private constructor() {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var session: CallSession? = null
    @Volatile var ui: CallUi? = null
    private var focusReq: Any? = null   // AudioFocusRequest (API26+) held for the duration of a call
    private var audioCb: Any? = null    // AudioDeviceCallback (API23+): auto-route to a headset on connect

    /** True for a device the call audio should automatically move to when it connects (earbuds / wired). */
    private fun isHeadset(d: AudioDeviceInfo): Boolean = d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
        // A2DP too: a Bluetooth earbud shows up as A2DP (media) BEFORE a call SCO link is started, so
        // without this the app did not notice the earbud and sent call audio to the loudspeaker instead
        // — the user had to open the menu and pick Bluetooth by hand. Treating A2DP as a headset makes the
        // call auto-route to the earbud (we start the SCO link when we route there).
        d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
        d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
        d.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
        (Build.VERSION.SDK_INT >= 31 && d.type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    val inCall get() = session != null
    val peerName get() = session?.peer ?: ""
    val isIncoming get() = session?.incoming == true

    // ---------- incoming (callee side, called from RemoteHost.serve — blocks until the call ends) ----------
    fun onIncoming(ctx: Context, ch: RemoteHost.HostChannel, peerName: String, peerPubHex: String = "", fromHandle: String = "") {
        if (session != null) { try { ch.sendJson(JSONObject().put("t", "busy")); ch.close() } catch (e: Exception) {} ; return }
        // Caller's SK ID: prefer the handle the caller sent, then match their pinned public key, then the
        // on-wire name. This lands the call log in the right thread and drives the caller-ID name below.
        val handle = fromHandle.ifBlank { resolveHandle(ctx, peerPubHex, peerName) }
        // Show WHO is calling: saved contact's name (caller ID) → their SK ID → the on-wire name. We pass
        // the SK ID as the fallback (not the phone's device model), so it's never a confusing name.
        val shownName = resolveName(ctx, peerPubHex, handle, handle.ifBlank { peerName })
        val s = CallSession(ctx.applicationContext, wireOf(ch), shownName, incoming = true, mgr = this, peerHandle = handle)
        session = s
        CallService.start(ctx, "Incoming call from $shownName")
        Ringer.incoming(ctx.applicationContext)          // loud ring + vibrate (works with app closed)
        CallService.postIncoming(ctx, shownName)         // full-screen "Call aa rahi hai" notification + Accept/Decline
        post { ui?.onRinging(shownName, true) }
        wake(ctx, shownName)
        s.run()   // blocks on this thread until the call ends
        logCall(ctx, s)
        session = null
        Ringer.stop()
        CallService.cancelIncoming(ctx)
        CallService.stop(ctx)
        post { ui?.onEnded(null) }
    }

    // ---------- outgoing (caller side, runs on its own thread) ----------
    fun startOutgoing(ctx: Context, wire: CallWire, peerName: String, peerHandle: String = peerName) {
        if (session != null) { try { wire.close() } catch (e: Exception) {} ; return }
        val s = CallSession(ctx.applicationContext, wire, peerName, incoming = false, mgr = this, peerHandle = peerHandle)
        session = s
        CallService.start(ctx, "Calling $peerName…")
        Ringer.ringback(ctx.applicationContext)          // caller hears the ringback until the far phone answers
        post { ui?.onRinging(peerName, false) }
        Thread {
            s.run()
            logCall(ctx, s)
            session = null
            Ringer.stop()
            CallService.stop(ctx)
            post { ui?.onEnded(null) }
        }.apply { isDaemon = true; start() }
    }

    /** Write a finished call into the contact's chat thread (WhatsApp-style), unless it became a conference. */
    private fun logCall(ctx: Context, s: CallSession) {
        if (s.wentToConference) return
        val handle = s.peerHandle.ifBlank { s.peer }
        if (handle.isBlank()) return
        val missed = s.incoming && !s.answered     // an incoming call we never picked up
        try {
            VoiceMsg(ctx.applicationContext).saveCall(
                handle = handle,
                out = !s.incoming,
                video = s.videoEver,
                missed = missed,
                durSec = s.durationSec,
            )
        } catch (e: Exception) {}
        if (missed) try { CallService.postMissed(ctx.applicationContext, s.peer.ifBlank { handle }, s.videoEver) } catch (e: Exception) {}
    }

    /** Find the contact SK ID (handle) for a caller's public key; fall back to the on-wire name. */
    private fun resolveHandle(ctx: Context, pubHex: String, fallbackName: String): String {
        if (pubHex.isNotBlank()) {
            try {
                val arr = org.json.JSONArray(
                    ctx.getSharedPreferences("sk_call_contacts", Context.MODE_PRIVATE).getString("list", "[]"))
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    if (o.optString("pub").equals(pubHex, ignoreCase = true)) return o.optString("handle")
                }
            } catch (e: Exception) {}
        }
        return fallbackName
    }

    /** A friendly name to show for the caller: saved contact name → SK ID (handle) → on-wire name. */
    private fun resolveName(ctx: Context, pubHex: String, handle: String, fallbackName: String): String {
        try {
            val arr = org.json.JSONArray(
                ctx.getSharedPreferences("sk_call_contacts", Context.MODE_PRIVATE).getString("list", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val match = (pubHex.isNotBlank() && o.optString("pub").equals(pubHex, ignoreCase = true)) ||
                    (handle.isNotBlank() && o.optString("handle").equals(handle, ignoreCase = true))
                if (match) { val nm = o.optString("name"); if (nm.isNotBlank()) return nm }
            }
        } catch (e: Exception) {}
        return fallbackName.ifBlank { handle }
    }

    // ---------- conference (turn a 1:1 call into a group with more contacts) ----------
    /**
     * Upgrade the current 1:1 call into a conference: make a fresh private group code, tell the person
     * we're already talking to to switch into it (over the existing encrypted wire), ring each newly
     * chosen contact into it, and move ourselves into the group too. Everyone then meets in one
     * end-to-end-encrypted room with a video tile each.
     */
    fun startConference(ctx: Context, invitees: List<Triple<String, String, String>>) {
        val s = session ?: return
        val name = "sk-conf-" + java.security.SecureRandom().let { r -> val b = ByteArray(4); r.nextBytes(b); b.joinToString("") { "%02x".format(it) } }
        val pass = java.security.SecureRandom().let { r -> val b = ByteArray(16); r.nextBytes(b); b.joinToString("") { "%02x".format(it) } }
        val app = ctx.applicationContext
        Thread {
            // 1) tell the person we're already talking to to switch into the group, 2) ring the new
            // contacts, then 3) wait a moment so the "conf" message actually reaches the peer over the
            // relay BEFORE we drop the 1:1 wire (closing it too early was ending the call for both sides).
            s.sendConfToPeer(name, pass)
            for ((handle, pub, nm) in invitees) ConferenceInvite.ring(app, handle, pub, nm, name, pass)
            try { Thread.sleep(900) } catch (e: Exception) {}
            s.goConference(name, pass)
        }.apply { isDaemon = true; start() }
    }

    internal fun uiConference() = post { ui?.onConference() }
    internal fun uiConferenceInvite(from: String) = post { ui?.onConferenceInvite(from) }

    // ---------- commands from the UI ----------
    fun accept() = session?.accept()
    fun hangup(reason: String? = null) = session?.hangup(reason)
    fun sendChat(text: String) = session?.sendChat(text)
    fun sendFile(name: String, photo: Boolean, bytes: ByteArray) = session?.sendFileBytes(name, photo, bytes)
    fun setMicMuted(m: Boolean) = session?.setMicMuted(m)
    fun startVideo(ctx: Context, front: Boolean) = session?.startVideo(ctx, front)
    fun stopVideo() = session?.stopVideo()
    fun switchCamera() = session?.switchCamera()
    /** Toggle mic noise-cancellation / echo-cancel for the live call. */
    fun setNoiseCancel(on: Boolean) { session?.let { it.noiseCancel = on } }
    val noiseCancelOn get() = session?.noiseCancel ?: true
    val videoOn get() = session?.videoOn == true
    /**
     * Route the call audio (call-scoped only — never changes the phone's saved settings).
     *  speaker ON  → loudspeaker.
     *  speaker OFF → a connected Bluetooth handsfree if present (needs SCO), else a wired headset
     *                (routes on its own), else the earpiece.
     */
    fun setSpeaker(ctx: Context, on: Boolean) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        session?.let {
            it.speakerLoud = on   // loudspeaker → extra software volume boost on playback
            // far-voice playback boost for the route we are switching to, so it is audible everywhere:
            //   loudspeaker → big boost; Bluetooth earbud → medium; earpiece → clear-but-smaller.
            it.rxGain = when {
                on -> CallSession.SPK_GAIN
                hasBluetoothHeadset(am) -> CallSession.BT_GAIN
                else -> CallSession.EAR_GAIN
            }
        }
        // setCommunicationDevice needs communication mode; make sure we are in it (harmless if already).
        try { am.mode = AudioManager.MODE_IN_COMMUNICATION } catch (e: Exception) {}
        // Loudness: raise the in-call stream to full on every route (this is the CLEAN way to be loud,
        // unlike multiplying the PCM which distorts). The earpiece/earbud is physically limited, so full
        // stream volume there is safe and is what makes the far voice actually audible.
        try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, max, 0)
        } catch (e: Exception) {}
        try {
            // API 31+: setCommunicationDevice is the reliable path. IMPORTANT: do NOT clearCommunicationDevice()
            // right before setCommunicationDevice() — clear is async, so the set that followed was being
            // dropped and audio stayed on the earpiece even after pressing the speaker button. Instead set
            // the target device directly (it replaces the current one), and fall back to isSpeakerphoneOn.
            if (Build.VERSION.SDK_INT >= 31) {
                val devs = am.availableCommunicationDevices
                fun pick(vararg types: Int) = devs.firstOrNull { it.type in types }
                if (on) {
                    val spk = pick(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                    val ok = spk != null && am.setCommunicationDevice(spk)
                    if (!ok) @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = true }   // fallback
                } else {
                    // earpiece mode: prefer a connected Bluetooth/wired headset, else force the earpiece.
                    // A Bluetooth earbud only carries two-way CALL audio over an SCO link, so if one is
                    // connected, start SCO first — that also makes the SCO communication-device appear so
                    // setCommunicationDevice can select it (otherwise only the A2DP device is listed and we
                    // fell back to the earpiece, i.e. "no sound in the earbud").
                    if (hasBluetoothHeadset(am)) { try { startSco(am) } catch (e: Exception) {} }
                    val target = pick(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
                        ?: pick(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET)
                        ?: pick(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
                    val ok = target != null && am.setCommunicationDevice(target)
                    if (!ok) { am.clearCommunicationDevice(); @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = false } }
                }
                return
            }
            // legacy path (API < 31)
            if (on) {
                stopSco(am)
                @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = true }
            } else {
                @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = false }
                if (hasBluetoothHeadset(am)) startSco(am) else stopSco(am)
                // a wired headset routes automatically once the speakerphone is off
            }
        } catch (e: Exception) {}
        // OEM-proof: also pin the live playback track straight to the chosen output.
        try { if (Build.VERSION.SDK_INT >= 23) session?.pinTrackRoute(ctx, on) } catch (e: Exception) {}
    }

    /** Explicit audio-output choice from the call screen. 0 = earpiece, 1 = loudspeaker, 2 = bluetooth. */
    fun setRoute(ctx: Context, route: Int) {
        when (route) {
            1 -> setSpeaker(ctx, true)        // loudspeaker
            2 -> {                            // bluetooth/headset
                // Belt-and-suspenders: start the SCO link explicitly before routing. Some OEMs do not
                // actually carry call audio to a Bluetooth earbud from setCommunicationDevice alone, so
                // without this the earbud stayed silent. startSco() is harmless if it is already up.
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                try { startSco(am) } catch (e: Exception) {}
                setSpeaker(ctx, false)        // setSpeaker(false) prefers BT and sets BT playback gain
            }
            else -> forceEarpiece(ctx)        // earpiece (ear se) — ignore BT even if connected
        }
    }

    /** Force the phone's earpiece (hold-to-ear), regardless of a connected Bluetooth/wired headset. */
    fun forceEarpiece(ctx: Context) {
        session?.let { it.speakerLoud = false; it.rxGain = CallSession.EAR_GAIN }
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try { am.mode = AudioManager.MODE_IN_COMMUNICATION } catch (e: Exception) {}
        try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, max, 0)
        } catch (e: Exception) {}
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val ear = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                if (ear != null) am.setCommunicationDevice(ear) else { am.clearCommunicationDevice(); @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = false } }
            } else { stopSco(am); @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = false } }
        } catch (e: Exception) {}
        try { if (Build.VERSION.SDK_INT >= 23) session?.pinTrackRouteType(ctx, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) } catch (e: Exception) {}
    }

    /** Is a Bluetooth headset connected right now? (so the call screen can offer a Bluetooth option) */
    fun hasBluetooth(ctx: Context): Boolean = try {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        hasBluetoothHeadset(am)
    } catch (e: Exception) { false }

    /** Is any earbud / wired headset connected right now? (so call audio should go there, not the speaker) */
    fun hasHeadset(ctx: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= 23) {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { isHeadset(it) }
        } else false
    } catch (e: Exception) { false }

    private fun hasBluetoothHeadset(am: AudioManager): Boolean = try {
        if (Build.VERSION.SDK_INT >= 23) am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||   // earbud appears as A2DP until SCO starts
            (Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        } else @Suppress("DEPRECATION") am.isBluetoothScoAvailableOffCall
    } catch (e: Exception) { false }

    private fun startSco(am: AudioManager) {
        try { am.startBluetoothSco(); @Suppress("DEPRECATION") run { am.isBluetoothScoOn = true } } catch (e: Exception) {}
    }
    private fun stopSco(am: AudioManager) {
        try { @Suppress("DEPRECATION") run { am.isBluetoothScoOn = false }; am.stopBluetoothSco() } catch (e: Exception) {}
    }

    /** Enter call audio routing (call-scoped only — does NOT change the phone's saved settings). */
    fun beginAudio(ctx: Context) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // Grab audio focus for a voice call. If another app (WhatsApp, etc.) just had a call, it releases
        // the mic/output a moment late — taking focus here makes it hand over cleanly, which fixes the
        // "pehli 2-3 calls par aawaz nahi aati" problem right after ending another app's call.
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                val req = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs).setWillPauseWhenDucked(true).build()
                focusReq = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN)
            }
        } catch (e: Exception) {}
        try { am.mode = AudioManager.MODE_IN_COMMUNICATION } catch (e: Exception) {}
        // Auto-route: the moment an earbud / wired headset connects (or if one is already connected at the
        // start of the call), move the call audio to it — just like WhatsApp. When it disconnects, fall back
        // to whatever the speaker toggle says (earpiece / loudspeaker).
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                val cb = object : AudioDeviceCallback() {
                    override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) {
                        if (added?.any { isHeadset(it) } == true) main.post { setSpeaker(ctx, false) }
                    }
                    override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) {
                        if (removed?.any { isHeadset(it) } == true) main.post { setSpeaker(ctx, session?.speakerLoud ?: false) }
                    }
                }
                audioCb = cb
                am.registerAudioDeviceCallback(cb, main)   // fires immediately for already-connected devices
            }
        } catch (e: Exception) {}
    }
    /** Leave call audio routing and restore the phone to normal when the call ends. */
    fun endAudio(ctx: Context) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try { if (Build.VERSION.SDK_INT >= 23) (audioCb as? AudioDeviceCallback)?.let { am.unregisterAudioDeviceCallback(it) } } catch (e: Exception) {}
        audioCb = null
        if (Build.VERSION.SDK_INT >= 31) { try { am.clearCommunicationDevice() } catch (e: Exception) {} }
        try { stopSco(am) } catch (e: Exception) {}
        try { @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = false } } catch (e: Exception) {}
        try { am.mode = AudioManager.MODE_NORMAL } catch (e: Exception) {}
        try {
            if (Build.VERSION.SDK_INT >= 26) (focusReq as? android.media.AudioFocusRequest)?.let { am.abandonAudioFocusRequest(it) }
            else @Suppress("DEPRECATION") am.abandonAudioFocus(null)
        } catch (e: Exception) {}
        focusReq = null
    }

    internal fun post(r: () -> Unit) = main.post(r)
    internal fun uiConnected() = post { ui?.onConnected() }
    internal fun uiEnded(reason: String?) = post { ui?.onEnded(reason) }
    internal fun uiChat(t: String) = post { ui?.onChat(t) }
    internal fun uiPeerMedia(mic: Boolean, cam: Boolean) = post { ui?.onPeerMedia(mic, cam) }
    internal fun uiVideo(b: ByteArray) = post { ui?.onVideoFrame(b) }
    internal fun uiLocalVideo(b: ByteArray) = post { ui?.onLocalVideoFrame(b) }
    internal fun uiFile(name: String, photo: Boolean, b: ByteArray) = post { ui?.onFile(name, photo, b) }

    /** Open the call screen so an incoming call rings on top of whatever is showing. */
    private fun wake(ctx: Context, peer: String) {
        try {
            ctx.startActivity(Intent(ctx, CallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("incoming", true).putExtra("peer", peer))
        } catch (e: Exception) {}
    }

    companion object {
        @Volatile private var inst: CallManager? = null
        fun get(ctx: Context): CallManager = inst ?: synchronized(this) { inst ?: CallManager().also { inst = it } }
    }
}

/**
 * One live call. Owns the mic capture + speaker playback and the receive loop.
 * The receive loop runs on the calling thread (run()); mic + playback run on their own threads.
 */
class CallSession(
    private val ctx: Context,
    private val wire: CallWire,
    val peer: String,
    val incoming: Boolean,
    private val mgr: CallManager,
    val peerHandle: String = peer,          // SK ID used to file the call-log entry in the right thread
) {
    @Volatile private var alive = true
    @Volatile private var accepted = false
    // --- call-log bookkeeping (written to the contact thread when the call ends) ---
    @Volatile var videoEver = false; private set         // was video ever on during this call?
    @Volatile private var connectedMs = 0L               // when the call actually connected (0 = never)
    @Volatile var wentToConference = false; private set  // true = didn't really "end", became a conference
    val answered get() = accepted
    val durationSec get() = if (connectedMs == 0L) 0 else ((System.currentTimeMillis() - connectedMs) / 1000).toInt()
    @Volatile private var micMuted = false
    @Volatile var videoOn = false; private set
    // a pending conference invite (set when the far side rings us into a group); joined on Accept
    @Volatile private var confName: String? = null
    @Volatile private var confPass: String? = null
    private var recordThread: Thread? = null
    private var playThread: Thread? = null
    private val playQ = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
    private val venc = VoiceEncoder()   // one per call (stateful ADPCM, carries across frames)
    private val vdec = VoiceDecoder()
    // Keep the audio effects alive for the whole call. If these instances are garbage-collected the
    // hardware echo canceller silently turns off again — that was the echo. Released in close().
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    // loudspeaker software boost (hardware loudspeaker volume alone is weak for voice-comm streams)
    @Volatile var speakerLoud = false
    // Software loudness applied to the FAR party's decoded voice on playback, per chosen output route.
    // The decoded ADPCM voice is quiet on its own, so WITHOUT this the earpiece / Bluetooth earbud were
    // almost inaudible — only the loudspeaker (which got the boost) carried the voice. Now every route
    // gets its own boost so you can hear the far party on earpiece and Bluetooth too.
    @Volatile var rxGain = CallSession.EAR_GAIN
    // live playback track — kept so setSpeaker() can pin the output straight to it (setPreferredDevice),
    // which routes to the loudspeaker reliably even on OEMs where setCommunicationDevice is ignored.
    @Volatile var playTrack: AudioTrack? = null
    // mic noise cancellation / echo cancel — user-toggleable; ON by default. Setting it flips the
    // hardware effects live (custom setter avoids a JVM clash with an explicit setter method).
    @Volatile var noiseCancel = true
        set(v) {
            field = v
            // Only the NOISE suppressor follows this toggle. The echo canceller (AEC) must stay ON no
            // matter what: on a 2-way call, turning AEC off is what made the FAR party hear their own
            // voice back (echo). So we never tie AEC to this flag — it is force-enabled for the call.
            try { ns?.enabled = v } catch (e: Exception) {}
            try { aec?.enabled = true } catch (e: Exception) {}
        }
    private var camera: CameraCapture? = null
    @Volatile private var latestVideo: ByteArray? = null
    private var videoThread: Thread? = null
    // adaptive video: only VIDEO_WINDOW frames may be "in flight" (unacked). The far phone sends a
    // "vack" per received frame, freeing a slot — so on a slow link frames never pile up (no lag), and
    // the JPEG quality is nudged down on stalls / up when acks keep coming. Like SK Remote's screen flow.
    private val videoSlots = java.util.concurrent.Semaphore(VIDEO_WINDOW)

    companion object {
        const val RATE = 16000
        // Outgoing mic boost (tanh soft-limiter gain). ~3× lifts a faint handsfree/loudspeaker voice to
        // full level for the far party while peaks stay clean. Raise a touch if still faint, lower if harsh.
        const val MIC_TX_GAIN = 2.0f    // was 3.0 — that pinned the voice at 0 dBFS (clipping → harsh/"phati")
        // Loudspeaker playback boost (tanh soft-limiter). The stream + track are already at MAX hardware
        // volume, so extra loudness can only come from a hotter signal — this raises the RMS so the
        // loudspeaker is clearly loud (user can still trim with the volume rocker). Clean, no hard clip.
        const val SPK_GAIN = 6.5f    // loudspeaker: loud but less tanh-saturation (was 9.0 → harsh with the hot TX)
        // Earpiece / Bluetooth playback boost (tanh soft-limiter). The raw decoded voice was near-inaudible
        // on the earpiece and on a Bluetooth earbud (only the loudspeaker got a boost), so each route now
        // gets a clear boost of its own. Earpiece is close to the ear so it needs less than the loudspeaker;
        // a Bluetooth earbud is usually a touch quieter so it gets a little more.
        const val EAR_GAIN = 2.5f
        const val BT_GAIN = 2.8f
        // Noise-gate floor: during silence the mic is faded to this (not zero), so the line stays natural
        // (a touch of room tone) instead of dead, but the steady background "shor" all but disappears.
        const val GATE_DUCK = 0.12f
        // Optional recording tap. The screen recorder sets this during a call so it can mix BOTH voices
        // straight from the CLEAN call PCM (16 kHz mono PCM16) instead of catching the far party's voice
        // off the loudspeaker. That acoustic loudspeaker→mic path is exactly what put echo / "barbarahat"
        // on the far voice in recordings; taking the far voice from the decoded stream removes it entirely
        // (and also means the far voice records even on earpiece/earbuds, not just on loudspeaker).
        // mine = true → our microphone PCM; mine = false → the far party's decoded PCM. Buffers are copies.
        @JvmField @Volatile var recTap: ((pcm: ByteArray, mine: Boolean) -> Unit)? = null
        // Hard ceiling on how much un-played audio may queue up (~40 ms per frame). Keeping this small
        // is what keeps the DELAY low: if frames ever arrive in a burst (after a network stall) we drop
        // the oldest so the talk stays close to real time instead of running a second behind.
        const val MAX_PLAY_FRAMES = 6       // ~240 ms hard cap on backlog (lower = less delay)
        const val CATCHUP_FRAMES = 3        // if more than this is queued (a burst after a blip), skip the
                                            // oldest to snap back to real time — kills the growing "delay"
        const val VIDEO_WINDOW = 6          // frames allowed in flight before we wait for the far phone's ack (more = smoother motion, less "ruk ruk"/lag on a decent link)
        const val Q_MIN = 34                // worst JPEG quality on a very slow link (still readable; raised for a less blocky picture)
        const val Q_START = 62              // start higher so early frames already look clear; adapts to the link
        const val Q_MAX = 92                // best JPEG quality when the link keeps up (clearer picture)
        val T_AUDIO = RemoteClient.T_AUDIO
        val T_JPEG = RemoteClient.T_JPEG
        val T_JSON = RemoteClient.T_JSON
        val T_FILE = RemoteClient.T_FILE
    }

    // incoming chat attachment (photo / file)
    private var inName = ""; private var inSize = 0L; private var inPhoto = false
    private var inBuf: java.io.ByteArrayOutputStream? = null

    fun run() {
        try {
            if (!incoming) {
                // caller: ring the far phone and wait for its answer
                wire.sendJson(JSONObject().put("t", "ring"))
            }
            while (alive) {
                val p = try { wire.recv() } catch (e: Exception) { break }
                when (p[0].toInt()) {
                    // Jitter buffer: absorb network bursts so voice doesn't break up. Only drop when it
                    // runs away (> ~1.3 s) to cap latency; dropping too early was causing the choppy audio.
                    T_AUDIO -> if (accepted) {
                        val pcm = try { vdec.decode(p.copyOfRange(1, p.size)) } catch (e: Exception) { ByteArray(0) }
                        if (pcm.isNotEmpty()) { while (playQ.size >= MAX_PLAY_FRAMES) playQ.poll(); playQ.offer(pcm) }
                    }
                    // show the frame, then tell the sender we got it ("vack") so it releases a slot and
                    // sends the next — this is the backpressure that stops frames piling up on a slow link
                    T_JPEG -> if (accepted) { mgr.uiVideo(p.copyOfRange(1, p.size)); try { wire.sendJson(JSONObject().put("t", "vack")) } catch (e: Exception) {} }
                    T_FILE -> inBuf?.let { if (it.size() + (p.size - 1) <= 64 * 1024 * 1024) it.write(p, 1, p.size - 1) }
                    T_JSON -> handleJson(JSONObject(String(p, 1, p.size - 1, Charsets.UTF_8)))
                }
            }
        } catch (e: Exception) {
        } finally {
            close()
        }
    }

    private fun handleJson(m: JSONObject) {
        when (m.optString("t")) {
            "ring" -> {}  // already ringing via onIncoming
            "accept" -> startMedia()
            "reject" -> { mgr.uiEnded("Call declined"); close() }
            "busy" -> { mgr.uiEnded("The other phone is on another call"); close() }
            "hangup" -> { mgr.uiEnded(m.optString("why").ifBlank { "Call ended" }); close() }
            "vack" -> {
                // far phone received a frame: free a slot and nudge quality up a touch (link is keeping up)
                if (videoSlots.availablePermits() < VIDEO_WINDOW) videoSlots.release()
                camera?.let { it.quality = (it.quality + 3).coerceAtMost(Q_MAX) }
            }
            "chat" -> mgr.uiChat(m.optString("text"))
            // the peer we're already talking to is moving us into a conference group → follow them in
            "conf" -> { val n = m.optString("name"); val p = m.optString("pass"); if (n.isNotBlank()) goConference(n, p) }
            // an incoming call that is really a conference invite → remember it; we join on Accept
            "confinvite" -> {
                confName = m.optString("name"); confPass = m.optString("pass")
                mgr.uiConferenceInvite(m.optString("from").ifBlank { peer })
            }
            "conf_ok" -> {}   // (inviter side handles this on its own socket; ignore here)
            "media" -> mgr.uiPeerMedia(m.optBoolean("mic", true), m.optBoolean("cam", false))
            "fileStart" -> { inName = m.optString("name", "file"); inSize = m.optLong("size"); inPhoto = m.optBoolean("photo", false); inBuf = java.io.ByteArrayOutputStream() }
            "fileEnd" -> { val b = inBuf?.toByteArray(); inBuf = null; if (b != null) mgr.uiFile(inName, inPhoto, b) }
        }
    }

    /** Callee pressed Accept. */
    fun accept() {
        if (accepted) return
        // If this "call" is actually a conference invite, joining the group IS the accept.
        val cn = confName; val cp = confPass
        if (cn != null) {
            try { wire.sendJson(JSONObject().put("t", "conf_ok")) } catch (e: Exception) {}
            goConference(cn, cp ?: "")
            return
        }
        try { wire.sendJson(JSONObject().put("t", "accept")) } catch (e: Exception) {}
        startMedia()
    }

    /** Tell the peer we're already connected to to switch into a conference group. */
    fun sendConfToPeer(name: String, pass: String) {
        try { wire.sendJson(JSONObject().put("t", "conf").put("name", name).put("pass", pass)) } catch (e: Exception) {}
    }

    /** Leave this 1:1 call and join the conference group; the UI then opens the conference screen. */
    fun goConference(name: String, pass: String) {
        wentToConference = true                      // this isn't a real "end" — don't log it as a call
        val wasVideo = videoOn                       // remember so the camera keeps running into the group
        val dn = SkAccount(ctx).let { it.displayName().ifBlank { it.handle() } }.ifBlank { "Member" }
        val app = ctx.applicationContext
        try { GroupCall.get().join(app, name, pass, dn) } catch (e: Exception) {}
        // if we were on a video call, keep the camera live in the conference (don't let it go dark)
        if (wasVideo) { try { GroupCall.get().startVideo(app, true) } catch (e: Exception) {} }
        mgr.uiConference()
        close()
    }

    private fun startMedia() {
        if (accepted) return
        accepted = true
        connectedMs = System.currentTimeMillis()   // call-log: talk time starts now
        Ringer.stop()                        // call connected: stop the ring / ringback
        CallService.cancelIncoming(ctx)      // clear the incoming-call notification
        mgr.beginAudio(ctx)                  // call-scoped audio routing (restored on hang up)
        // earbud/headset connected → send audio there; else video → loudspeaker, voice → earpiece
        mgr.setSpeaker(ctx, videoOn && !mgr.hasHeadset(ctx))
        mgr.uiConnected()
        startPlayback()
        startCapture()
        sendMedia()
    }

    private fun sendMedia() {
        try { wire.sendJson(JSONObject().put("t", "media").put("mic", !micMuted).put("cam", videoOn)) } catch (e: Exception) {}
    }

    fun setMicMuted(m: Boolean) { micMuted = m; sendMedia() }

    // ---------- camera → far phone (throttled, degrades on slow links; voice stays clear) ----------
    fun startVideo(ctx: Context, front: Boolean) {
        if (!accepted || videoOn) return
        videoOn = true
        videoEver = true                     // call-log: remember this was a video call
        mgr.setSpeaker(ctx, !mgr.hasHeadset(ctx))   // video: headset lage to usi par, warna loudspeaker
        camera = CameraCapture(ctx, front, Q_START) { jpeg -> latestVideo = jpeg; mgr.uiLocalVideo(jpeg) }.also { it.start() }
        sendMedia()
        videoSlots.drainPermits(); videoSlots.release(VIDEO_WINDOW)   // reset the flow-control window
        val t = Thread {
            var lastSent: ByteArray? = null
            while (alive && videoThread === Thread.currentThread()) {
                // wait for a free slot (an unacked-frame allowance). On a slow link the far phone's acks
                // lag, so we block here instead of queueing frames — that is what keeps latency low.
                val got = try { videoSlots.tryAcquire(900, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (e: Exception) { break }
                if (!got) {
                    // link is choking: drop quality a step and free a slot so we never deadlock, then retry
                    camera?.let { it.quality = (it.quality - 10).coerceAtLeast(Q_MIN) }
                    if (videoSlots.availablePermits() < VIDEO_WINDOW) videoSlots.release()
                    continue
                }
                val f = latestVideo
                if (f == null || f === lastSent) {
                    // nothing new to send yet: return the slot and wait briefly for the next camera frame
                    videoSlots.release()
                    try { Thread.sleep(15) } catch (e: Exception) { break }
                    continue
                }
                lastSent = f
                try { wire.send(T_JPEG, f) } catch (e: Exception) { videoSlots.release(); break }
            }
        }
        videoThread = t; t.isDaemon = true; t.start()
    }

    fun stopVideo() {
        videoOn = false; videoThread = null
        try { camera?.stop() } catch (e: Exception) {}
        camera = null; latestVideo = null
        sendMedia()
    }

    fun switchCamera() { try { camera?.switch() } catch (e: Exception) {} }

    fun sendChat(text: String) {
        try { wire.sendJson(JSONObject().put("t", "chat").put("text", text)) } catch (e: Exception) {}
    }

    /** Send a photo / file over the same encrypted channel, in chunks (never touches the relay in the clear). */
    fun sendFileBytes(name: String, photo: Boolean, bytes: ByteArray) {
        Thread {
            try {
                wire.sendJson(JSONObject().put("t", "fileStart").put("name", name).put("size", bytes.size).put("photo", photo))
                var i = 0; val chunk = 48 * 1024
                while (alive && i < bytes.size) {
                    val n = minOf(chunk, bytes.size - i)
                    wire.send(T_FILE, bytes.copyOfRange(i, i + n)); i += n
                }
                wire.sendJson(JSONObject().put("t", "fileEnd").put("name", name))
            } catch (e: Exception) {}
        }.apply { isDaemon = true; start() }
    }

    fun hangup(reason: String?) {
        try { wire.sendJson(JSONObject().put("t", "hangup").put("why", reason ?: "Call ended")) } catch (e: Exception) {}
        close()
    }

    fun close() {
        if (!alive) return
        alive = false
        try { Ringer.stop() } catch (e: Exception) {}                 // silence ring/ringback on any end
        try { CallService.cancelIncoming(ctx) } catch (e: Exception) {}
        recordThread = null; playThread = null; videoThread = null; videoOn = false
        try { camera?.stop() } catch (e: Exception) {}
        camera = null
        try { aec?.release() } catch (e: Exception) {}
        try { ns?.release() } catch (e: Exception) {}
        try { agc?.release() } catch (e: Exception) {}
        aec = null; ns = null; agc = null
        playQ.clear()
        try { mgr.endAudio(ctx) } catch (e: Exception) {}   // restore phone audio to normal
        try { wire.close() } catch (e: Exception) {}
    }

    // ---------- microphone → far phone ----------
    private fun startCapture() {
        if (recordThread != null) return
        val t = Thread {
            var rec: AudioRecord? = null
            try {
                val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                // If another app (e.g. a WhatsApp call that just ended) still holds the mic, the first
                // AudioRecord may come up UNINITIALIZED. Retry a few times with a short pause so the very
                // first SK call after another app's call still gets the mic (no "aawaz nahi ja rahi").
                var tries = 0
                while (alive && tries < 6) {
                    rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE * 2 / 2))
                    if (rec.state == AudioRecord.STATE_INITIALIZED) break
                    try { rec.release() } catch (e: Exception) {}
                    rec = null; tries++
                    try { Thread.sleep(150) } catch (e: InterruptedException) { return@Thread }
                }
                val mic = rec
                if (mic == null || mic.state != AudioRecord.STATE_INITIALIZED) return@Thread
                val id = mic.audioSessionId
                // create AND keep these (stored in fields) so the echo canceller stays on for the call
                // AEC is ALWAYS on (not gated by noiseCancel) — otherwise the far party hears their own
                // voice echo back off our loudspeaker/mic loop. NS/AGC follow the user's noiseCancel choice.
                try { if (AcousticEchoCanceler.isAvailable()) aec = AcousticEchoCanceler.create(id)?.apply { enabled = true } } catch (e: Exception) {}
                try { if (NoiseSuppressor.isAvailable()) ns = NoiseSuppressor.create(id)?.apply { enabled = noiseCancel } } catch (e: Exception) {}
                try { if (AutomaticGainControl.isAvailable()) agc = AutomaticGainControl.create(id)?.apply { enabled = true } } catch (e: Exception) {}
                mic.startRecording()
                val buf = ByteArray(640 * 2)  // ~40 ms at 16 kHz mono
                while (alive && recordThread === Thread.currentThread()) {
                    val n = mic.read(buf, 0, buf.size)
                    if (n > 0 && !micMuted) {
                        // Noise gate FIRST (before any boost): when you are not speaking, duck the mic so the
                        // constant background hiss / "shor" is not sent (and not then amplified ×MIC_TX_GAIN).
                        // This is what the far party was hearing as noise over/instead of your clear voice.
                        noiseGate(buf, n)
                        // Lift the outgoing voice toward full level (tanh soft-limiter: loud but clean) so the
                        // FAR party hears you at full volume even when you speak from a distance on loudspeaker
                        // / handsfree. The device's own AGC is often too weak, which is why you sounded faint
                        // ("earpiece jaisi") to them. Peaks compress smoothly, so no "phati phati" distortion.
                        amplifyTx(buf, n, MIC_TX_GAIN)
                        // feed the screen recorder our clean mic PCM (a copy — buf is reused next read)
                        val tap = recTap; if (tap != null) try { tap(buf.copyOf(n), true) } catch (e: Exception) {}
                        // compress (~8× smaller) so a weak network can carry the voice without lag/stutter
                        val enc = try { venc.encode(buf, n) } catch (e: Exception) { continue }
                        if (enc.isNotEmpty()) try { wire.send(T_AUDIO, enc) } catch (e: Exception) { break }
                    }
                }
            } catch (e: Exception) {
            } finally { try { rec?.stop(); rec?.release() } catch (e: Exception) {} }
        }
        recordThread = t; t.isDaemon = true; t.start()
    }

    // ---- noise gate state (record thread only) ----
    private var gateFloor = 0.0   // adaptive estimate of the background-noise level (mean |sample|)
    private var gateGain = 1f     // current gate multiplier (1 = fully open, decays toward GATE_DUCK)

    /** Soft noise gate on the outgoing mic. Opens instantly on speech (no clipped syllables) and fades
     *  the signal down to GATE_DUCK during silence, so steady background "shor" is not transmitted — and
     *  especially not amplified by MIC_TX_GAIN afterwards. Keeps a little bleed (not a hard cut) so the
     *  far party hears natural room tone, not a dead/robotic line. Operates in place on PCM16-LE. */
    private fun noiseGate(buf: ByteArray, len: Int) {
        var i = 0; var sum = 0L; var cnt = 0
        while (i + 1 < len) {
            val s = (((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)).toShort()).toInt()
            sum += if (s < 0) -s else s; cnt++; i += 2
        }
        if (cnt == 0) return
        val level = sum.toDouble() / cnt
        // track the floor: follow quiet frames down fast, creep up only slowly (so speech never raises it)
        gateFloor = if (gateFloor <= 0.0 || level < gateFloor) gateFloor * 0.9 + level * 0.1
                    else gateFloor * 0.995 + level * 0.005
        val openThresh = maxOf(gateFloor * 2.5, 110.0)   // speech must clearly exceed the noise floor
        gateGain = if (level > openThresh) 1f else (gateGain * 0.82f).coerceAtLeast(GATE_DUCK)
        if (gateGain < 0.999f) amplify(buf, len, gateGain)   // reuse the plain linear gain (no soft-limit)
    }

    /** Multiply PCM16 little-endian samples in place by [gain], clipping to the 16-bit range. */
    private fun amplify(buf: ByteArray, gain: Float) = amplify(buf, buf.size, gain)
    private fun amplify(buf: ByteArray, len: Int, gain: Float) {
        var i = 0
        while (i + 1 < len) {
            var s = (buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)   // signed 16-bit
            s = (s * gain).toInt()
            if (s > 32767) s = 32767 else if (s < -32768) s = -32768
            buf[i] = (s and 0xFF).toByte()
            buf[i + 1] = ((s shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    /** Louder-but-CLEAN gain for the outgoing mic: a tanh soft-limiter. Quiet speech (e.g. when you talk
     *  from a distance on loudspeaker/handsfree) is lifted close to full level so the FAR party hears you
     *  loud, while loud peaks compress smoothly instead of hard-clipping into "phati phati" distortion.
     *  This is what makes your voice reach the other side at full volume (they can then use their volume
     *  rocker to go up or down). */
    private fun amplifyTx(buf: ByteArray, len: Int, gain: Float) {
        val lim = 32767.0
        var i = 0
        while (i + 1 < len) {
            val s = (((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)).toShort()).toInt()
            val o = (lim * Math.tanh(s * gain / lim)).toInt()
            buf[i] = (o and 0xFF).toByte()
            buf[i + 1] = ((o shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    // ---------- far phone → speaker ----------
    private fun startPlayback() {
        if (playThread != null) return
        val t = Thread {
            var track: AudioTrack? = null
            try {
                val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(min, 640 * 2 * 2)).setTransferMode(AudioTrack.MODE_STREAM).build()
                try { track.setVolume(AudioTrack.getMaxVolume()) } catch (e: Exception) {}   // play at full track volume
                playTrack = track
                // apply the current route to this fresh track (speaker on a video call, earpiece on voice)
                try { if (Build.VERSION.SDK_INT >= 23) pinTrackRoute(ctx, speakerLoud) } catch (e: Exception) {}
                track.play()
                // Adaptive jitter buffer: wait for a small cushion before playing, and re-fill whenever the
                // network runs dry — this is what turns "ruk-ruk" (stuttering) audio into smooth speech on a
                // high-latency / lossy link (e.g. an international call), at the cost of a little delay.
                val PREBUFFER = 2            // ~80 ms cushion before (re)starting playback (low latency → less echo)
                var filling = true
                while (alive && playThread === Thread.currentThread()) {
                    if (filling) {
                        if (playQ.size < PREBUFFER) { Thread.sleep(8); continue }
                        filling = false      // cushion built: start draining
                    }
                    // Catch-up: if frames have piled up (a burst arrived after a network blip), drop the
                    // oldest and keep only the newest couple — otherwise that backlog becomes permanent
                    // one-way DELAY (you hear everything a second late). This keeps the talk near real time.
                    while (playQ.size > CATCHUP_FRAMES) playQ.poll()
                    val p = playQ.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (p == null) { filling = true; continue }   // ran dry → rebuild the cushion before resuming
                    // feed the screen recorder the CLEAN far-party PCM (before the loudspeaker boost
                    // below mutates it) so recordings get the far voice with no loudspeaker echo
                    val tap = recTap; if (tap != null) try { tap(p.copyOf(), false) } catch (e: Exception) {}
                    // Loud: the main loudness is the voice-call stream raised to MAX in setSpeaker(); on top
                    // of that a 1.8x software gain makes the loudspeaker clearly loud. (The old 3x multiply
                    // clipped badly → "phati phati"; 1.8x stays clean while being plenty loud.)
                    // Boost the far voice for whatever output is in use (loudspeaker / earpiece / Bluetooth).
                    // Earlier only the loudspeaker was boosted, so the earpiece and Bluetooth earbud were
                    // near-silent — this is why the far party's voice "only came on loudspeaker".
                    val g = rxGain; if (g > 1.05f) amplifyTx(p, p.size, g)   // soft-limited: loud but no clipping
                    track.write(p, 0, p.size)
                }
            } catch (e: Exception) {
            } finally { playTrack = null; try { track?.stop(); track?.release() } catch (e: Exception) {} }
        }
        playThread = t; t.isDaemon = true; t.start()
    }

    /** Pin the live playback track straight to the loudspeaker (on=true) or earpiece/headset (on=false).
     *  This is the OEM-proof route: some phones ignore AudioManager.setCommunicationDevice, but an
     *  AudioTrack honours its own setPreferredDevice. */
    @android.annotation.TargetApi(23)
    fun pinTrackRoute(ctx: Context, on: Boolean) {
        val tr = playTrack ?: return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        fun out(vararg types: Int) = outs.firstOrNull { it.type in types }
        val dev = if (on) out(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            else (out(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
                ?: out(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET)
                ?: out(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
        try { tr.setPreferredDevice(dev) } catch (e: Exception) {}
    }

    /** Pin the live playback track to one exact output device type (e.g. the earpiece), for the explicit
     *  audio-route selector. OEM-proof like pinTrackRoute. */
    @android.annotation.TargetApi(23)
    fun pinTrackRouteType(ctx: Context, type: Int) {
        val tr = playTrack ?: return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val dev = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == type }
        try { tr.setPreferredDevice(dev) } catch (e: Exception) {}
    }
}

/**
 * Rings a contact INTO a conference: opens a short encrypted call connection to their SK ID, sends the
 * conference code, and keeps it open until they accept (join the group), decline, or the ring times out.
 * This is separate from CallManager's single live session, so it can ring several contacts at once while
 * we ourselves are already in the conference group.
 */
object ConferenceInvite {
    private val main = Handler(Looper.getMainLooper())
    fun ring(appCtx: Context, handle: String, pub: String, name: String, confName: String, confPass: String) {
        Thread {
            var conn: RemoteClient.Connection? = null
            try {
                val client = RemoteClient(appCtx)
                val fromName = SkAccount(appCtx).let { it.displayName().ifBlank { it.handle() } }.ifBlank { "Someone" }
                val (c, _) = client.connectRelay(RemoteClient.callRoomFromHandle(handle), null, pub.ifBlank { null }, intent = "call") { }
                conn = c
                c.send(JSONObject().put("t", "confinvite").put("name", confName).put("pass", confPass).put("from", fromName))
                val deadline = System.currentTimeMillis() + 60_000   // ring for up to a minute
                while (System.currentTimeMillis() < deadline) {
                    val p = try { c.recv() } catch (e: Exception) { break }
                    if (p.isNotEmpty() && p[0].toInt() == RemoteClient.T_JSON) {
                        val t = JSONObject(String(p, 1, p.size - 1, Charsets.UTF_8)).optString("t")
                        if (t == "conf_ok" || t == "hangup" || t == "reject" || t == "busy") break
                    }
                }
            } catch (e: RemoteClient.RemoteError) {
                main.post { android.widget.Toast.makeText(appCtx, "${name.ifBlank { handle }} abhi conference ke liye online nahi", android.widget.Toast.LENGTH_SHORT).show() }
            } catch (e: Exception) {
            } finally { try { conn?.close() } catch (e: Exception) {} }
        }.apply { isDaemon = true; start() }
    }
}
