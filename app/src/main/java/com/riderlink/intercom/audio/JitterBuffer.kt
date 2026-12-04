package com.riderlink.intercom.audio

import com.riderlink.intercom.protocol.CodecId

/**
 * One sender's voice on its way to the speaker (spec section 4, ticket 09): it holds the **encoded
 * packets** and decodes once per play tick, strictly in order.
 *
 * Each [pop]:
 * 1. decode frame S;
 * 2. else, if S+1 is here, rebuild S from S+1's in-band FEC (Opus only);
 * 3. else, if later packets are here, S is lost: Opus concealment, move on;
 * 4. else S is probably late: conceal *without* moving on, so the late packet still plays (the delay
 *    grows by 20 ms), at most [MAX_CONCEAL_FRAMES] in a row; then silence, and the Talkspurt ends.
 *
 * A **Talkspurt** starts when the sender's timestamp jumps more than 60 ms past the last packet's
 * while the sequence number runs on, and the buffer then fills to its **target** before playing.
 * The target is the worst arrival delay over the last 10 s (arrival minus sender time, relative to
 * the smallest in that window) plus one frame, kept within [minFrames]..[maxFrames]. It rises at
 * once and falls when the window forgets a burst, but only takes effect at a Talkspurt start: no
 * frame is dropped or stretched inside speech, except backlog beyond [maxFrames].
 *
 * PCM packets (the Safari page over TCP) follow the same timing; a missing PCM frame is silence.
 * Packets without a sender time (Safari) get one made up from their arrival.
 *
 * Threads: [push] from a receive thread, [pop] and [reset] from the playback thread.
 */
class JitterBuffer(
    val frameSamples: Int = AudioConfig.SAMPLES_PER_FRAME,
    private val minFrames: Int = MIN_FRAMES,
    private val maxFrames: Int = MAX_FRAMES,
    private val maxBacklogFrames: Int = maxOf(maxFrames, MAX_BACKLOG_FRAMES),
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val newOpus: () -> OpusCodec = { OpusCodec() }
) {
    /** 20 ms for real frames; at least 1 ms for tests' tiny frames. */
    private val frameMs = maxOf(1L, frameSamples * 1000L / AudioConfig.SAMPLE_RATE_HZ)
    private val lock = Any()

    // Packet slots, indexed by sequence modulo capacity.
    private val cap = CAPACITY
    private val slotBytes = Array(cap) { ByteArray(MAX_PACKET_BYTES) }
    private val slotLen = IntArray(cap)
    private val slotSeq = LongArray(cap) { -1L }
    private val slotTs = LongArray(cap)
    private val slotArrival = LongArray(cap)
    private val slotCodec = ByteArray(cap)
    private var count = 0
    private var highestSeq = -1L

    private var playing = false
    private var nextPlaySeq = -1L
    private var lastPlayedTs = Long.MIN_VALUE
    private var concealRun = 0
    private var pendingConceals = 0

    // Sender time unwrapping (uint32 on the wire) and made-up times for packets without one.
    private var lastRawTs = -1L
    private var wrapOffset = 0L
    private var lastArrival = Long.MIN_VALUE
    private var syntheticBase = 0L
    private var syntheticBaseSeq = 0L

    // Arrival-delay window for the target: (arrival, arrival - senderTime), the last 10 s.
    private val winAt = LongArray(WINDOW_ENTRIES)
    private val winDelay = LongArray(WINDOW_ENTRIES)
    private var winHead = 0
    private var winCount = 0

    private var opus: OpusCodec? = null
    private val scratch = ShortArray(frameSamples)

    /** Frames to fill before a Talkspurt plays (as last computed). */
    @Volatile var targetDelayFrames: Int = minFrames
        private set

    @Volatile var packetsReceived = 0L; private set
    @Volatile var packetsDroppedLate = 0L; private set
    @Volatile var packetsDroppedOverflow = 0L; private set
    @Volatile var framesDecoded = 0L; private set
    @Volatile var framesFecRecovered = 0L; private set
    /** Concealed frames followed by a later packet of the same Talkspurt (the quality gate's count). */
    @Volatile var framesConcealedInTalkspurt = 0L; private set
    /** Concealed frames at a Talkspurt's end, after which nothing came. */
    @Volatile var framesConcealedTail = 0L; private set
    @Volatile var talkspurts = 0L; private set

    /** Every concealed frame, for the old health log. */
    val packetsLostPlc: Long get() = framesConcealedInTalkspurt + framesConcealedTail

    val currentDepthFrames: Int get() = synchronized(lock) { count }

    /** Whether the last [pop] gave a real frame from the sender (decoded or FEC), not concealment. */
    var lastPopWasLive: Boolean = false
        private set

    /**
     * One packet from the sender: [senderTimeMs] is the header's uint32 timestamp, or a negative
     * number if the sender has none (made up from arrival).
     */
    fun push(sequence: Long, senderTimeMs: Long, codecId: Byte, bytes: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        val now = clockMs()
        synchronized(lock) {
            packetsReceived++
            // A sender that started over (a new link, a restarted phone) begins a new stream.
            if (nextPlaySeq >= 0 && sequence < nextPlaySeq - RESTART_GAP) resetLocked(keepCounters = true)
            if (nextPlaySeq >= 0 && sequence < nextPlaySeq) {
                packetsDroppedLate++
                return
            }
            val ts = senderTime(sequence, senderTimeMs, now)
            lastArrival = now
            addDelaySample(now, now - ts)
            val i = slot(sequence)
            if (slotSeq[i] == sequence) return // duplicate
            if (slotSeq[i] >= 0) count-- // an old packet in the way: overwritten
            val len = minOf(length, MAX_PACKET_BYTES)
            System.arraycopy(bytes, offset, slotBytes[i], 0, len)
            slotLen[i] = len
            slotSeq[i] = sequence
            slotTs[i] = ts
            slotArrival[i] = now
            slotCodec[i] = codecId
            count++
            if (sequence > highestSeq) highestSeq = sequence
            dropBacklogLocked()
        }
    }

    /** A decoded PCM frame (tests, and senders that only have PCM): sent as a PCM packet. */
    fun pushPcm(sequence: Long, samples: ShortArray, sampleCount: Int, senderTimeMs: Long = -1L) {
        val n = minOf(sampleCount, frameSamples)
        val b = ByteArray(n * 2)
        for (k in 0 until n) { b[2 * k] = samples[k].toByte(); b[2 * k + 1] = (samples[k].toInt() shr 8).toByte() }
        push(sequence, senderTimeMs, CodecId.PCM16_16K, b, 0, b.size)
    }

    /** Fills [out] with the next frame. Returns true if it holds audio (live or concealed). */
    fun pop(out: ShortArray): Boolean {
        synchronized(lock) {
            lastPopWasLive = false
            if (!playing && !tryStartLocked()) return silence(out)
            val s = nextPlaySeq
            val i = slot(s)
            if (slotSeq[i] == s) {
                // A jump in sender time means this packet starts a new Talkspurt: end this one first.
                if (lastPlayedTs != Long.MIN_VALUE && slotTs[i] - lastPlayedTs > frameMs + TALKSPURT_GAP_MS) {
                    endTalkspurtLocked()
                    if (!tryStartLocked()) return silence(out)
                    return pop(out)
                }
                decodeLocked(i, out, fec = false)
                lastPlayedTs = slotTs[i]
                clear(i)
                nextPlaySeq++
                framesDecoded++
                framesConcealedInTalkspurt += pendingConceals
                pendingConceals = 0
                concealRun = 0
                lastPopWasLive = true
                return true
            }
            if (laterBufferedLocked(s)) {
                // S is lost: rebuild it from S+1's FEC if we can, else conceal, and move on.
                val j = slot(s + 1)
                if (slotSeq[j] == s + 1 && slotCodec[j] == CodecId.OPUS) {
                    decodeLocked(j, out, fec = true)
                    framesFecRecovered++
                    lastPopWasLive = true
                } else {
                    concealLocked(out)
                    framesConcealedInTalkspurt++
                }
                if (lastPlayedTs != Long.MIN_VALUE) lastPlayedTs += frameMs
                framesConcealedInTalkspurt += pendingConceals
                pendingConceals = 0
                concealRun = 0
                nextPlaySeq++
                return true
            }
            // Nothing later: S is probably late. Conceal and hold, a few frames at most.
            if (concealRun < MAX_CONCEAL_FRAMES) {
                concealLocked(out)
                concealRun++
                pendingConceals++
                return true
            }
            endTalkspurtLocked()
            return silence(out)
        }
    }

    fun reset() = synchronized(lock) { resetLocked(keepCounters = false) }

    /** One line for the ride log and the health log. */
    fun summary(): String = synchronized(lock) {
        "target=$targetDelayFrames depth=$count rx=$packetsReceived dec=$framesDecoded fec=$framesFecRecovered " +
            "conceal=$framesConcealedInTalkspurt tail=$framesConcealedTail late=$packetsDroppedLate " +
            "over=$packetsDroppedOverflow spurts=$talkspurts"
    }

    // --- Inside the lock ------------------------------------------------------------------------

    private fun tryStartLocked(): Boolean {
        if (count == 0) return false
        val first = lowestBufferedLocked()
        val target = computeTargetLocked()
        val span = (highestSeq - first + 1).toInt()
        val waited = clockMs() - slotArrival[slot(first)]
        if (span < target && waited < target * frameMs) return false
        targetDelayFrames = target
        playing = true
        nextPlaySeq = first
        lastPlayedTs = Long.MIN_VALUE
        concealRun = 0
        pendingConceals = 0
        talkspurts++
        return true
    }

    private fun endTalkspurtLocked() {
        framesConcealedTail += pendingConceals
        pendingConceals = 0
        concealRun = 0
        playing = false
        lastPlayedTs = Long.MIN_VALUE
    }

    private fun dropBacklogLocked() {
        val floor = if (playing) nextPlaySeq else lowestBufferedLocked()
        if (highestSeq - floor + 1 <= maxBacklogFrames) return
        val keepFrom = highestSeq - maxBacklogFrames + 1
        for (k in 0 until cap) {
            if (slotSeq[k] in 0 until keepFrom) { clear(k); packetsDroppedOverflow++ }
        }
        if (playing && nextPlaySeq < keepFrom) {
            nextPlaySeq = keepFrom
            lastPlayedTs = Long.MIN_VALUE
        }
    }

    private fun computeTargetLocked(): Int {
        val now = clockMs()
        var lo = Long.MAX_VALUE
        var hi = Long.MIN_VALUE
        for (k in 0 until winCount) {
            val idx = (winHead - 1 - k + WINDOW_ENTRIES) % WINDOW_ENTRIES
            if (now - winAt[idx] > WINDOW_MS) break
            val d = winDelay[idx]
            if (d < lo) lo = d
            if (d > hi) hi = d
        }
        if (lo == Long.MAX_VALUE) return minFrames
        val spreadFrames = ((hi - lo + frameMs - 1) / frameMs).toInt()
        return (spreadFrames + 1).coerceIn(minFrames, maxFrames)
    }

    private fun addDelaySample(at: Long, delay: Long) {
        winAt[winHead] = at
        winDelay[winHead] = delay
        winHead = (winHead + 1) % WINDOW_ENTRIES
        if (winCount < WINDOW_ENTRIES) winCount++
    }

    private fun senderTime(sequence: Long, raw: Long, now: Long): Long {
        if (raw < 0) {
            // No sender clock: a long gap in arrival starts a new base; frames then run 20 ms apart.
            if (lastArrival == Long.MIN_VALUE || now - lastArrival > SYNTHETIC_GAP_MS) {
                syntheticBase = now
                syntheticBaseSeq = sequence
            }
            return syntheticBase + (sequence - syntheticBaseSeq) * frameMs
        }
        if (lastRawTs >= 0 && raw < lastRawTs - (1L shl 31)) wrapOffset += 1L shl 32
        lastRawTs = raw
        return raw + wrapOffset
    }

    private fun laterBufferedLocked(s: Long): Boolean = count > 0 && highestSeq > s

    private fun lowestBufferedLocked(): Long {
        var lo = Long.MAX_VALUE
        for (k in 0 until cap) if (slotSeq[k] >= 0 && slotSeq[k] < lo) lo = slotSeq[k]
        return if (lo == Long.MAX_VALUE) -1L else lo
    }

    private fun decodeLocked(i: Int, out: ShortArray, fec: Boolean) {
        if (slotCodec[i] == CodecId.OPUS) {
            val codec = opus ?: newOpus().also { opus = it }
            val n = if (fec) codec.decodeFec(slotBytes[i], 0, slotLen[i], scratch) else codec.decode(slotBytes[i], 0, slotLen[i], scratch)
            copyOut(scratch, n, out)
        } else if (fec) {
            out.fill(0, 0, minOf(out.size, frameSamples))
        } else {
            val n = minOf(slotLen[i] / 2, frameSamples, out.size)
            val b = slotBytes[i]
            for (k in 0 until n) out[k] = ((b[2 * k].toInt() and 0xFF) or (b[2 * k + 1].toInt() shl 8)).toShort()
            if (n < frameSamples) out.fill(0, n, minOf(out.size, frameSamples))
        }
    }

    private fun concealLocked(out: ShortArray) {
        val codec = opus
        if (codec != null && frameSamples == AudioConfig.SAMPLES_PER_FRAME) {
            copyOut(scratch, codec.conceal(scratch), out)
        } else {
            out.fill(0, 0, minOf(out.size, frameSamples)) // PCM: a missing frame is silence
        }
    }

    private fun copyOut(src: ShortArray, n: Int, out: ShortArray) {
        val m = minOf(n, out.size, frameSamples)
        System.arraycopy(src, 0, out, 0, m)
        if (m < frameSamples) out.fill(0, m, minOf(out.size, frameSamples))
    }

    private fun silence(out: ShortArray): Boolean {
        out.fill(0, 0, minOf(out.size, frameSamples))
        return false
    }

    private fun clear(i: Int) {
        if (slotSeq[i] >= 0) count--
        slotSeq[i] = -1L
    }

    private fun slot(seq: Long): Int = ((seq % cap) + cap).toInt() % cap

    private fun resetLocked(keepCounters: Boolean) {
        for (k in 0 until cap) slotSeq[k] = -1L
        count = 0
        highestSeq = -1L
        playing = false
        nextPlaySeq = -1L
        lastPlayedTs = Long.MIN_VALUE
        concealRun = 0
        pendingConceals = 0
        lastRawTs = -1L
        wrapOffset = 0L
        lastArrival = Long.MIN_VALUE
        winHead = 0
        winCount = 0
        targetDelayFrames = minFrames
        opus?.close()
        opus = null
        if (!keepCounters) {
            packetsReceived = 0; packetsDroppedLate = 0; packetsDroppedOverflow = 0; framesDecoded = 0
            framesFecRecovered = 0; framesConcealedInTalkspurt = 0; framesConcealedTail = 0; talkspurts = 0
        }
    }

    companion object {
        /** 40 ms: S+1 is there for FEC. */
        const val MIN_FRAMES = 2
        /** 180 ms playout target cap per buffer. */
        const val MAX_FRAMES = 9
        /** 500 ms backlog tolerance so 300-500 ms Wi-Fi bursts are buffered instead of dropped (under CAPACITY=32). */
        const val MAX_BACKLOG_FRAMES = 25
        /** Opus concealment frames in a row while waiting for a late packet. */
        const val MAX_CONCEAL_FRAMES = 5
        const val TALKSPURT_GAP_MS = 60L
        const val WINDOW_MS = 10_000L
        private const val WINDOW_ENTRIES = 512
        private const val CAPACITY = 32
        private const val MAX_PACKET_BYTES = 640
        private const val RESTART_GAP = 1_000L
        private const val SYNTHETIC_GAP_MS = 200L
    }
}
