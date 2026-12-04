package com.riderlink.intercom.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.util.Log
import com.riderlink.intercom.RiderProfile
import com.riderlink.intercom.audio.ChimeType
import com.riderlink.intercom.audio.GroupMixing
import com.riderlink.intercom.audio.IntercomAudioEngine
import com.riderlink.intercom.audio.MicClipRecorder
import com.riderlink.intercom.audio.MicSensitivity
import com.riderlink.intercom.audio.NetHealthProbe // [DEBUG-net]
import com.riderlink.intercom.audio.SpeechModel
import com.riderlink.intercom.audio.SpeechReading
import com.riderlink.intercom.music.HostMusicPlayer
import com.riderlink.intercom.music.MusicLevel
import com.riderlink.intercom.protocol.CodecId
import com.riderlink.intercom.ride.PeerLink
import com.riderlink.intercom.ride.Ride
import com.riderlink.intercom.ride.RideKind
import com.riderlink.intercom.ride.RideOutcome
import com.riderlink.intercom.ride.RidePhase
import com.riderlink.intercom.ride.RideRole
import com.riderlink.intercom.ride.RideState
import com.riderlink.intercom.service.AudioRouteState
import com.riderlink.intercom.service.HardwareButtonController
import com.riderlink.intercom.service.HeadsetRouteManager
import com.riderlink.intercom.service.PhoneCallInterruptionHandler
import com.riderlink.intercom.service.TalkControlState
import com.riderlink.intercom.service.TalkMode
import com.riderlink.intercom.service.TalkModeController
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The voice side of a Ride: audio engine, talk control, headset routing, phone-call pause and
 * hardware buttons, all app-scoped (docs/adr/0001).
 *
 * It reacts to the Ride's state: the audio pipeline runs while the ride is live, and link changes
 * play chimes and mute/resync incoming audio. This glue is temporary; architecture candidate #04
 * (a deep voice pipeline) absorbs it, and #06 (talk control) absorbs the button and chime rules.
 *
 * Main thread only, except [onVoice] (link receive threads) and the engine's own audio threads.
 */
class RideVoice(
    context: Context,
    private val ride: Ride,
    /** The Host's group music (docs/adr/0003); only fed to the mixer while hosting. */
    private val music: HostMusicPlayer,
    /** Keeps this rider's Mic sensitivity across rides and restarts. */
    private val profile: RiderProfile,
    private val scope: CoroutineScope
) {
    private val talk = TalkModeController(profile.micSensitivity)
    val talkControlState: StateFlow<TalkControlState> = talk.state

    private val engine = IntercomAudioEngine(
        // A Peer has one Link, to its Host; send the mic in whatever codec that Link agreed.
        txCodecId = { ride.voiceTargets.firstOrNull()?.codecId ?: CodecId.PCM16_16K },
        shouldTransmit = { talk.shouldTransmitMic() },
        isPushToTalkHeld = {
            val s = talk.state.value
            s.mode == TalkMode.PUSH_TO_TALK && s.isPttTransmitting
        },
        onEncodedFrame = { bytes, offset, length, _ -> ride.sendVoice(bytes, offset, length) }
    )

    /** While hosting, the engine mixes for every link the Ride currently has. */
    private val hostMixing = object : GroupMixing {
        override fun riders(): List<Any> = ride.voiceTargets

        override fun codecFor(rider: Any): Byte = (rider as PeerLink).codecId

        override fun isMuted(rider: Any): Boolean = ride.isHostMuted(rider as PeerLink)

        override fun musicLevel(rider: Any): MusicLevel = ride.musicLevelOf(rider as PeerLink)

        override fun musicVolume(rider: Any): Int = ride.musicVolumeOf(rider as PeerLink)

        override fun ducksMusic(rider: Any): Boolean = ride.ducksMusic(rider as PeerLink)

        override fun send(rider: Any, bytes: ByteArray, offset: Int, length: Int, codecId: Byte) {
            ride.sendVoiceTo(rider as PeerLink, bytes, offset, length)
        }
    }

    private val headset = HeadsetRouteManager(context)
    val audioRouteState: StateFlow<AudioRouteState> = headset.routeState

    private val callHandler = PhoneCallInterruptionHandler(context) { onLocalCallChanged(it) }

    private val buttons = HardwareButtonController(
        context = context,
        getTalkMode = { talk.state.value.mode },
        onPttPressedChanged = { setPttPressed(it) },
        onTogglePtt = { togglePtt() },
        onToggleMute = { toggleMute() },
        isRecording = { recording.recording.value },
        onMarker = { markRide("headset") }
    )

    /** The ride logger (ticket 21): every ride in debug builds; in release with the Diagnostics switch. */
    val recording = RideRecording(context, engine, ride, headset.routeState, talk.state, profile, scope)

    private var pipelineStarted = false
    private var wasLinked = false
    private var wasPeerOnCall = false

    private val linkChimePolicy = LinkChimePolicy(
        schedule = { delayMs, block ->
            val job = scope.launch {
                delay(delayMs)
                block()
            }
            com.riderlink.intercom.ride.Cancellable { job.cancel() }
        },
        playChime = { type -> if (pipelineStarted) engine.playChime(type) },
        onProlongedDrop = { if (pipelineStarted) engine.resetJitterBuffer() }
    )

    /** Stops the pipeline once a goodbye chime has had time to play; cancelled if a ride starts. */
    private var deferredStop: Job? = null

    /** While hosting: reports who's speaking to the Ride a few times a second, for the roster. */
    private var speakingReporter: Job? = null

    val jitterDepthFrames: Int
        get() = engine.jitterBuffer.currentDepthFrames

    /** While hosting: this phone keeps skipping riders' frames, so a faster phone should host (spec 8.2). */
    val hostStruggling: Boolean
        get() = engine.hostStruggling

    /** While hosting: how long the last 20 ms mix tick took (mixing + encoding), in microseconds. */
    val mixTickMicros: Long
        get() = engine.lastMixTickMicros

    init {
        scope.launch { ride.state.collect { onRideState(it) } }
        scope.launch { ride.musicVolume.collect { engine.hostMusicVolume = it } }
        scope.launch { music.state.collect { ride.setNowPlaying(it.nowPlaying) } }
        // Riders' music buttons, when the Host allows them (switch kept in the profile).
        ride.attachMusicRemote(object : com.riderlink.intercom.ride.MusicRemote {
            override fun loadAllowed() = profile.musicControlAllowed
            override fun saveAllowed(allowed: Boolean) { profile.musicControlAllowed = allowed }
            override fun onMusicCommand(command: com.riderlink.intercom.protocol.MusicCommand) = when (command) {
                com.riderlink.intercom.protocol.MusicCommand.PLAY_PAUSE -> music.togglePlay()
                com.riderlink.intercom.protocol.MusicCommand.NEXT -> music.next()
                com.riderlink.intercom.protocol.MusicCommand.PREVIOUS -> music.previous()
            }
        })
        // The mic follows the headset: the engine records from the headset's own mic and reports
        // back which mic Android really used, for the ride screen.
        // [DEBUG-net] Also written to files/net-health.log: some phones (vivo) drop an app's logcat lines.
        val netLogFile = java.io.File(context.filesDir, "net-health.log")
        val isDebug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val netLogExecutor = if (isDebug) {
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "RiderLink-NetLog").apply { isDaemon = true }
            }
        } else {
            null
        }
        if (isDebug) netLogExecutor?.execute { runCatching { netLogFile.delete() } }
        val netClock = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
        val netLog: (String) -> Unit = { line ->
            Log.i(NET_LOG_TAG, line)
            recording.event(line)
            if (isDebug) {
                val stamp = synchronized(netClock) { netClock.format(java.util.Date()) }
                netLogExecutor?.execute {
                    runCatching {
                        if (netLogFile.length() < 2L * 1024L * 1024L) {
                            netLogFile.appendText("$stamp $line\n")
                        }
                    }
                }
            }
        }
        engine.onMicRouted = {
            netLog("[DEBUG-net] mic routed: type ${it?.type} ${it?.productName} rates ${it?.sampleRates?.toList()}")
            headset.onMicRouted(it)
        }
        // Debug builds log what the speech detector hears every half second, for tuning on the road.
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            engine.onSpeechWindow = { window -> Log.d(SPEECH_LOG_TAG, window.toString()) }
            engine.netProbe = NetHealthProbe(netLog) // [DEBUG-net]
            keepMicClipsForDebugging(context)
            CaptureDebugTools(context, engine, headset) { recording.event(it) }.install() // tickets 15 and 16
        }
        // The ride logger hears the raw mic and what this phone plays (it does nothing unless recording).
        engine.onRawMicFrame = { frame ->
            micClips?.add(frame)
            recording.recorder.onMicFrame(frame)
        }
        engine.onPlayedFrame = { frame -> recording.recorder.onPlayedFrame(frame) }
        scope.launch { headset.preferredMic.collect { engine.setPreferredMic(it) } }
        // A phone playing through its speaker hears the music in its own mic, so its voice mustn't
        // duck the music (docs/adr/0004): the Host just stops counting it; a Peer tells its Host.
        scope.launch {
            headset.routeState.map { it.isSpeakerFallback }.distinctUntilChanged().collect { onSpeaker ->
                engine.hostMicDucksMusic = !onSpeaker
                ride.setOnSpeaker(onSpeaker)
            }
        }
    }

    /** Debug builds: the last minute of raw mic audio, saved when a ride ends (and on request). */
    private var micClips: MicClipRecorder? = null

    /**
     * Debug builds: keeps the last 60 s of raw mic audio, and saves it as a WAV in the app's files when
     * the ride ends or on
     * `adb shell am broadcast -a com.riderlink.intercom.debug.SAVE_MIC_CLIP`. Pull it with
     * `adb exec-out run-as com.riderlink.intercom cat files/mic-clip.wav > mic-clip.wav`.
     */
    private fun keepMicClipsForDebugging(context: Context) {
        val recorder = MicClipRecorder(seconds = 60)
        micClips = recorder
        micClipFile = File(context.filesDir, "mic-clip.wav")
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) = saveMicClip()
        }
        ContextCompat.registerReceiver(
            context.applicationContext,
            receiver,
            IntentFilter(SAVE_MIC_CLIP_ACTION),
            ContextCompat.RECEIVER_EXPORTED // adb's shell sends it; debug builds only
        )
    }

    private var micClipFile: File? = null

    private fun saveMicClip() {
        val recorder = micClips ?: return
        val file = micClipFile ?: return
        Thread({
            runCatching { recorder.writeWav(file) }
                .onSuccess { Log.i(SPEECH_LOG_TAG, "saved ${file.length()} bytes to ${file.path}") }
                .onFailure { Log.w(SPEECH_LOG_TAG, "couldn't save the mic clip: ${it.message}") }
        }, "RiderLink-MicClip").start()
    }

    /** Hands the speech detector its learned voice judge (Silero), once it has loaded. */
    fun useSpeechModel(model: SpeechModel) {
        engine.speech.model = model
    }

    /** This phone's speech detector, for the diagnostics drawer. */
    val micReading: SpeechReading
        get() = engine.speech.reading()

    /** Hot path from the Ride: one incoming voice frame. */
    fun onVoice(link: PeerLink, codecId: Byte, sequence: Long, senderTimeMs: Long, bytes: ByteArray, offset: Int, length: Int) {
        recording.recorder.onPacket(link.riderId, sequence, length, senderTimeMs)
        engine.onIncomingAudio(link, codecId, sequence, senderTimeMs, bytes, offset, length)
    }

    // --- Talk controls ---------------------------------------------------------------------

    fun setTalkMode(mode: TalkMode) = talk.setTalkMode(mode)

    fun toggleMute() {
        val muted = talk.toggleMute()
        if (pipelineStarted) engine.playChime(if (muted) ChimeType.MUTED else ChimeType.UNMUTED)
    }

    fun setPttPressed(pressed: Boolean) {
        val was = talk.state.value.isPttTransmitting
        talk.setPttPressed(pressed)
        if (pipelineStarted && was != pressed) {
            engine.playChime(if (pressed) ChimeType.PTT_DOWN else ChimeType.PTT_UP)
        }
    }

    fun togglePtt() {
        val active = talk.togglePtt()
        if (pipelineStarted) engine.playChime(if (active) ChimeType.PTT_DOWN else ChimeType.PTT_UP)
    }

    fun setMicSensitivity(sensitivity: MicSensitivity) {
        talk.setMicSensitivity(sensitivity)
        // Remembered per ride kind: a Two-way ride has its own (see RiderProfile).
        if (ride.state.value.kind == RideKind.TWO_WAY) profile.micSensitivityTwoWay = sensitivity else profile.micSensitivity = sensitivity
        engine.setMicSensitivity(sensitivity)
    }

    /** The ride kind the pipeline is tuned for (ADR 0006); null until a ride's pipeline starts. */
    private var tunedFor: RideKind? = null

    /**
     * Tunes the pipeline for the ride's kind: once on the Host (it chose), and on a Peer when the
     * Host's answer lands, a few ms after the link and before any speech.
     */
    private fun tuneFor(kind: RideKind) {
        if (tunedFor == kind) return
        tunedFor = kind
        engine.setTwoWay(kind == RideKind.TWO_WAY)
        val sensitivity = if (kind == RideKind.TWO_WAY) profile.micSensitivityTwoWay else profile.micSensitivity
        talk.setMicSensitivity(sensitivity)
        engine.setMicSensitivity(sensitivity)
    }

    fun handleHardwareKeyDown(keyCode: Int, repeatCount: Int): Boolean = buttons.onKeyDown(keyCode, repeatCount)

    fun handleHardwareKeyUp(keyCode: Int): Boolean = buttons.onKeyUp(keyCode)

    // --- Reacting to the Ride --------------------------------------------------------------

    private fun onRideState(state: RideState) {
        if (state.isIdle || state.phase == RidePhase.Ending) {
            music.stopForRideEnd() // the group is gone: free the decoder, keep the queue for the next ride
            if (state.isIdle && state.lastOutcome == RideOutcome.EndedByHost && pipelineStarted && deferredStop == null) {
                // The rider may have the phone in a pocket: say the ride is over in-ear, and stop the
                // pipeline only after the chime has played (stopping clears queued chimes).
                engine.remoteAudioMuted = true
                engine.playChime(ChimeType.LINK_LOST)
                deferredStop = scope.launch {
                    delay(GOODBYE_CHIME_MS)
                    deferredStop = null
                    stopPipeline()
                }
            } else if (deferredStop == null) {
                stopPipeline()
            }
            linkChimePolicy.reset()
            wasLinked = false
            wasPeerOnCall = false
            // Reset on Ending too: a ride that replaces another (tab switch, join while hosting)
            // goes Ending -> next ride without passing Idle, and must not inherit mute or call state.
            if (talk.state.value.isLocalCallPaused) ride.setOnCall(false)
            talk.reset()
            return
        }
        deferredStop?.let {
            it.cancel()
            deferredStop = null
            stopPipeline() // start the next ride from a clean pipeline
        }

        val linked = state.anyLinked
        if (linked && !wasLinked) {
            startPipeline(state.role, state.kind)
            engine.remoteAudioMuted = false
            linkChimePolicy.onLinkChanged(true)
        } else if (!linked && wasLinked && pipelineStarted) {
            // Every link is reconnecting, said goodbye, or the network went away.
            engine.remoteAudioMuted = true
            linkChimePolicy.onLinkChanged(false)
        }
        wasLinked = linked
        if (pipelineStarted) tuneFor(state.kind)

        val peerOnCall = state.anyOnCall
        if (peerOnCall != wasPeerOnCall) {
            wasPeerOnCall = peerOnCall
            talk.setPeerOnCall(peerOnCall)
            if (pipelineStarted) engine.playChime(if (peerOnCall) ChimeType.PEER_ON_CALL else ChimeType.RECONNECTED)
        }
    }

    private fun startPipeline(role: RideRole?, kind: RideKind) {
        if (pipelineStarted) return
        pipelineStarted = true
        tuneFor(kind)
        // The Host mixes per rider (mix-minus); a Peer plays the Host's one stream.
        engine.groupMixing = if (role == RideRole.HOST) hostMixing else null
        engine.musicSource = if (role == RideRole.HOST) music else null
        if (role == RideRole.HOST) startSpeakingReporter()
        headset.start()
        engine.start()
        recording.onPipelineStarted(role)
        callHandler.start()
        buttons.start()
    }

    private fun stopPipeline() {
        if (!pipelineStarted) return
        pipelineStarted = false
        tunedFor = null
        saveMicClip() // debug builds: keep the ride's last minute of mic audio for analysis
        speakingReporter?.cancel()
        speakingReporter = null
        buttons.stop()
        callHandler.stop()
        engine.stop()
        headset.stop()
        recording.onPipelineStopped()
    }

    /** A ride-log marker ("something was wrong here"), with a chime in-ear when it was written. */
    fun markRide(source: String) {
        if (recording.mark(source) && pipelineStarted) engine.playChime(ChimeType.MARKER)
    }

    private fun startSpeakingReporter() {
        speakingReporter?.cancel()
        speakingReporter = scope.launch {
            var last: Pair<Boolean, Set<Any>>? = null
            while (true) {
                val now = engine.groupSpeaking()
                if (now != last) {
                    last = now
                    @Suppress("UNCHECKED_CAST")
                    ride.reportSpeaking(now.first, now.second as Set<PeerLink>)
                }
                delay(SPEAKING_REPORT_MS)
            }
        }
    }

    private fun onLocalCallChanged(callActive: Boolean) {
        if (!pipelineStarted) return
        if (callActive) {
            talk.setLocalCallPaused(true)
            engine.setPausedForCall(true)
            headset.suspendForCellularCall()
        } else {
            headset.resumeAfterCellularCall()
            engine.setPausedForCall(false)
            talk.setLocalCallPaused(false)
        }
        ride.setOnCall(callActive)
    }

    private companion object {
        /** LINK_LOST is 250 ms; the rest covers AudioTrack buffering. */
        const val GOODBYE_CHIME_MS = 700L

        const val SPEAKING_REPORT_MS = 250L

        /** `adb logcat -s RiderLink-Speech` shows the speech detector every half second (debug builds). */
        const val SPEECH_LOG_TAG = "RiderLink-Speech"
        const val NET_LOG_TAG = "RiderLink-Net" // [DEBUG-net]

        const val SAVE_MIC_CLIP_ACTION = "com.riderlink.intercom.debug.SAVE_MIC_CLIP"
    }
}
