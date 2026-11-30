package com.riderlink.intercom.record

import java.util.concurrent.atomic.AtomicLong

/**
 * A fixed ring of 16-bit samples for one producer (an audio thread) and one consumer (the
 * recorder's writer thread). [write] never blocks or allocates: when the writer falls behind, the
 * newest audio is dropped and counted, so an audio thread is never held up by the disk.
 */
class PcmRing(capacity: Int) {
    private val buf = ShortArray(capacity)
    private val written = AtomicLong(0) // total samples ever written (producer)
    private val read = AtomicLong(0) // total samples ever read (consumer)

    /** Samples dropped because the ring was full. */
    val dropped = AtomicLong(0)

    /** Producer: appends [count] samples of [pcm]; drops them all if they don't fit. */
    fun write(pcm: ShortArray, count: Int = pcm.size) {
        val w = written.get()
        if (w - read.get() + count > buf.size) {
            dropped.addAndGet(count.toLong())
            return
        }
        for (i in 0 until count) buf[((w + i) % buf.size).toInt()] = pcm[i]
        written.set(w + count)
    }

    /** Consumer: copies up to [out].size samples into [out]; returns how many. */
    fun read(out: ShortArray): Int {
        val r = read.get()
        val n = minOf((written.get() - r).toInt(), out.size)
        for (i in 0 until n) out[i] = buf[((r + i) % buf.size).toInt()]
        read.set(r + n)
        return n
    }
}
