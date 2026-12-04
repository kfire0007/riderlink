package com.riderlink.intercom.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class VoiceLevelTest {
    private val n = AudioConfig.SAMPLES_PER_FRAME
    private var phase = 0.0

    /** One frame of a 300 Hz tone at [rmsDbfs]. */
    private fun frame(rmsDbfs: Double): ShortArray {
        val amp = 32768.0 * Math.pow(10.0, rmsDbfs / 20.0) * Math.sqrt(2.0)
        return ShortArray(n) { (amp * sin(phase)).toInt().coerceIn(-32768, 32767).toShort().also { phase += 2 * PI * 300 / 16_000 } }
    }

    @Test
    fun aQuietVoiceIsBroughtUpSlowly_toTheTarget_withinTheMaximumBoost() {
        val level = VoiceLevel()
        repeat(50) { level.process(frame(-30.0), speaking = true) } // one second (~10 dB/s)
        assertTrue("up smoothly: about 10 dB in the first second, not ${level.gainDb}", level.gainDb in 9.0..11.0)
        repeat(100) { level.process(frame(-30.0), speaking = true) }
        assertEquals("reaches -16 dBFS: +14 dB", 14.0, level.gainDb, 0.1)
        val out = frame(-30.0).also { level.process(it, speaking = true) }
        assertEquals(-16.0, VoiceLevel.rmsDbfs(out), 0.5)
    }

    @Test
    fun aVeryQuietVoiceGetsAtMostTheMaximumBoost() {
        val level = VoiceLevel()
        repeat(2_000) { level.process(frame(-50.0), speaking = true) }
        assertEquals(VoiceLevel.MAX_BOOST_DB, level.gainDb, 0.01)
    }

    @Test
    fun aLoudVoiceIsTurnedDownWithoutCrushingPastMaxCut() {
        val level = VoiceLevel()
        repeat(30) { level.process(frame(-6.0), speaking = true) } // 600 ms
        assertEquals("capped at MAX_CUT_DB (-6 dB)", -VoiceLevel.MAX_CUT_DB, level.gainDb, 0.1)
    }

    @Test
    fun hotQ7BurstThenNormalSpeech_recoversCleanly() {
        val level = VoiceLevel()
        repeat(25) { level.process(frame(-10.0), speaking = true) }
        assertTrue("gain stays >= -6.0 dB, was ${level.gainDb}", level.gainDb >= -VoiceLevel.MAX_CUT_DB - 1e-6)
        repeat(50) { level.process(frame(-20.0), speaking = true) }
        assertTrue("gain recovers above 0 dB for -20 dBFS speech, was ${level.gainDb}", level.gainDb > 0.0)
    }

    @Test
    fun theGainIsFrozenWhileTheRiderIsNotSpeaking_soNoiseIsNeverTurnedUp() {
        val level = VoiceLevel()
        repeat(200) { level.process(frame(-40.0), speaking = false) }
        assertEquals(0.0, level.gainDb, 0.0)
    }

    @Test
    fun theLimiterKeepsEveryFrameBelowFullScale_evenWithTheMaximumBoost() {
        val level = VoiceLevel()
        repeat(2_000) { level.process(frame(-50.0), speaking = true) } // +20 dB
        val loud = ShortArray(n) { if (it % 2 == 0) 20_000 else -20_000 } // +20 dB would be 10x full scale
        level.process(loud, speaking = false)
        assertTrue(loud.all { abs(it.toInt()) < 32_767 })
        assertTrue("still loud, just not clipped", loud.all { abs(it.toInt()) > 24_000 })
    }

    @Test
    fun aChangeOfGainIsRampedAcrossTheFrame_notStepped() {
        val level = VoiceLevel()
        // A steady loud frame (-10 dBFS): the gain steps down 0.4 dB, spread over the frame.
        val pcm = ShortArray(n) { 10_000 }
        level.process(pcm, speaking = true)
        assertEquals(-0.4, level.gainDb, 1e-9)
        assertTrue("starts near unity (${pcm.first()})", pcm.first() > 9_900)
        assertTrue("ends at -0.4 dB (${pcm.last()})", abs(pcm.last() - 9_550) < 15)
        assertTrue("falls smoothly", (1 until n).all { pcm[it] <= pcm[it - 1] })
    }

    @Test
    fun resetGoesBackToUnity() {
        val level = VoiceLevel()
        repeat(100) { level.process(frame(-40.0), speaking = true) }
        level.reset()
        assertEquals(0.0, level.gainDb, 0.0)
    }

    @Test
    fun theDefaultCaptureHasEchoCancellingAndNoiseSuppressionOff() {
        val d = CaptureSettings.DEFAULT
        assertEquals(MicSource.VOICE_COMMUNICATION, d.source)
        assertEquals(EffectChoice.OFF, d.echoCancelling)
        assertEquals(EffectChoice.OFF, d.noiseSuppression)
        assertEquals(EffectChoice.OFF, d.automaticGain)
    }
}
