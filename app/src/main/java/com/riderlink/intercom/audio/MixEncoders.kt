package com.riderlink.intercom.audio

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The Host's Opus encoding for a Group ride (spec 8.2, tickets 09 and 14; ADR 0005):
 *
 * - **One stream encoder per rider for the whole Ride.** Every rider's mix-minus is its own Opus
 *   stream, end to end; nothing is shared between riders or per music level, because switching a
 *   rider between encoders clicks. A rider's encoder is made when the rider first appears.
 * - **Encoding happens off the playback thread.** The playback thread only mixes, then [submit]s
 *   each rider's frame. [workers] threads encode and send in parallel; each rider is pinned to one
 *   worker, so its frames stay in order. That adds at most one frame of delay.
 * - **When the Host can't keep up,** a rider's frame that isn't encoded by the time the next one
 *   comes is dropped for that rider (their concealment covers it) and counted. [struggling] says
 *   whether that kept happening over the last few seconds.
 *
 * Threads: [ensure], [submit], [tick] from the playback thread; encoding and [send] on the workers.
 *
 * **Inline (`workers = 0`), for a Two-way ride:** with one other rider an encode is about 0.1 ms, so
 * [submit] encodes and sends right there on the playback thread, saving the worker's frame of delay.
 * Still one encoder for that rider for the whole Ride.
 */
class MixEncoders(
    private val workers: Int = DEFAULT_WORKERS,
    private val newEncoder: () -> OpusCodec = { OpusCodec() },
    /** Called on a worker thread with one encoded packet for [rider]; [bytes] is reused afterwards. */
    private val send: (rider: Any, bytes: ByteArray, length: Int) -> Unit
) {
    private class Slot(val rider: Any, val worker: Int, frameSamples: Int) {
        val pcm = ShortArray(frameSamples)
        val full = AtomicBoolean(false)
        @Volatile var removed = false
        var encoder: OpusCodec? = null // worker thread only
        var appliedBitrate = -1 // worker thread only
    }

    private val slots = ConcurrentHashMap<Any, Slot>()
    private val inline = workers == 0
    private val inlineOut = if (workers == 0) ByteArray(OpusCodec.MAX_PACKET_BYTES) else ByteArray(0)
    private val wake = Array(workers) { Semaphore(0) }
    private val running = AtomicBoolean(true)
    @Volatile private var bitrate = OpusCodec.DEFAULT_BITRATE_BPS
    private var nextWorker = 0

    private val skipsTotal = AtomicLong(0)
    private val encodedTotal = AtomicLong(0)
    // Skips per one-second bucket over the last [STRUGGLE_WINDOW_S] seconds (playback thread).
    private val skipBuckets = LongArray(STRUGGLE_WINDOW_S)
    private var ticks = 0L
    private var lastSkipsSeen = 0L

    /** True when frames had to be skipped in most of the last few seconds: a faster phone should host. */
    @Volatile var struggling: Boolean = false
        private set

    /** Per worker: slots of riders who left, whose encoder that worker still has to free. */
    private val removedSlots = Array(workers) { java.util.concurrent.ConcurrentLinkedQueue<Slot>() }

    private val threads = List(workers) { w ->
        Thread({ workLoop(w) }, "RiderLink-MixEnc-$w").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    /** Makes sure every rider in [riders] has a slot (and soon an encoder), and drops the others. */
    fun ensure(riders: Collection<Any>) {
        for (r in riders) {
            if (!slots.containsKey(r)) {
                val slot = Slot(r, if (inline) 0 else nextWorker++ % workers, AudioConfig.SAMPLES_PER_FRAME)
                slots[r] = slot
                if (inline) slot.encoder = newEncoder() else wake[slot.worker].release() // made now, not on the first word
            }
        }
        if (slots.size > riders.size || !riders.containsAll(slots.keys)) {
            val keep = riders.toSet()
            val it = slots.values.iterator()
            while (it.hasNext()) {
                val slot = it.next()
                if (slot.rider !in keep) {
                    slot.removed = true
                    it.remove()
                    if (inline) {
                        slot.encoder?.close()
                        slot.encoder = null
                    } else {
                        removedSlots[slot.worker].add(slot)
                        wake[slot.worker].release() // its worker frees the encoder
                    }
                }
            }
        }
    }

    /** Hands one frame of [rider]'s mix to its worker. [pcm] may be reused as soon as this returns. */
    fun submit(rider: Any, pcm: ShortArray) {
        val slot = slots[rider] ?: return
        if (inline) {
            encodeAndSend(slot, pcm, inlineOut)
            return
        }
        if (slot.full.get()) {
            // The last frame wasn't encoded yet: it's dropped for this rider, the newer one goes.
            skipsTotal.incrementAndGet()
        }
        synchronized(slot) {
            System.arraycopy(pcm, 0, slot.pcm, 0, minOf(pcm.size, slot.pcm.size))
            slot.full.set(true)
        }
        wake[slot.worker].release()
    }

    /** Music needs more bits than voice: every encoder switches before its next frame. */
    fun setBitrate(bps: Int) { bitrate = bps }

    /** Once per mix tick (playback thread): keeps the struggling verdict up to date. */
    fun tick() {
        ticks++
        if (ticks % TICKS_PER_SECOND != 0L) return
        val total = skipsTotal.get()
        val bucket = ((ticks / TICKS_PER_SECOND) % STRUGGLE_WINDOW_S).toInt()
        skipBuckets[bucket] = total - lastSkipsSeen
        lastSkipsSeen = total
        struggling = skipBuckets.count { it >= SKIPS_PER_SECOND_STRUGGLING } >= STRUGGLE_SECONDS
    }

    /** For the ride log. */
    fun summary(): String = "encoders=${slots.size} workers=$workers encoded=${encodedTotal.get()} skipped=${skipsTotal.get()} struggling=$struggling"

    val skipped: Long get() = skipsTotal.get()
    val encoded: Long get() = encodedTotal.get()

    /** Stops the workers and frees every encoder. */
    fun close() {
        if (!running.compareAndSet(true, false)) return
        if (inline) {
            slots.values.forEach { it.removed = true; it.encoder?.close(); it.encoder = null }
            slots.clear()
            return
        }
        slots.values.forEach { it.removed = true; removedSlots[it.worker].add(it) }
        slots.clear()
        wake.forEach { it.release() }
        threads.forEach { runCatching { it.join(500) } }
    }

    private fun encodeAndSend(slot: Slot, frame: ShortArray, out: ByteArray, encoder: OpusCodec? = null) {
        val enc = encoder ?: slot.encoder ?: newEncoder().also { slot.encoder = it }
        val bps = bitrate
        if (bps != slot.appliedBitrate) { enc.setBitrate(bps); slot.appliedBitrate = bps }
        val len = enc.encode(frame, AudioConfig.SAMPLES_PER_FRAME, out, 0)
        if (len > 0) {
            encodedTotal.incrementAndGet()
            runCatching { send(slot.rider, out, len) }
        }
    }

    private fun workLoop(w: Int) {
        val out = ByteArray(OpusCodec.MAX_PACKET_BYTES)
        val frame = ShortArray(AudioConfig.SAMPLES_PER_FRAME)
        while (true) {
            try {
                wake[w].acquire()
                wake[w].drainPermits()
            } catch (_: InterruptedException) {
                return
            }
            // Free the encoders of riders who left (this worker made them, so it frees them).
            while (true) {
                val gone = removedSlots[w].poll() ?: break
                gone.encoder?.close()
                gone.encoder = null
            }
            if (!running.get()) return
            for (slot in slots.values) {
                if (slot.worker != w || slot.removed) continue
                val enc = slot.encoder ?: newEncoder().also { slot.encoder = it }
                if (!slot.full.get()) continue
                synchronized(slot) {
                    System.arraycopy(slot.pcm, 0, frame, 0, frame.size)
                    slot.full.set(false)
                }
                encodeAndSend(slot, frame, out, enc)
            }
        }
    }

    companion object {
        /** Two workers: an encode is about 0.1 ms with libopus, so two cores cover any group. */
        const val DEFAULT_WORKERS = 2
        private const val TICKS_PER_SECOND = 50L
        private const val STRUGGLE_WINDOW_S = 5
        /** Struggling: at least this many skipped frames a second, in at least [STRUGGLE_SECONDS] of the last 5 s. */
        private const val SKIPS_PER_SECOND_STRUGGLING = 3L
        private const val STRUGGLE_SECONDS = 3
    }
}
