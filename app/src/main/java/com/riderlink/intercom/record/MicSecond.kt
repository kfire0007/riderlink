package com.riderlink.intercom.record

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

/**
 * One second of the raw mic, summed up for the ride log (writer thread): peak and average level,
 * clipped samples, pure-silence frames, and how much of the loud frames' energy lies above 4 kHz.
 * That last number is what tells wideband from **Telephone band**: on a narrow call link it is
 * close to nothing. "Loud" = within 20 dB of the second's loudest frame, as in `quality.py --loud=auto`.
 */
class MicSecond(private val frameSamples: Int = 320, private val sampleRate: Int = 16_000) {
    private val frames = ArrayList<ShortArray>(64)
    private val pool = ArrayDeque<ShortArray>()
    private var pending = ShortArray(frameSamples)
    private var pendingLen = 0

    /** Feeds samples; whole frames are kept until [summary]. */
    fun add(pcm: ShortArray, count: Int, from: Int = 0) {
        var off = from
        val end = from + count
        while (off < end) {
            val n = minOf(frameSamples - pendingLen, end - off)
            System.arraycopy(pcm, off, pending, pendingLen, n)
            pendingLen += n; off += n
            if (pendingLen == frameSamples) {
                frames.add(pending)
                pending = pool.removeFirstOrNull() ?: ShortArray(frameSamples)
                pendingLen = 0
            }
        }
    }

    val frameCount: Int get() = frames.size

    /** The summary of the frames so far, as `key=value` fields; then starts a new second. */
    fun summary(): String {
        if (frames.isEmpty()) return "mic frames=0"
        val levels = DoubleArray(frames.size)
        var peak = 0
        var clipped = 0
        var zeroFrames = 0
        var energy = 0.0
        for ((i, f) in frames.withIndex()) {
            var e = 0.0
            for (s in f) {
                val a = kotlin.math.abs(s.toInt())
                if (a > peak) peak = a
                if (a >= CLIP) clipped++
                e += s.toDouble() * s
            }
            energy += e
            levels[i] = db(e / f.size)
            if (levels[i] < -100) zeroFrames++
        }
        val loudest = levels.max()
        var high = 0.0
        var all = 0.0
        var loudFrames = 0
        for ((i, f) in frames.withIndex()) {
            if (levels[i] < loudest - 20 || levels[i] < -70) continue
            loudFrames++
            val (h, a) = highShare(f)
            high += h; all += a
        }
        val rms = db(energy / (frames.size * frameSamples))
        val out = "mic frames=%d peak=%.1f rms=%.1f clipped=%d silent=%d loud=%d hf4k=%s".format(
            frames.size, db(peak.toDouble() * peak), rms, clipped, zeroFrames, loudFrames,
            if (all > 0) "%.4f".format(high / all) else "-"
        )
        frames.forEach { pool.addLast(it) }
        frames.clear()
        return out
    }

    // A plain DFT over the frame (Hann window), 4-8 kHz energy against all energy. 320 x 161 bins at
    // 50 frames a second is a few milliseconds of the writer thread's time.
    private val cosT = Array(frameSamples / 2 + 1) { k -> DoubleArray(frameSamples) { n -> cos(2 * PI * k * n / frameSamples) } }
    private val sinT = Array(frameSamples / 2 + 1) { k -> DoubleArray(frameSamples) { n -> sin(2 * PI * k * n / frameSamples) } }
    private val window = DoubleArray(frameSamples) { n -> 0.5 - 0.5 * cos(2 * PI * n / (frameSamples - 1)) }
    private val x = DoubleArray(frameSamples)

    private fun highShare(f: ShortArray): Pair<Double, Double> {
        for (n in 0 until frameSamples) x[n] = f[n] * window[n]
        val binHz = sampleRate.toDouble() / frameSamples
        var high = 0.0
        var all = 0.0
        for (k in 1..frameSamples / 2) {
            var re = 0.0
            var im = 0.0
            val c = cosT[k]; val s = sinT[k]
            for (n in 0 until frameSamples) { re += x[n] * c[n]; im -= x[n] * s[n] }
            val p = re * re + im * im
            all += p
            if (k * binHz >= 4000) high += p
        }
        return high to all
    }

    private fun db(meanSquare: Double): Double = 10 * log10(meanSquare / (32768.0 * 32768.0) + 1e-12)

    private companion object {
        const val CLIP = 32_000
    }
}
