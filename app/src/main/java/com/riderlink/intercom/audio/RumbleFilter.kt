package com.riderlink.intercom.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * A low-cut on the voice RiderLink sends: a second-order Butterworth high-pass at [CUTOFF_HZ].
 * At speed 25-44% of a helmet mic's energy sat below 300 Hz (second road test), mostly wind and
 * engine rumble that eats the codec's bits and masks words; speech keeps nearly everything that
 * makes it understandable. Runs after the speech detector (which has its own band filter, so
 * ADR 0004's numbers hold) and before the level stage. Capture thread only; no allocation.
 */
class RumbleFilter(sampleRate: Int = AudioConfig.SAMPLE_RATE_HZ, cutoffHz: Double = CUTOFF_HZ) {
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double
    private var z1 = 0.0
    private var z2 = 0.0

    init {
        // RBJ cookbook high-pass, Q = 1/sqrt(2) (Butterworth).
        val w0 = 2 * PI * cutoffHz / sampleRate
        val alpha = sin(w0) / (2 * 0.7071067811865476)
        val cosW = cos(w0)
        val a0 = 1 + alpha
        b0 = (1 + cosW) / 2 / a0
        b1 = -(1 + cosW) / a0
        b2 = (1 + cosW) / 2 / a0
        a1 = -2 * cosW / a0
        a2 = (1 - alpha) / a0
    }

    /** Filters the first [count] samples of [pcm] in place. */
    fun process(pcm: ShortArray, count: Int = pcm.size) {
        for (i in 0 until count) {
            val x = pcm[i].toDouble()
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            pcm[i] = y.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    /** Forgets the filter's state, for a new mic. */
    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }

    companion object {
        const val CUTOFF_HZ = 140.0
    }
}
