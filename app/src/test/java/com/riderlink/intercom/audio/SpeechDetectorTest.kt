package com.riderlink.intercom.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Synthetic stand-ins for the sounds riders reported (docs/adr/0004): room/fan noise, breathing,
 * taps, an engine-like hum, wind, and speech-like voiced syllables.
 */
class SpeechDetectorTest {

    private val fs = AudioConfig.SAMPLE_RATE_HZ
    private val n = AudioConfig.SAMPLES_PER_FRAME
    private val delay = SpeechDetector.DELAY_FRAMES

    /** Runs [frames] frames of [signal] (sample index → value) and returns each delayed verdict. */
    private fun run(
        detector: SpeechDetector,
        frames: Int,
        forceSpeech: (Int) -> Boolean = { false },
        signal: (Int) -> Double
    ): BooleanArray {
        val input = ShortArray(n)
        val output = ShortArray(n)
        return BooleanArray(frames) { f ->
            for (i in 0 until n) input[i] = signal(f * n + i).toInt().coerceIn(-32768, 32767).toShort()
            detector.process(input, output, forceSpeech(f))
        }
    }

    private fun noise(sigma: Double, seed: Long = 1): (Int) -> Double {
        val random = Random(seed)
        return { random.nextGaussian() * sigma }
    }

    /** Voiced "speech": a 140 Hz harmonic stack, in syllables of [onMs] with [offMs] gaps. */
    private fun speech(amplitude: Double, onMs: Int = 200, offMs: Int = 80, f0: Double = 140.0): (Int) -> Double = { s ->
        val period = (onMs + offMs) * fs / 1000
        if (s % period < onMs * fs / 1000) {
            var sum = 0.0
            var k = 1
            while (k * f0 < 3800) {
                sum += sin(2 * PI * k * f0 * s / fs) / k
                k++
            }
            amplitude * sum
        } else {
            0.0
        }
    }

    /** Index of the first true verdict, or -1. */
    private fun BooleanArray.firstSpeech(): Int = indexOfFirst { it }

    @Test
    fun digitalSilenceIsNeverSpeech() {
        assertEquals(-1, run(SpeechDetector(), 200) { 0.0 }.firstSpeech())
    }

    @Test
    fun aSteadyFanIsNeverSpeech_evenWhileTheFloorIsBeingLearned() {
        assertEquals(-1, run(SpeechDetector(), 300, signal = noise(800.0)).firstSpeech())
    }

    @Test
    fun breathingAndRustling_loudButWithoutPitch_areNotSpeech() {
        val fan = noise(200.0, seed = 2)
        val burst = noise(2000.0, seed = 3)
        // 400 ms of noise 20 dB over the room, every 1.2 s: like breathing on the mic.
        val verdicts = run(SpeechDetector(), 400) { s ->
            fan(s) + if (s % (fs * 6 / 5) < fs * 2 / 5) burst(s) else 0.0
        }
        assertEquals(-1, verdicts.firstSpeech())
    }

    @Test
    fun tapsAndClicks_tooShortToCount_areNotSpeech() {
        val fan = noise(200.0, seed = 4)
        val crack = noise(1.0, seed = 5)
        // A 10 ms decaying knock every half second, far louder than the room.
        val verdicts = run(SpeechDetector(), 300) { s ->
            val t = s % (fs / 2)
            fan(s) + if (t < fs / 100) crack(s) * 20_000 * exp(-t / 40.0) else 0.0
        }
        assertEquals(-1, verdicts.firstSpeech())
    }

    @Test
    fun aSteadyEngineLikeHum_hasPitchButIsLearnedAsTheFloor() {
        val hum = speech(amplitude = 1500.0, onMs = 1000, offMs = 0, f0 = 90.0)
        assertEquals(-1, run(SpeechDetector(), 400, signal = hum).firstSpeech())
    }

    @Test
    fun lowWindRumble_belowTheVoiceBand_isNotSpeech() {
        val gust = noise(6000.0, seed = 6)
        var last = 0.0
        // Heavily low-passed noise (mostly under 150 Hz): what wind does to a helmet mic.
        val verdicts = run(SpeechDetector(), 300) { s ->
            last += (gust(s) - last) * 0.05
            last * 4
        }
        assertEquals(-1, verdicts.firstSpeech())
    }

    @Test
    fun speechIsCaught_fromItsFirstFrame_andHeldAcrossTheGapsBetweenSyllables() {
        val fan = noise(200.0, seed = 7)
        val voice = speech(amplitude = 2000.0)
        val startFrame = 100 // 2 s of room first
        val endFrame = 200 // 2 s of talking
        val verdicts = run(SpeechDetector(), 300) { s ->
            val f = s / n
            fan(s) + if (f in startFrame until endFrame) voice(s - startFrame * n) else 0.0
        }
        // Verdict i is for input frame i - delay: the first speech frame is the one the voice started in.
        assertEquals(startFrame, verdicts.firstSpeech() - delay)
        for (i in startFrame + delay until endFrame + delay) assertTrue("frame $i dropped mid-sentence", verdicts[i])
        val lastSpeech = verdicts.indexOfLast { it } - delay
        assertTrue("let go ${lastSpeech - endFrame} frames after the voice", lastSpeech - endFrame in 0..SpeechDetector.HANGOVER_FRAMES + 1)
    }

    @Test
    fun theOutputIsTheInputDelayedByTwoFrames() {
        val detector = SpeechDetector()
        val output = ShortArray(n)
        val frames = List(5) { f -> ShortArray(n) { (f * 1000 + it).toShort() } }
        val seen = frames.map { frame -> detector.process(frame, output); output.copyOf() }
        assertArrayEquals(frames[0], seen[delay])
        assertArrayEquals(frames[2], seen[2 + delay])
    }

    @Test
    fun sensitivityDecidesWhetherAQuietVoiceCounts() {
        // Find the floor this room gives, and how loud the test voice is per unit of amplitude.
        val room = noise(1500.0, seed = 8)
        val probe = SpeechDetector()
        run(probe, 150, signal = room)
        val floor = probe.noiseFloorDb
        val voiceProbe = SpeechDetector()
        val voiceLevels = ArrayList<Float>()
        val steadyVoice = speech(amplitude = 1000.0, onMs = 1000, offMs = 0)
        run(voiceProbe, 20) { s -> if (s % n == 0) voiceLevels += voiceProbe.levelDb; steadyVoice(s) }
        val perUnit = voiceLevels.drop(5).average()
        // A voice about 7 dB over the floor once the room is added: High (6 dB) hears it, Normal (10)
        // and Low (14) don't.
        val amplitude = 1000.0 * Math.pow(10.0, (floor + 6 - perUnit) / 20.0)
        for ((sensitivity, expected) in listOf(
            MicSensitivity.HIGH to true,
            MicSensitivity.NORMAL to false,
            MicSensitivity.LOW to false
        )) {
            val detector = SpeechDetector().apply { this.sensitivity = sensitivity }
            val voice = speech(amplitude)
            val roomAgain = noise(1500.0, seed = 8)
            val verdicts = run(detector, 300) { s -> roomAgain(s) + if (s / n >= 150) voice(s) else 0.0 }
            assertEquals("$sensitivity", expected, verdicts.any { it })
        }
    }

    @Test
    fun whileLearning_aLoudVoiceCounts_butAQuietOneWaitsForTheFloor() {
        val loud = run(SpeechDetector(), 30, signal = speech(amplitude = 3000.0))
        assertTrue("a loud first word counts at once", loud.any { it })

        val quiet = speech(amplitude = 400.0) // about -46 dBFS in the voice band: under the first-second level
        val hiss = noise(5.0, seed = 9)
        val verdicts = run(SpeechDetector(), 150) { s -> quiet(s) + hiss(s) }
        assertFalse("not in the first second", verdicts.take(SpeechDetector.LEARN_FRAMES).any { it })
        assertTrue("once the floor is known", verdicts.drop(SpeechDetector.LEARN_FRAMES).any { it })
    }

    @Test
    fun pushToTalkCountsEverything_evenSilence() {
        val verdicts = run(SpeechDetector(), 10, forceSpeech = { true }) { 0.0 }
        assertTrue(verdicts.drop(delay).all { it })
    }

    @Test
    fun resetForgetsTheOldFloor() {
        val detector = SpeechDetector()
        run(detector, 150, signal = noise(3000.0, seed = 10)) // a loud room
        detector.reset()
        assertEquals(SpeechDetector.SILENCE_DB, detector.noiseFloorDb, 0f)
        // In a quiet room now, a normal voice counts straight away.
        val quietRoom = noise(50.0, seed = 11)
        val voice = speech(1500.0)
        val verdicts = run(detector, 100) { s -> quietRoom(s) + if (s / n >= 60) voice(s) else 0.0 }
        assertTrue(verdicts.any { it })
    }
}
