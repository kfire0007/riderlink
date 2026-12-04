package com.riderlink.intercom.audio

import kotlin.math.log10
import kotlin.math.pow

/**
 * RiderLink's own level for the voice it sends (spec section 2, tickets 11 and 15), applied after
 * the speech detector, so the detector still hears the mic as it comes:
 *
 * - a slow **level stage** that brings speech to about [TARGET_DBFS]: it turns down fast and up
 *   slowly, adds at most [MAX_BOOST_DB], and is frozen whenever the rider isn't Speaking, so silence
 *   and noise are never turned up;
 * - a **soft limiter**, always on: above a knee the curve bends smoothly towards full scale, so
 *   nothing RiderLink adds can clip. (It can't repair samples already clipped before the app.)
 *
 * Android's own gain control is off (and absent on the test phones), so this is the only gain.
 * Capture thread only; allocates nothing per frame.
 */
class VoiceLevel {
    /** The gain now applied, in dB (0 = as recorded). */
    @Volatile var gainDb: Double = 0.0
        private set

    private var lastLinear = 1.0

    /** Resets to unity, for a new mic (its level is unknown). */
    fun reset() {
        gainDb = 0.0
        lastLinear = 1.0
    }

    /** Applies the level stage and the limiter to [pcm] in place. [speaking] is this frame's verdict. */
    fun process(pcm: ShortArray, count: Int = pcm.size, speaking: Boolean) {
        if (speaking) adapt(pcm, count)
        val target = dbToLinear(gainDb)
        val start = lastLinear
        // Ramp the gain across the frame so a change never steps (no zipper noise).
        for (i in 0 until count) {
            val g = start + (target - start) * (i + 1) / count
            pcm[i] = GroupAudioMixer.limit((pcm[i] * g).toInt().coerceIn(-LIMIT_INPUT, LIMIT_INPUT))
        }
        lastLinear = target
    }

    private fun adapt(pcm: ShortArray, count: Int) {
        var sum = 0.0
        for (i in 0 until count) sum += pcm[i].toDouble() * pcm[i]
        val rmsDb = 10 * log10(sum / count / (32768.0 * 32768.0) + 1e-12)
        if (rmsDb < QUIET_FLOOR_DBFS) return // a near-silent "speech" frame says nothing about the level
        val wanted = (TARGET_DBFS - rmsDb).coerceIn(-MAX_CUT_DB, MAX_BOOST_DB)
        gainDb = if (wanted < gainDb) {
            maxOf(wanted, gainDb - DOWN_DB_PER_FRAME)
        } else {
            minOf(wanted, gainDb + UP_DB_PER_FRAME)
        }
    }

    private fun dbToLinear(db: Double) = 10.0.pow(db / 20.0)

    companion object {
        /** Where speech is aimed (frame RMS). */
        const val TARGET_DBFS = -16.0
        const val MAX_BOOST_DB = 20.0
        const val MAX_CUT_DB = 6.0
        /** Down gently (~20 dB/s) so headset limiter peaks don't crush speech gain. */
        const val DOWN_DB_PER_FRAME = 0.4
        /** Up smoothly (~10 dB/s) so gain recovers between phrases. */
        const val UP_DB_PER_FRAME = 0.2
        /** Frames quieter than this don't move the gain. */
        const val QUIET_FLOOR_DBFS = -60.0
        private const val LIMIT_INPUT = 4 * 32_768

        /** RMS of [pcm] in dBFS, for tests and logs. */
        fun rmsDbfs(pcm: ShortArray): Double =
            10 * log10(pcm.sumOf { it.toDouble() * it } / pcm.size / (32768.0 * 32768.0) + 1e-12)
    }
}
