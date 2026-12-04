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
 * Riders who aren't talking all get the same mix, and [tick] still flags it as shared, but the
 * engine now encodes every rider's mix with that rider's own encoder (ADR 0005). A rider the Host muted is heard by nobody, but still hears the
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

    // The Host's own mic (spec 8.1, ticket 10): a plain queue of up to [MIC_QUEUE_FRAMES] frames, so a
    // mic that hands frames over in pairs (2 every 40 ms) loses none. Each frame keeps its own
    // "ducks music" flag. Full: the oldest is dropped. Only [reset] empties it.
    private val micLock = Any()
    private val micQueue = Array(MIC_QUEUE_FRAMES) { ShortArray(frameSamples) }
    private val micQueueDucks = BooleanArray(MIC_QUEUE_FRAMES)
    private var micHead = 0
    private var micCount = 0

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

    // [DEBUG-net] Host mic frames dropped because the queue was full, and 1-3 tick holes inside speech.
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
     * One frame of the Host's mic while it speaks, queued for the next tick; null when the Host isn't
     * speaking (muted, not speech, PTT up), which adds nothing and leaves queued frames to play, so
     * a talkspurt's last frames aren't lost. [ducksMusic] is false while the Host plays through its
     * speaker (docs/adr/0004).
     */
    fun submitHostMic(pcm: ShortArray?, sampleCount: Int = frameSamples, ducksMusic: Boolean = true) {
        if (pcm == null) return
        synchronized(micLock) {
            if (micCount == MIC_QUEUE_FRAMES) {
                micHead = (micHead + 1) % MIC_QUEUE_FRAMES // full: drop the oldest
                micCount--
                debugMicOverwritten++ // [DEBUG-net]
            }
            val slot = (micHead + micCount) % MIC_QUEUE_FRAMES
            val n = minOf(sampleCount, frameSamples)
            System.arraycopy(pcm, 0, micQueue[slot], 0, n)
            if (n < frameSamples) micQueue[slot].fill(0, n, frameSamples)
            micQueueDucks[slot] = ducksMusic
            micCount++
        }
    }

    fun reset() {
        buffers.values.forEach { it.reset() }
        synchronized(micLock) { micHead = 0; micCount = 0 }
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
            if (micCount > 0) {
                System.arraycopy(micQueue[micHead], 0, mic, 0, frameSamples)
                micDucks = micQueueDucks[micHead]
                micHead = (micHead + 1) % MIC_QUEUE_FRAMES
                micCount--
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

        val hostMusicGain = if (music != null) music.hostVolume.coerceIn(0, 100) / 100f else 0f
        for (i in 0 until frameSamples) hostOut[i] = limit(everyRider[i] + (musicScaled[i] * hostMusicGain).toInt())

        for (rider in riders) {
            val own = talking[rider] == true
            val vol = music?.volumeOf?.invoke(rider)?.coerceIn(0, 100) ?: 0
            val hearsMusic = music != null && vol > 0
            if (voices - (if (own) 1 else 0) == 0 && !hearsMusic) continue
            val frame = frames.getValue(rider)
            val musicGain = if (hearsMusic) vol / 100f else 0f
            for (i in 0 until frameSamples) {
                val voice = if (own) total[i] - frame[i] else total[i]
                out[i] = limit(voice + (musicScaled[i] * musicGain).toInt())
            }
            send(rider, out, if (own) OWN_MIX else if (music != null) vol else 0)
        }
        return ridersTalking > 0 || (music != null && music.hostVolume > 0)
    }

    /** Any thread: whether the Host and which riders spoke in the last [withinTicks] ticks. */
    fun recentTalkers(withinTicks: Int = SPEAKING_HOLD_TICKS): Pair<Boolean, Set<K>> {
        val now = tickCount
        val riders = lastTalkTick.filterValues { now - it < withinTicks }.keys
        return (now - hostLastTalkTick < withinTicks) to riders
    }

    private fun dropRidersNotIn(riders: List<K>) {
        if (buffers.size <= riders.size && riders.containsAll(buffers.keys)) return
        val keep = riders.toSet()
        val it = buffers.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.key !in keep) {
                entry.value.reset()
                it.remove()
            }
        }
        lastTalkTick.keys.retainAll(keep)
        frames.keys.retainAll(keep)
        talking.keys.retainAll(keep)
    }

    /**
     * Group music for [tick]: a 16 kHz mono frame and who hears it how loud (0..100). Made once
     * and refilled every tick (the audio path allocates nothing per frame).
     */
    class MusicInput<K>(
        val frame: ShortArray,
        @Volatile var hostVolume: Int,
        val volumeOf: (K) -> Int
    ) {
        constructor(
            frame: ShortArray,
            hostLevel: MusicLevel,
            levelOf: (K) -> MusicLevel
        ) : this(
            frame = frame,
            hostVolume = (hostLevel.gain * 100f).toInt(),
            volumeOf = { (levelOf(it).gain * 100f).toInt() }
        )
    }

    companion object {
        /** [tick]'s shareKey for a talker's own mix-minus; any other key is shared by every rider with it. */
        const val OWN_MIX = -1

        /** The Host's mic queue: up to 4 frames (80 ms); in practice at most one extra frame of delay. */
        const val MIC_QUEUE_FRAMES = 4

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
