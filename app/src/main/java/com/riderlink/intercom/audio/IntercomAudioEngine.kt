package com.riderlink.intercom.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioDeviceInfo
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.riderlink.intercom.music.MusicFrameSource
import com.riderlink.intercom.music.MusicLevel
import com.riderlink.intercom.protocol.CodecId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

    /** How loud [rider] wants the group music, 0..100 (hot path, playback thread). */
    fun musicVolume(rider: Any): Int = (musicLevel(rider).gain * 100f).toInt()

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

    /** RiderLink's own level stage and limiter on the voice it sends (spec section 2). */
    val voiceLevel = VoiceLevel()

    /** Cuts wind and engine rumble below about 140 Hz from what is sent (second road test). */
    private val rumbleFilter = RumbleFilter()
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

    // Opus keeps state per stream (docs/adr/0002, 0005):
    private val micOpus = OpusCodec() // capture thread: a Peer's mic

    /**
     * While hosting: one Opus stream encoder per rider for the whole Ride, encoded by worker threads
     * off the playback thread (spec 8.2, ADR 0005). Made on the first mix tick, freed on stop.
     */
    @Volatile
    private var mixEncoders: MixEncoders? = null

    /** While hosting: frames were skipped for riders in most of the last few seconds (a faster phone should host). */
    val hostStruggling: Boolean get() = mixEncoders?.struggling == true

    /** While hosting, for the ride log: encoders, workers, frames encoded and skipped. */
    fun encodeSummary(): String = mixEncoders?.summary() ?: "-"

    /** Group music while hosting: pulled one 20 ms frame per tick; null when nothing plays. */
    @Volatile
    var musicSource: MusicFrameSource? = null

    /** How loud the Host itself hears the group music (0..100). */
    @Volatile
    var hostMusicVolume: Int = 60

    /** How loud the Host itself hears the group music. */
    var hostMusicLevel: MusicLevel
        get() = MusicLevel.fromWire(hostMusicVolume <= 0, hostMusicVolume)
        set(value) {
            hostMusicVolume = (value.gain * 100f).toInt()
        }

    private val musicFrame = ShortArray(AudioConfig.SAMPLES_PER_FRAME)
    @Volatile
    private var musicBitrateOn = false

    /** Playback thread: ticks since the last music frame, so a short gap doesn't flip the bitrate. */
    private var ticksWithoutMusic = MUSIC_BITRATE_HOLD_TICKS

    // Made once, refilled every tick: the mix path allocates nothing per frame.
    private val musicInput = GroupAudioMixer.MusicInput<Any>(musicFrame, 60) { rider ->
        groupMixing?.musicVolume(rider) ?: 0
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
    private val rxPlayPcm = ShortArray(AudioConfig.SAMPLES_PER_FRAME)
    private val recorderLock = Any()
    private val playerLock = Any()
    private val lifecycleLock = Any()

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var agc: AutomaticGainControl? = null
    private var ns: NoiseSuppressor? = null

    @Volatile
    private var captureThread: Thread? = null

    /** The headset's mic, when one is connected; null lets Android choose (the phone's mic). */
    @Volatile
    private var preferredMic: AudioDeviceInfo? = null

    /** Set when [preferredMic] changes; the capture thread reopens its recorder and clears it. */
    private val reopenMic = AtomicBoolean(false)

    /**
     * Debug builds: every [SpeechWindow.FRAMES] mic frames (0.5 s), what the speech detector heard
     * (capture thread). Null in release builds, so it costs nothing there.
     */
    @Volatile
    var onSpeechWindow: ((SpeechWindow) -> Unit)? = null

    /** Debug builds: every raw mic frame, before the speech detector (capture thread). */
    @Volatile
    var onRawMicFrame: ((ShortArray) -> Unit)? = null

    /** Every frame this phone plays, chimes included, just before it goes out (playback thread; the ride logger). */
    @Volatile
    var onPlayedFrame: ((ShortArray) -> Unit)? = null

    /** [DEBUG-net] Debug builds: logs arrival, mixing and playback health every 2 s. */
    @Volatile var netProbe: NetHealthProbe? = null
    private val speechWindow = SpeechWindow()

    /** Called (on any thread) with the mic the recorder actually ended up on. */
    @Volatile
    var onMicRouted: (AudioDeviceInfo?) -> Unit = {}

    /**
     * The mic setting and Android effects the recorder opens with ([CaptureSettings.DEFAULT]: echo
     * cancelling and noise suppression off). Only debug builds change it, for tests.
     */
    @Volatile
    var captureSettings: CaptureSettings = CaptureSettings.DEFAULT
        private set

    /**
     * Debug builds: each time the recorder opens (capture thread), its audio session and a line
     * saying what it opened with: the mic setting, each effect's phone default and what we set.
     * Null in release builds, so nothing extra runs there.
     */
    @Volatile
    var onCaptureOpened: ((audioSessionId: Int, report: String) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val micRoutingListener = AudioRouting.OnRoutingChangedListener { routing -> onMicRouted(routing.routedDevice) }
    @Volatile
    private var playbackThread: Thread? = null

    fun start() = synchronized(lifecycleLock) {
        if (!running.compareAndSet(false, true)) return
        pausedForCall.set(false)
        jitterBuffer.reset()
        startAudioThreads()
    }

    fun stop() = synchronized(lifecycleLock) {
        if (!running.compareAndSet(true, false)) return
        stopAudioThreads()
        chimePlayer.clear()
        jitterBuffer.reset()
        groupMixer.reset()
        // Free encoders if the playback thread has already exited; otherwise its finally block frees them.
        if (playbackThread?.isAlive != true) {
            mixEncoders?.close()
            mixEncoders = null
        }
    }

    fun setPausedForCall(paused: Boolean) = synchronized(lifecycleLock) {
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
        reopenMic.set(true)
    }

    /** Debug builds: records with [settings] from now on, reopening a running mic like [setPreferredMic]. */
    fun setCaptureSettings(settings: CaptureSettings) {
        if (captureSettings == settings) return
        captureSettings = settings
        reopenMic.set(true)
    }

    /** While hosting: whether the Host and which riders spoke in the last ~300 ms. */
    fun groupSpeaking(): Pair<Boolean, Set<Any>> = groupMixer.recentTalkers()

    /** For the ride log: each receive buffer's target, depth and counts (one line). */
    fun receiveSummary(): String =
        if (groupMixing != null) {
            groupMixer.debugBuffers().entries.joinToString(" ; ") { (k, b) -> "${(k as? com.riderlink.intercom.ride.PeerLink)?.riderId ?: "?"}: ${b.summary()}" }
                .ifEmpty { "-" }
        } else {
            "host: ${jitterBuffer.summary()}"
        }

    /**
     * For the ride log, a delay estimate without Bluetooth: what this phone adds before sending (the
     * capture frame, the speech look-ahead, and a Group Host's encode worker) ...
     */
    fun sendDelayMs(): Int =
        AudioConfig.FRAME_DURATION_MS * (1 + speech.lookAhead + if (groupMixing != null) 1 else 0)

    /** ... and what it adds after receiving: each receive buffer's target plus the playback buffer. */
    fun receiveDelaysMs(): List<Int> {
        val buffers = if (groupMixing != null) groupMixer.debugBuffers().values.toList() else listOf(jitterBuffer)
        return buffers.map { (it.targetDelayFrames + PLAYBACK_BUFFER_FRAMES) * AudioConfig.FRAME_DURATION_MS }
    }

    fun resetJitterBuffer() {
        jitterBuffer.reset()
        groupMixer.reset()
    }

    /**
     * One packet from [source] (a rider when hosting, the Host's mix on a Peer). It is buffered as
     * it came and decoded when its turn to play comes (spec section 4).
     */
    fun onIncomingAudio(source: Any, codecId: Byte, sequenceNumber: Long, senderTimeMs: Long, payload: ByteArray, offset: Int, length: Int) {
        if (!running.get() || pausedForCall.get() || length <= 0) return
        if (codecId != CodecId.OPUS && length < AudioConfig.BYTES_PER_FRAME) return
        netProbe?.onArrival(source) // [DEBUG-net]
        val len = if (codecId == CodecId.OPUS) length else AudioConfig.BYTES_PER_FRAME
        if (groupMixing != null) {
            groupMixer.onIncoming(source, sequenceNumber, senderTimeMs, codecId, payload, offset, len)
        } else {
            jitterBuffer.push(sequenceNumber, senderTimeMs, codecId, payload, offset, len)
        }
    }

    fun playChime(type: ChimeType) {
        chimePlayer.enqueue(type)
    }

    fun setMicSensitivity(sensitivity: MicSensitivity) {
        speech.sensitivity = sensitivity
    }

    /**
     * Tunes the pipeline for a Two-way ride (ADR 0006), once per ride, before speech flows: a longer
     * speech look-ahead (100 ms, so soft word starts go out), 32 kbps voice both ways, and on the
     * Host the one rider's stream encoded inline (no worker frame). A Group ride keeps the defaults.
     */
    fun setTwoWay(on: Boolean) {
        twoWay = on
        voiceBitrateBps = if (on) OpusCodec.TWO_WAY_BITRATE_BPS else OpusCodec.DEFAULT_BITRATE_BPS
        pendingLookAhead.set(if (on) SpeechDetector.TWO_WAY_LOOK_AHEAD_FRAMES else SpeechDetector.DELAY_FRAMES)
        if (!musicBitrateOn) mixEncoders?.setBitrate(voiceBitrateBps)
    }

    @Volatile private var twoWay = false
    @Volatile private var voiceBitrateBps = OpusCodec.DEFAULT_BITRATE_BPS
    /** Applied by the capture thread before its next frame; -1 when nothing is waiting. */
    private val pendingLookAhead = AtomicInteger(-1)
    private var micOpusBitrate = OpusCodec.DEFAULT_BITRATE_BPS // capture thread only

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
            reopenMic.set(false)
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

        val settings = captureSettings
        val report = if (onCaptureOpened != null) StringBuilder() else null
        var source = settings.source
        var recorder = openRecorder(source.androidSource, minBuf)
        if (recorder == null && source != MicSource.VOICE_COMMUNICATION) {
            // Debug A/B only: a phone that refuses this mic setting falls back instead of going silent.
            report?.append("${source.key} refused, fell back; ")
            source = MicSource.VOICE_COMMUNICATION
            recorder = openRecorder(source.androidSource, minBuf)
        }
        if (recorder == null) return false

        synchronized(recorderLock) {
            if (!running.get() || pausedForCall.get()) {
                recorder.release()
                return false
            }
            audioRecord = recorder
            report?.append("source=${source.key}")
            attachEffectsLocked(recorder.audioSessionId, settings, report)
        }

        try {
            preferredMic?.let { mic -> runCatching { recorder.setPreferredDevice(mic) } }
            recorder.addOnRoutingChangedListener(micRoutingListener, mainHandler)
            recorder.startRecording()
            if (report != null) onCaptureOpened?.invoke(recorder.audioSessionId, report.toString())
            // A new mic (or the same one after a call) has its own noise floor: learn it afresh.
            speech.reset()
            rumbleFilter.reset()
            voiceLevel.reset()
            // Often still null right after start; the routing listener reports it when it lands.
            recorder.routedDevice?.let { onMicRouted(it) }
            while (captureActive()) {
                if (reopenMic.get()) return true
                val read = recorder.read(txCapturePcm, 0, AudioConfig.SAMPLES_PER_FRAME)
                if (read != AudioConfig.SAMPLES_PER_FRAME) {
                    if (read < 0) break
                    continue
                }

                netProbe?.onRead() // [DEBUG-net]
                onRawMicFrame?.invoke(txCapturePcm)
                // The detector hands each frame back 60 ms late with its verdict, so a word starts whole.
                val lookAhead = pendingLookAhead.getAndSet(-1)
                if (lookAhead >= 0) {
                    speech.setLookAhead(lookAhead)
                }
                val alwaysOpen = speech.sensitivity == MicSensitivity.ALWAYS_OPEN
                val isSpeech = speech.process(txCapturePcm, txSpeechPcm, forceSpeech = isPushToTalkHeld() || alwaysOpen)
                val voiceActiveForGainAndDuck = if (alwaysOpen) {
                    speech.speaking || speech.levelDb >= speech.noiseFloorDb + 6f
                } else {
                    isSpeech
                }
                // After the detector: cut the rumble, bring speech to a steady level, never clip what's sent.
                rumbleFilter.process(txSpeechPcm, AudioConfig.SAMPLES_PER_FRAME)
                voiceLevel.process(txSpeechPcm, AudioConfig.SAMPLES_PER_FRAME, speaking = voiceActiveForGainAndDuck)
                val pass = shouldTransmit() && isSpeech
                onSpeechWindow?.let { report -> if (speechWindow.add(speech, isSpeech)) report(speechWindow) }

                if (groupMixing != null) {
                    // Hosting: the mixer sends the Host's voice inside each rider's mix-minus.
                    groupMixer.submitHostMic(
                        if (pass) txSpeechPcm else null,
                        ducksMusic = hostMicDucksMusic && voiceActiveForGainAndDuck
                    )
                } else if (pass) {
                    val bps = voiceBitrateBps
                    if (bps != micOpusBitrate) { micOpus.setBitrate(bps); micOpusBitrate = bps }
                    val tx = if (txCodecId() == CodecId.OPUS) micOpus else codec
                    val encodedLen = tx.encode(txSpeechPcm, AudioConfig.SAMPLES_PER_FRAME, txEncodedBytes, 0)
                    if (encodedLen > 0) onEncodedFrame(txEncodedBytes, 0, encodedLen, tx.codecId)
                }
            }
        } catch (e: Exception) {
            if (captureActive()) com.riderlink.intercom.AppLog.w("Audio capture loop failed: ${e.message}")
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
        ).coerceAtLeast(AudioConfig.BYTES_PER_FRAME * PLAYBACK_BUFFER_FRAMES)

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
                    val encoders = mixEncoders ?: MixEncoders(
                        // Encode off the playback thread so socket sends never stall audio ticks.
                        workers = if (twoWay) 1 else MixEncoders.DEFAULT_WORKERS
                    ) { rider, bytes, len ->
                        groupMixing?.send(rider, bytes, 0, len, CodecId.OPUS)
                    }.also {
                        mixEncoders = it
                        it.setBitrate(if (musicBitrateOn) OpusCodec.MUSIC_BITRATE_BPS else voiceBitrateBps)
                    }
                    val riders = mixing.riders()
                    encoders.ensure(riders)
                    val music = if (musicSource?.readFrame(musicFrame) == true) {
                        musicInput.hostVolume = hostMusicVolume
                        musicInput
                    } else {
                        null
                    }
                    ticksWithoutMusic = if (music != null) 0 else (ticksWithoutMusic + 1).coerceAtMost(MUSIC_BITRATE_HOLD_TICKS)
                    useMusicBitrate(ticksWithoutMusic < MUSIC_BITRATE_HOLD_TICKS)
                    groupMixer.tick(riders, rxPlayPcm, isRiderMuted, music, riderDucksMusic) { rider, pcm, _ ->
                        sendMix(mixing, encoders, rider, pcm)
                    }
                    encoders.tick()
                    lastMixTickMicros = (System.nanoTime() - tickStart) / 1_000L
                    if (remoteAudioMuted) rxPlayPcm.fill(0)
                } else if (remoteAudioMuted) {
                    rxPlayPcm.fill(0)
                } else {
                    jitterBuffer.pop(rxPlayPcm)
                }
                chimePlayer.mixInto(rxPlayPcm, AudioConfig.SAMPLES_PER_FRAME)
                onPlayedFrame?.invoke(rxPlayPcm)
                val written = track.write(rxPlayPcm, 0, AudioConfig.SAMPLES_PER_FRAME)
                if (written < 0) break
                netProbe?.let { probe -> // [DEBUG-net]
                    probe.onTick(if (mixing != null) lastMixTickMicros else 0L)
                    if (mixing != null) {
                        probe.report("HOST", groupMixer.debugBuffers(), track, groupMixer.debugMicOverwritten, groupMixer.debugMicMissed)
                    } else {
                        probe.report("PEER", mapOf("host" to jitterBuffer), track, 0L, 0L)
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get() && !pausedForCall.get()) com.riderlink.intercom.AppLog.w("Audio playback loop failed: ${e.message}")
        } finally {
            if (!running.get()) {
                mixEncoders?.close()
                mixEncoders = null
            }
            releasePlayer(owner = track)
        }
    }

    /**
     * Hands one rider's mix-minus on: Opus riders to their own encoder on a worker (ADR 0005), PCM
     * riders (Safari, older Peers) straight out. [pcm] is reused after this returns.
     */
    private fun sendMix(mixing: GroupMixing, encoders: MixEncoders, rider: Any, pcm: ShortArray) {
        if (mixing.codecFor(rider) == CodecId.OPUS) {
            encoders.submit(rider, pcm)
        } else {
            val len = codec.encode(pcm, AudioConfig.SAMPLES_PER_FRAME, mixTxBytes, 0)
            mixing.send(rider, mixTxBytes, 0, len, CodecId.PCM16_16K)
        }
    }

    /** Music needs more bits than voice; every rider's encoder switches when music starts or stops. */
    private fun useMusicBitrate(on: Boolean) {
        if (on == musicBitrateOn) return
        musicBitrateOn = on
        mixEncoders?.setBitrate(if (on) OpusCodec.MUSIC_BITRATE_BPS else voiceBitrateBps)
    }

    /** Null if Android won't open a recorder for [source]. */
    @SuppressLint("MissingPermission")
    private fun openRecorder(source: Int, minBuf: Int): AudioRecord? {
        val recorder = try {
            AudioRecord(source, AudioConfig.SAMPLE_RATE_HZ, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf)
        } catch (_: Exception) {
            return null
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return null
        }
        return recorder
    }

    /**
     * Applies [settings] to Android's three capture effects. Creating an effect takes control of
     * the phone's own copy (docs: the app's priority beats the platform's), so "phone default"
     * creates nothing. When [report] is wanted (debug builds), a phone-default effect is created
     * just long enough to read its default, then released, which hands control back.
     */
    private fun attachEffectsLocked(audioSessionId: Int, settings: CaptureSettings, report: StringBuilder?) {
        aec = attachEffect("aec", settings.echoCancelling, report, { AcousticEchoCanceler.isAvailable() }) {
            AcousticEchoCanceler.create(audioSessionId)
        }
        agc = attachEffect("agc", settings.automaticGain, report, { AutomaticGainControl.isAvailable() }) {
            AutomaticGainControl.create(audioSessionId)
        }
        // Takes out steady noise (fans, wind roar, engine hum) before the speech detector (docs/adr/0004).
        ns = attachEffect("ns", settings.noiseSuppression, report, { NoiseSuppressor.isAvailable() }) {
            NoiseSuppressor.create(audioSessionId)
        }
    }

    private fun <T : AudioEffect> attachEffect(
        name: String,
        choice: EffectChoice,
        report: StringBuilder?,
        isAvailable: () -> Boolean,
        create: () -> T?
    ): T? {
        if (choice == EffectChoice.PHONE_DEFAULT && report == null) return null
        if (runCatching(isAvailable).getOrDefault(false) != true) {
            report?.append(" $name=unavailable")
            return null
        }
        val effect = runCatching(create).getOrNull()
        if (effect == null) {
            report?.append(" $name=failed")
            return null
        }
        val phoneDefault = runCatching { effect.enabled }.getOrNull()
        if (choice == EffectChoice.PHONE_DEFAULT) {
            runCatching { effect.release() }
            report?.append(" $name(${effect.label()} default=$phoneDefault)=left")
            return null
        }
        runCatching { effect.enabled = choice == EffectChoice.ON }
        report?.append(
            " $name(${effect.label()} default=$phoneDefault)=${runCatching { effect.enabled }.getOrNull()}" +
                " control=${runCatching { effect.hasControl() }.getOrNull()}"
        )
        return effect
    }

    private fun AudioEffect.label(): String =
        runCatching { descriptor.let { "${it.name}/${it.implementor}" } }.getOrDefault("?")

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
                // Already released by a stop; just make sure this one is gone outside the lock.
                aecLocal = null
                agcLocal = null
                nsLocal = null
                rec = owner
            } else {
                aecLocal = aec
                aec = null
                agcLocal = agc
                agc = null
                nsLocal = ns
                ns = null
                rec = audioRecord
                audioRecord = null
            }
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

    private fun releasePlayer(owner: AudioTrack? = null) {
        val track: AudioTrack?
        synchronized(playerLock) {
            if (owner != null && audioTrack !== owner) {
                track = owner
            } else {
                track = audioTrack
                audioTrack = null
            }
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
        /** The speaker's own buffer: 40 ms (was 80; spec section 4), on top of the jitter buffer. */
        const val PLAYBACK_BUFFER_FRAMES = 2

        /** Keep the music bitrate through gaps shorter than 1 s (50 ticks), e.g. between songs. */
        const val MUSIC_BITRATE_HOLD_TICKS = 50
    }
}
