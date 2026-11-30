package com.riderlink.intercom.audio

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class RumbleFilterTest {

    /** Level change in dB of a steady [hz] tone through the filter, after it settles. */
    private fun gainDb(hz: Double): Double {
        val filter = RumbleFilter()
        val rate = AudioConfig.SAMPLE_RATE_HZ
        val frame = ShortArray(AudioConfig.SAMPLES_PER_FRAME)
        var n = 0
        var inSum = 0.0
        var outSum = 0.0
        repeat(100) { f -> // 2 s; measure the last second
            for (i in frame.indices) {
                frame[i] = (8000 * sin(2 * PI * hz * n++ / rate)).toInt().toShort()
            }
            val input = frame.copyOf()
            filter.process(frame)
            if (f >= 50) {
                input.forEach { inSum += it.toDouble() * it }
                frame.forEach { outSum += it.toDouble() * it }
            }
        }
        return 20 * log10(sqrt(outSum) / sqrt(inSum))
    }

    @Test
    fun cutsEngineAndWindRumble() {
        assertTrue("50 Hz: ${gainDb(50.0)}", gainDb(50.0) < -15)
        assertTrue("80 Hz: ${gainDb(80.0)}", gainDb(80.0) < -8)
    }

    @Test
    fun leavesTheSpeechBandAlone() {
        for (hz in listOf(500.0, 1000.0, 3000.0, 6000.0)) {
            val g = gainDb(hz)
            assertTrue("$hz Hz: $g", g > -0.5 && g < 0.5)
        }
        assertTrue("300 Hz: ${gainDb(300.0)}", gainDb(300.0) > -1.5)
    }
}
