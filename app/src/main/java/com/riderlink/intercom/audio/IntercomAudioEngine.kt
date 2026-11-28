package com.riderlink.intercom.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioDeviceInfo
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.riderlink.intercom.music.MusicFrameSource
import com.riderlink.intercom.music.MusicLevel
import com.riderlink.intercom.protocol.CodecId
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-duplex 16 kHz mono 16-bit PCM engine with hardware AEC/AGC/noise suppression, a speech detector,
 * adaptive jitter buffer, in-ear chimes, and polite Google Maps/Waze coexistence.
 */
/** How a Host's engine reaches its riders when it mixes for a group (docs/adr/0002). */
interface GroupMixing {
    /** The riders to mix for right now (hot path, playback thread). */
    fun riders(): List<Any>

    /** The codec [rider] expects ([CodecId]). */
    fun codecFor(rider: Any): Byte

    /** The Host muted [rider]: nobody hears it (hot path, playback thread). */
    fun isMuted(rider: Any): Boolean = false

    /** How loud [rider] wants the group music (hot path, playback thread). */
    fun musicLevel(rider: Any): MusicLevel = MusicLevel.DEFAULT

    /**
     * Whether [rider] talking ducks the group music: false while that rider's phone plays through
     * its speaker, because its mic hears the music too (docs/adr/0004). Hot path, playback thread.
     */
    fun ducksMusic(rider: Any): Boolean = true

    /** Sends one encoded mix-minus frame to [rider] (hot path, playback thread; never blocks). */
    fun send(rider: Any, bytes: ByteArray, offset: Int, length: Int, codecId: Byte)
}

class IntercomAudioEngine(
    /** The codec a Peer's mic is sent in (its Link's agreed codec). Unused while hosting. */
    private val txCodecId: () -> Byte = { CodecId.PCM16_16K },
    private val shouldTransmit: () -> Boolean,
    /** Push-to-talk is held: everything the mic hears counts as speech. */
    private val isPushToTalkHeld: () -> Boolean,
    private val onEncodedFrame: (bytes: ByteArray, offset: Int, length: Int, codecId: Byte) -> Unit
) {
    private val codec: AudioCodec = Pcm16Codec()
    /** Decides when this phone's rider is speaking (docs/adr/0004); readable for diagnostics. */
    val speech = SpeechDetector()
    val jitterBuffer = JitterBuffer()
    val chimePlayer = InEarChimePlayer()

    private val running = AtomicBoolean(false)
    private val pausedForCall = AtomicBoolean(false)

    @Volatile
    var remoteAudioMuted: Boolean = false

    /**
     * Set while hosting: frames from each rider go to their own buffer in [groupMixer], and every
     * playback tick sends each rider its mix-minus. Null on a Peer, which plays the Host's single
     * stream from [jitterBuffer]. Change it only while the engine is stopped.
     */
    @Volatile
    var groupMixing: GroupMixing? = null
        set(value) {
            field = value
            groupMixer.reset()
        }

    private val groupMixer = GroupAudioMixer<Any>()
    private val mixTxBytes = ByteArray(AudioConfig.BYTES_PER_FRAME)

    // Opus keeps state per stream (docs/adr/0002):
    private val micOpus = OpusCodec() // capture thread: a Peer's mic
    private val opusDecoders = HashMap<Any, OpusCodec>() // rxDecodeLock: one per source
    private val riderEncoders = HashMap<Any, OpusCodec>() // playback thread: a talker's own mix
    // Playback thread: one shared listener mix per share key (a music level, or 0 without music),
    // each its own Opus stream, encoded at most once per tick.
    private val listenerOpus = Array(SHARE_KEYS) { OpusCodec() }
    private val sharedOpusBytes = Array(SHARE_KEYS) { ByteArray(OpusCodec.MAX_PACKET_BYTES) }
    private val sharedPcmBytes = Array(SHARE_KEYS) { ByteArray(AudioConfig.BYTES_PER_FRAME) }
    private val sharedOpusLen = IntArray(SHARE_KEYS)
    private val sharedPcmLen = IntArray(SHARE_KEYS)

    /** Group music while hosting: pulled one 20 ms frame per tick; null when nothing plays. */
    @Volatile
    var musicSource: MusicFrameSource? = null

    /** How loud the Host itself hears the group music. */
    @Volatile
    var hostMusicLevel: MusicLevel = MusicLevel.DEFAULT

    private val musicFrame = ShortArray(AudioConfig.SAMPLES_PER_FRAME)
    private var musicBitrateOn = false

    /** Playback thread: ticks since the last music frame, so a short gap doesn't flip the bitrate. */
    private var ticksWithoutMusic = MUSIC_BITRATE_HOLD_TICKS

    // Made once, refilled every tick: the mix path allocates nothing per frame.
    private val musicInput = GroupAudioMixer.MusicInput<Any>(musicFrame, MusicLevel.DEFAULT) { rider ->
        groupMixing?.musicLevel(rider) ?: MusicLevel.OFF
    }
    private val isRiderMuted: (Any) -> Boolean = { rider -> groupMixing?.isMuted(rider) == true }
    private val riderDucksMusic: (Any) -> Boolean = { rider -> groupMixing?.ducksMusic(rider) != false }

    /** While hosting: whether the Host talking ducks the music (false while it plays through its speaker). */
    @Volatile
    var hostMicDucksMusic: Boolean = true

    /** Rolling mix-tick cost while hosting, for diagnostics and field checks. */
    @Volatile
    var lastMixTickMicros: Long = 0L
        private set

    private val txCapturePcm = ShortArray(AudioConfig.SAMPLES_PER_FRAME)
    private val txSpeechPcm = ShortArray(AudioConfig.SAMPLES_PER_FRAME)
    private val txEncodedBytes = ByteArray(AudioConfig.BYTES_PER_FRAME)
    private val rxDecodePcm = ShortArray(AudioConfig.SAMPLES_PER_FRAME)
    private val rxPlayPcm = ShortArray(AudioConfig.SAMPLES_PER_FRAME)
    private val rxDecodeLock = Any()
    private val recorderLock = Any()
    private val playerLock = Any()

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var agc: AutomaticGainControl? = null
    private var ns: NoiseSuppressor? = null

    private var captureThread: Thread? = null

    /** The headset's mic, when one is connected; null lets Android choose (the phone's mic). */
    @Volatile
    private var preferredMic: AudioDeviceInfo? = null

    /** Set when [preferredMic] changes; the capture thread reopens its recorder and clears it. */
    @Volatile
    private var reopenMic = false

    /**
     * Debug builds: every [SpeechWindow.FRAMES] mic frames (0.5 s), what the speech detector heard
     * (capture thread). Null in release builds, so it costs nothing there.
     */
    @Volatile
    var onSpeechWindow: ((SpeechWindow) -> Unit)? = null

    /** Debug builds: every raw mic frame, before the speech detector (capture thread). */
    @Volatile
    var onRawMicFrame: ((ShortArray) -> Unit)? = null
    private val speechWindow = SpeechWindow()

    /** Called (on any thread) with the mic the recorder actually ended up on. */
    @Volatile
    var onMicRouted: (AudioDeviceInfo?) -> Unit = {}

    private val mainHandler = Handler(Looper.getMainLooper())
    private val micRoutingListener = AudioRouting.OnRoutingChangedListener { routing -> onMicRouted(routing.routedDevice) }
    private var playbackThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        pausedForCall.set(false)
        jitterBuffer.reset()
        startAudioThreads()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        stopAudioThreads()
        chimePlayer.clear()
        jitterBuffer.reset()
        groupMixer.reset()
        synchronized(rxDecodeLock) { opusDecoders.clear() }
        riderEncoders.clear()
    }

    fun setPausedForCall(paused: Boolean) {
        if (!running.get()) return
        if (pausedForCall.compareAndSet(!paused, paused)) {
            if (paused) {
                stopAudioThreads()
            } else {
                jitterBuffer.reset()
                groupMixer.reset()
                startAudioThreads()
            }
        }
    }

    /**
     * Records from [mic] from now on (any thread, returns at once). Android doesn't always move a
     * mic that is already open when a headset connects, so the capture thread reopens a running
     * mic after its current 20 ms read, a gap of about 0.1 s.
     */
    fun setPreferredMic(mic: AudioDeviceInfo?) {
        if (preferredMic?.id == mic?.id) return
        preferredMic = mic
        reopenMic = true
    }

    /** While hosting: whether the Host and which riders spoke in the last ~300 ms. */
    fun groupSpeaking(): Pair<Boolean, Set<Any>> = groupMixer.recentTalkers()

    fun resetJitterBuffer() {
        jitterBuffer.reset()
        groupMixer.reset()
    }

    /** One frame from [source] (a rider when hosting, the Host's mix on a Peer). */
    fun onIncomingAudio(source: Any, codecId: Byte, sequenceNumber: Long, payload: ByteArray, offset: Int, length: Int) {
        if (!running.get() || pausedForCall.get() || length <= 0) return
        if (codecId != CodecId.OPUS && length < AudioConfig.BYTES_PER_FRAME) return
        synchronized(rxDecodeLock) {
            val samples = if (codecId == CodecId.OPUS) {
                opusDecoders.getOrPut(source) { OpusCodec() }.decode(payload, offset, length, rxDecodePcm)
            } else {
                codec.decode(payload, offset, AudioConfig.BYTES_PER_FRAME, rxDecodePcm)
            }
            if (groupMixing != null) {
                groupMixer.onIncoming(source, sequenceNumber, rxDecodePcm, samples)
            } else {
                jitterBuffer.push(sequenceNumber, rxDecodePcm, samples)
            }
        }
    }

    fun playChime(type: ChimeType) {
        chimePlayer.enqueue(type)
    }

    fun setMicSensitivity(sensitivity: MicSensitivity) {
        speech.sensitivity = sensitivity
    }

    private fun startAudioThreads() {
        if (captureThread != null || playbackThread != null) return
        captureThread = Thread({ runCaptureLoop() }, "RiderLink-Audio-TX").apply {
            start()
        }
        playbackThread = Thread({ runPlaybackLoop() }, "RiderLink-Audio-RX").apply {
            start()
        }
    }

    private fun stopAudioThreads() {
        val cap = captureThread
        val play = playbackThread
        captureThread = null
        playbackThread = null

        cap?.interrupt()
        play?.interrupt()

        // Unblock native read()/write() calls first; let each thread's finally release handles,
        // then run idempotent fallback release only after join() completes.
        unblockRecorder()
        unblockPlayer()

        try {
            cap?.join(500L)
        } catch (_: InterruptedException) {
        }
        try {
            play?.join(500L)
        } catch (_: InterruptedException) {
        }

        releaseRecorder()
        releasePlayer()
    }

    private fun captureActive(): Boolean =
        running.get() && !pausedForCall.get() && !Thread.currentThread().isInterrupted

    /** Records until stopped; reopens the mic in place whenever [setPreferredMic] asks. */
    private fun runCaptureLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        while (captureActive()) {
            reopenMic = false
            if (!recordOnce()) return
        }
    }

    /**
     * Opens the recorder on the preferred mic and records until stopped (false) or until the
     * preferred mic changes (true: open it again). Only ever releases its own recorder.
     */
    @SuppressLint("MissingPermission")
    private fun recordOnce(): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(
            AudioConfig.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(AudioConfig.BYTES_PER_FRAME * 4)

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                AudioConfig.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
        } catch (_: Exception) {
            return false
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return false
        }

        synchronized(recorderLock) {
            if (!running.get() || pausedForCall.get()) {
                recorder.release()
                return false
            }
            audioRecord = recorder
            attachEffectsLocked(recorder.audioSessionId)
        }

        try {
            preferredMic?.let { mic -> runCatching { recorder.setPreferredDevice(mic) } }
            recorder.addOnRoutingChangedListener(micRoutingListener, mainHandler)
            recorder.startRecording()
            // A new mic (or the same one after a call) has its own noise floor: learn it afresh.
            speech.reset()
            // Often still null right after start; the routing listener reports it when it lands.
            recorder.routedDevice?.let { onMicRouted(it) }
            while (captureActive()) {
                if (reopenMic) return true
                val read = recorder.read(txCapturePcm, 0, AudioConfig.SAMPLES_PER_FRAME)
                if (read != AudioConfig.SAMPLES_PER_FRAME) {
                    if (read < 0) break
                    continue
                }

                onRawMicFrame?.invoke(txCapturePcm)
                // The detector hands each frame back 60 ms late with its verdict, so a word starts whole.
                val isSpeech = speech.process(txCapturePcm, txSpeechPcm, forceSpeech = isPushToTalkHeld())
                val pass = shouldTransmit() && isSpeech
                onSpeechWindow?.let { report -> if (speechWindow.add(speech, isSpeech)) report(speechWindow) }

                if (groupMixing != null) {
                    // Hosting: the mixer sends the Host's voice inside each rider's mix-minus.
                    groupMixer.submitHostMic(if (pass) txSpeechPcm else null, ducksMusic = hostMicDucksMusic)
                } else if (pass) {
                    val tx = if (txCodecId() == CodecId.OPUS) micOpus else codec
                    val encodedLen = tx.encode(txSpeechPcm, AudioConfig.SAMPLES_PER_FRAME, txEncodedBytes, 0)
                    if (encodedLen > 0) onEncodedFrame(txEncodedBytes, 0, encodedLen, tx.codecId)
                }
            }
        } catch (_: Exception) {
        } finally {
            releaseRecorder(owner = recorder)
        }
        return false
    }

    private fun runPlaybackLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minBuf = AudioTrack.getMinBufferSize(
            AudioConfig.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(AudioConfig.BYTES_PER_FRAME * 4)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(AudioConfig.SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        } catch (_: Exception) {
            return
        }

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return
        }

        synchronized(playerLock) {
            if (!running.get() || pausedForCall.get()) {
                track.release()
                return
            }
            audioTrack = track
        }

        try {
            track.play()
            while (running.get() && !pausedForCall.get() && !Thread.currentThread().isInterrupted) {
                val mixing = groupMixing
                if (mixing != null) {
                    val tickStart = System.nanoTime()
                    sharedOpusLen.fill(NOT_ENCODED)
                    sharedPcmLen.fill(NOT_ENCODED)
                    val music = if (musicSource?.readFrame(musicFrame) == true) {
                        musicInput.hostLevel = hostMusicLevel
                        musicInput
                    } else {
                        null
                    }
                    ticksWithoutMusic = if (music != null) 0 else (ticksWithoutMusic + 1).coerceAtMost(MUSIC_BITRATE_HOLD_TICKS)
                    useMusicBitrate(ticksWithoutMusic < MUSIC_BITRATE_HOLD_TICKS)
                    groupMixer.tick(mixing.riders(), rxPlayPcm, isRiderMuted, music, riderDucksMusic) { rider, pcm, shareKey ->
                        sendMix(mixing, rider, pcm, shareKey)
                    }
                    lastMixTickMicros = (System.nanoTime() - tickStart) / 1_000L
                    if (remoteAudioMuted) rxPlayPcm.fill(0)
                } else if (remoteAudioMuted) {
                    rxPlayPcm.fill(0)
                } else {
                    jitterBuffer.pop(rxPlayPcm)
                }
                chimePlayer.mixInto(rxPlayPcm, AudioConfig.SAMPLES_PER_FRAME)
                val written = track.write(rxPlayPcm, 0, AudioConfig.SAMPLES_PER_FRAME)
                if (written < 0) break
            }
        } catch (_: Exception) {
        } finally {
            releasePlayer()
        }
    }

    /** Encodes one rider's mix in its codec (each shared mix once per tick) and sends it. */
    private fun sendMix(mixing: GroupMixing, rider: Any, pcm: ShortArray, shareKey: Int) {
        val n = AudioConfig.SAMPLES_PER_FRAME
        val shared = shareKey != GroupAudioMixer.OWN_MIX
        if (mixing.codecFor(rider) == CodecId.OPUS) {
            if (shared) {
                if (sharedOpusLen[shareKey] == NOT_ENCODED) {
                    sharedOpusLen[shareKey] = listenerOpus[shareKey].encode(pcm, n, sharedOpusBytes[shareKey], 0)
                }
                val len = sharedOpusLen[shareKey]
                if (len > 0) mixing.send(rider, sharedOpusBytes[shareKey], 0, len, CodecId.OPUS)
            } else {
                val len = riderEncoders.getOrPut(rider) { newMixEncoder() }.encode(pcm, n, mixTxBytes, 0)
                if (len > 0) mixing.send(rider, mixTxBytes, 0, len, CodecId.OPUS)
            }
        } else if (shared) {
            if (sharedPcmLen[shareKey] == NOT_ENCODED) sharedPcmLen[shareKey] = codec.encode(pcm, n, sharedPcmBytes[shareKey], 0)
            mixing.send(rider, sharedPcmBytes[shareKey], 0, sharedPcmLen[shareKey], CodecId.PCM16_16K)
        } else {
            val len = codec.encode(pcm, n, mixTxBytes, 0)
            mixing.send(rider, mixTxBytes, 0, len, CodecId.PCM16_16K)
        }
    }

    private fun newMixEncoder() = OpusCodec().also {
        if (musicBitrateOn) it.setBitrate(OpusCodec.MUSIC_BITRATE_BPS)
    }

    /** Music needs more bits than voice; switch every Host mix encoder when music starts or stops. */
    private fun useMusicBitrate(on: Boolean) {
        if (on == musicBitrateOn) return
        musicBitrateOn = on
        val bps = if (on) OpusCodec.MUSIC_BITRATE_BPS else OpusCodec.DEFAULT_BITRATE_BPS
        listenerOpus.forEach { it.setBitrate(bps) }
        riderEncoders.values.forEach { it.setBitrate(bps) }
    }

    private fun attachEffectsLocked(audioSessionId: Int) {
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }
        try {
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(audioSessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }
        try {
            // Takes out steady noise (fans, wind roar, engine hum) before the speech detector (docs/adr/0004).
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(audioSessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }
    }

    private fun unblockRecorder() {
        synchronized(recorderLock) {
            val rec = audioRecord ?: return
            try {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Releases the open recorder and its effects. A capture thread passes its own [owner], so a
     * thread that outlived its stop can never release the recorder a newer thread opened.
     */
    private fun releaseRecorder(owner: AudioRecord? = null) {
        val rec: AudioRecord?
        val aecLocal: AcousticEchoCanceler?
        val agcLocal: AutomaticGainControl?
        val nsLocal: NoiseSuppressor?
        synchronized(recorderLock) {
            if (owner != null && audioRecord !== owner) {
                // Already released by a stop; just make sure this one is gone too.
                runCatching { owner.removeOnRoutingChangedListener(micRoutingListener) }
                runCatching { owner.release() }
                return
            }
            aecLocal = aec
            aec = null
            agcLocal = agc
            agc = null
            nsLocal = ns
            ns = null
            rec = audioRecord
            audioRecord = null
        }

        try {
            aecLocal?.release()
        } catch (_: Exception) {
        }
        try {
            agcLocal?.release()
        } catch (_: Exception) {
        }
        try {
            nsLocal?.release()
        } catch (_: Exception) {
        }
        if (rec == null) return
        runCatching { rec.removeOnRoutingChangedListener(micRoutingListener) }
        try {
            if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                rec.stop()
            }
        } catch (_: Exception) {
        }
        try {
            rec.release()
        } catch (_: Exception) {
        }
    }

    private fun unblockPlayer() {
        synchronized(playerLock) {
            val track = audioTrack ?: return
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun releasePlayer() {
        val track: AudioTrack?
        synchronized(playerLock) {
            track = audioTrack
            audioTrack = null
        }
        if (track == null) return
        try {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
                track.flush()
            }
        } catch (_: Exception) {
        }
        try {
            track.release()
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val NOT_ENCODED = -1

        /** Keep the music bitrate through gaps shorter than 1 s (50 ticks), e.g. between songs. */
        const val MUSIC_BITRATE_HOLD_TICKS = 50

        /** One shared mix per music level (0..3); without music everyone shares key 0. */
        val SHARE_KEYS = MusicLevel.entries.size
    }
}
