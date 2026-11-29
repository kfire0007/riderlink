package com.riderlink.intercom.audio

import com.riderlink.intercom.music.MusicDucker
import com.riderlink.intercom.music.MusicLevel
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.exp

/**
 * The Host's mix-minus for a group ride (docs/adr/0002). Each rider [K] gets its own jitter buffer.
 * Every 20 ms [tick] pops one frame from each, adds the Host's own mic, and produces:
 *  - what the Host hears: every rider, not itself;
 *  - for each rider, that rider's mix-minus: the Host's mic plus every other rider.
 * A rider whose mix-minus is silence gets no frame, so idle groups send nothing.
 * Riders who aren't talking all get the same mix; [tick] flags it as shared so a caller can
 * encode it once for all of them. A rider the Host muted is heard by nobody, but still hears the
 * group. [recentTalkers] says who spoke lately, for the roster's speaking badges.
 *
 * Group music (docs/adr/0003): when a [MusicInput] is given, its frame is ducked while anyone
 * speaks (except a phone playing through its speaker, docs/adr/0004) and added to each rider's
 * mix at that rider's [MusicLevel]. Riders who aren't talking share
 * one mix per level, so a caller encodes at most one mix per level plus one per talker.
 *
 * Threads: [onIncoming] from link receive threads, [submitHostMic] from the capture thread, and
 * [tick] / [reset] from the playback thread. [tick] allocates only when a new rider appears.
 */
class GroupAudioMixer<K : Any>(
    private val frameSamples: Int = AudioConfig.SAMPLES_PER_FRAME,
    private val newBuffer: () -> JitterBuffer = { JitterBuffer(frameSamples = frameSamples) }
) {
    private val buffers = ConcurrentHashMap<K, JitterBuffer>()

    private val micLock = Any()
    private val pendingMic = ShortArray(frameSamples)
    private var pendingMicFresh = false
    private var pendingMicDucks = true

    // Playback-thread scratch.
    private val mic = ShortArray(frameSamples)
    private val total = IntArray(frameSamples)
    private val everyRider = IntArray(frameSamples)
    private val out = ShortArray(frameSamples)
    private val frames = HashMap<K, ShortArray>()
    private val talking = HashMap<K, Boolean>()
    private val musicScaled = IntArray(frameSamples)
    private val ducker = MusicDucker()

    // Who spoke when, in ticks; read from other threads by [recentTalkers].
    @Volatile
    private var tickCount = 0L
    private val lastTalkTick = ConcurrentHashMap<K, Long>()
    @Volatile
    private var hostLastTalkTick = Long.MIN_VALUE / 2

    // [DEBUG-net] Host mic frames replaced before a tick took them, and 1-3 tick holes inside speech.
    @Volatile var debugMicOverwritten = 0L
        private set
    @Volatile var debugMicMissed = 0L
        private set
    private var debugTicksSinceMic = Int.MAX_VALUE

    /** [DEBUG-net] The per-rider jitter buffers, for the health log. */
    fun debugBuffers(): Map<K, JitterBuffer> = buffers

    /** One packet from rider [key], decoded when its turn comes (spec section 4). */
    fun onIncoming(key: K, sequence: Long, senderTimeMs: Long, codecId: Byte, bytes: ByteArray, offset: Int, length: Int) {
        buffers.computeIfAbsent(key) { newBuffer() }.push(sequence, senderTimeMs, codecId, bytes, offset, length)
    }

    /** A decoded PCM frame from rider [key] (tests). */
    fun onIncoming(key: K, sequence: Long, pcm: ShortArray, sampleCount: Int) {
        buffers.computeIfAbsent(key) { newBuffer() }.pushPcm(sequence, pcm, sampleCount)
    }

    /**
     * The Host's latest mic frame, or null when the Host isn't speaking (muted, not speech, or PTT
     * up). [ducksMusic] is false while the Host plays through its speaker (docs/adr/0004).
     */
    fun submitHostMic(pcm: ShortArray?, sampleCount: Int = frameSamples, ducksMusic: Boolean = true) {
        synchronized(micLock) {
            if (pcm == null) {
                pendingMicFresh = false
            } else {
                if (pendingMicFresh) debugMicOverwritten++ // [DEBUG-net]
                System.arraycopy(pcm, 0, pendingMic, 0, minOf(sampleCount, frameSamples))
                pendingMicFresh = true
                pendingMicDucks = ducksMusic
            }
        }
    }

    fun reset() {
        buffers.values.forEach { it.reset() }
        synchronized(micLock) { pendingMicFresh = false }
    }

    /**
     * Mixes one 20 ms frame for [riders]. Writes what the Host hears into [hostOut] and calls [send]
     * once per rider whose mix-minus has audio. Returns true if [hostOut] has audio.
     * The array passed to [send] is reused: copy or encode it before returning. `shared` is true
     * when it's the plain group mix (the rider isn't talking), identical for every such rider
     * in this tick.
     */
    fun tick(
        riders: List<K>,
        hostOut: ShortArray,
        isMuted: (K) -> Boolean = { false },
        music: MusicInput<K>? = null,
        ducksMusic: (K) -> Boolean = { true },
        send: (rider: K, pcm: ShortArray, shareKey: Int) -> Unit
    ): Boolean {
        dropRidersNotIn(riders)
        val tickNow = ++tickCount

        var micDucks = false
        val micTalking = synchronized(micLock) {
            if (pendingMicFresh) {
                System.arraycopy(pendingMic, 0, mic, 0, frameSamples)
                pendingMicFresh = false
                micDucks = pendingMicDucks
                true
            } else {
                false
            }
        }

        if (micTalking) hostLastTalkTick = tickNow
        // [DEBUG-net]
        if (micTalking) {
            if (debugTicksSinceMic in 1..3) debugMicMissed += debugTicksSinceMic
            debugTicksSinceMic = 0
        } else if (debugTicksSinceMic != Int.MAX_VALUE) {
            debugTicksSinceMic++
        }
        for (i in 0 until frameSamples) {
            total[i] = if (micTalking) mic[i].toInt() else 0
            everyRider[i] = 0
        }

        var ridersTalking = 0
        var duckingVoices = if (micTalking && micDucks) 1 else 0
        for (rider in riders) {
            val frame = frames.getOrPut(rider) { ShortArray(frameSamples) }
            val buffer = buffers[rider]
            val popped = buffer?.pop(frame) ?: false
            // A packet-loss fade is still mixed so a dropout sounds smooth, but only a real frame
            // means the rider is speaking: it alone moves the badge and the ducking.
            val live = popped && buffer?.lastPopWasLive == true
            if (live) lastTalkTick[rider] = tickNow
            // A muted rider is still drained (and shown as speaking) but heard by nobody.
            val isTalking = popped && !isMuted(rider)
            talking[rider] = isTalking
            if (!isTalking) continue
            ridersTalking++
            if (live && ducksMusic(rider)) duckingVoices++
            for (i in 0 until frameSamples) {
                total[i] += frame[i]
                everyRider[i] += frame[i]
            }
        }

        val voices = ridersTalking + if (micTalking) 1 else 0
        // The ducker follows the voices every tick, music or not, so a gap in the music (between
        // songs, a decoder hiccup) never brings it back at full volume over someone talking.
        // A phone playing through its speaker hears the music in its own mic: it doesn't duck.
        val duckFrom = ducker.gain
        val duckTo = ducker.next(voiceActive = duckingVoices > 0)
        if (music != null) {
            // Ramp sample by sample from the last tick's gain, so ducking never clicks at frame edges.
            val step = (duckTo - duckFrom) / frameSamples
            for (i in 0 until frameSamples) {
                val duck = (duckFrom + step * (i + 1)) * MUSIC_BASE_GAIN
                musicScaled[i] = (music.frame[i] * duck).toInt()
            }
        } else {
            musicScaled.fill(0)
        }

        val hostMusicGain = if (music != null) music.hostLevel.gain else 0f
        for (i in 0 until frameSamples) hostOut[i] = limit(everyRider[i] + (musicScaled[i] * hostMusicGain).toInt())

        for (rider in riders) {
            val own = talking[rider] == true
            val level = music?.levelOf?.invoke(rider) ?: MusicLevel.OFF
            val hearsMusic = music != null && level != MusicLevel.OFF
            if (voices - (if (own) 1 else 0) == 0 && !hearsMusic) continue
            val frame = frames.getValue(rider)
            val musicGain = if (hearsMusic) level.gain else 0f
            for (i in 0 until frameSamples) {
                val voice = if (own) total[i] - frame[i] else total[i]
                out[i] = limit(voice + (musicScaled[i] * musicGain).toInt())
            }
            send(rider, out, if (own) OWN_MIX else if (music != null) level.ordinal else 0)
        }
        return ridersTalking > 0 || (music != null && music.hostLevel != MusicLevel.OFF)
    }

    /** Any thread: whether the Host and which riders spoke in the last [withinTicks] ticks. */
    fun recentTalkers(withinTicks: Int = SPEAKING_HOLD_TICKS): Pair<Boolean, Set<K>> {
        val now = tickCount
        val riders = lastTalkTick.filterValues { now - it < withinTicks }.keys
        return (now - hostLastTalkTick < withinTicks) to riders
    }

    private fun dropRidersNotIn(riders: List<K>) {
        if (buffers.size <= riders.size && riders.containsAll(buffers.keys)) return
        buffers.keys.retainAll(riders.toSet())
        lastTalkTick.keys.retainAll(riders.toSet())
        frames.keys.retainAll(riders.toSet())
        talking.keys.retainAll(riders.toSet())
    }

    /**
     * Group music for [tick]: a 16 kHz mono frame and who hears it how loud. Made once and refilled
     * every tick (the audio path allocates nothing per frame).
     */
    class MusicInput<K>(
        val frame: ShortArray,
        @Volatile var hostLevel: MusicLevel,
        val levelOf: (K) -> MusicLevel
    )

    companion object {
        /** [tick]'s shareKey for a talker's own mix-minus; any other key is shared by every rider with it. */
        const val OWN_MIX = -1

        /** Songs are mastered loud; keep music under the voices even at FULL (then ducked further). */
        const val MUSIC_BASE_GAIN = 0.35f

        /** A rider counts as speaking for this long after their last frame (15 x 20 ms = 300 ms). */
        const val SPEAKING_HOLD_TICKS = 15

        /** Sums above this are compressed smoothly instead of clipping hard (several riders at once). */
        const val LIMITER_KNEE = 24_000
        private const val HEADROOM = Short.MAX_VALUE - LIMITER_KNEE

        fun limit(sum: Int): Short {
            val magnitude = abs(sum)
            if (magnitude <= LIMITER_KNEE) return sum.toShort()
            val over = (magnitude - LIMITER_KNEE).toDouble()
            val squeezed = LIMITER_KNEE + HEADROOM * (1.0 - exp(-over / HEADROOM))
            val value = squeezed.toInt().coerceAtMost(Short.MAX_VALUE.toInt())
            return (if (sum < 0) -value else value).toShort()
        }
    }
}
