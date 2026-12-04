package com.riderlink.intercom.audio

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random

/**
 * The speech detector with Silero (docs/adr/0004) on sound recorded in the field: a realme 5 with
 * Redmi Buds 6 Lite, through the buds' call mic (test/resources/clips, 2026-11-28). On that phone
 * taps on the buds came through as steady tones that the pitch rules alone took for a voice.
 */
class SpeechModelFieldClipsTest {

    private val model = SileroSpeechModel(File("src/main/assets/silero/silero_vad.onnx").readBytes())
    private val n = AudioConfig.SAMPLES_PER_FRAME

    @After
    fun close() = model.close()

    private fun clip(name: String): ShortArray {
        val bytes = javaClass.classLoader!!.getResourceAsStream("clips/$name")!!.readBytes()
        val pcm = ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(pcm.remaining()).also { pcm.get(it) }
    }

    /** Runs [samples] through a detector with the model; returns each frame's (delayed) verdict. */
    private fun verdicts(samples: ShortArray, withModel: Boolean = true): BooleanArray {
        val detector = SpeechDetector().apply { if (withModel) model = this@SpeechModelFieldClipsTest.model }
        val input = ShortArray(n)
        val output = ShortArray(n)
        return BooleanArray(samples.size / n) { f ->
            System.arraycopy(samples, f * n, input, 0, n)
            detector.process(input, output)
        }
    }

    @Test
    fun tapsOnTheBuds_neverCountAsSpeech() {
        val verdicts = verdicts(clip("realme5-taps.wav"))
        assertEquals("frames called speech in 30 s of taps", 0, verdicts.count { it })
    }

    @Test
    fun withoutTheModel_thoseTapsDidCountAsSpeech() {
        // Why the model is there: the pitch rules alone let some of these taps through.
        assertTrue(verdicts(clip("realme5-taps.wav"), withModel = false).any { it })
    }

    @Test
    fun theRidersVoice_countsFromItsFirstLoudFrame() {
        val voice = clip("realme5-voice.wav")
        val verdicts = verdicts(voice)
        // The voice jumps out of the background at 21:48:39.36, 0.36 s into the clip (frame 18).
        val firstLoud = (0 until voice.size / n).first { f ->
            var sumSq = 0.0
            for (i in 0 until n) sumSq += voice[f * n + i].toDouble() * voice[f * n + i]
            10 * kotlin.math.log10(sumSq / n / (32768.0 * 32768.0) + 1e-12) > -30
        }
        val firstSpeech = verdicts.indexOfFirst { it } - SpeechDetector.DELAY_FRAMES
        assertTrue("speech from frame $firstSpeech, voice loud from $firstLoud", firstSpeech in firstLoud - 2..firstLoud)
        assertTrue("most of the voice counts", verdicts.count { it } >= 40)
    }

    @Test
    fun steadyNoise_clicksAndAHum_areNotSpeechToTheModelEither() {
        val random = Random(3)
        val fan = ShortArray(16_000 * 4) { (random.nextGaussian() * 800).toInt().toShort() }
        val hum = ShortArray(16_000 * 4) { s ->
            var sum = 0.0
            for (k in 1..30) sum += kotlin.math.sin(2 * Math.PI * k * 90.0 * s / 16_000) / k
            (1500 * sum).toInt().toShort()
        }
        assertEquals(0, verdicts(fan).count { it })
        assertEquals(0, verdicts(hum).count { it })
    }

    @Test
    fun narrowband8kHzSpeech_opensEvenIfModelScoresLow() {
        val fs = AudioConfig.SAMPLE_RATE_HZ
        // Simulate 8 kHz narrowband CVSD mic: wind/engine floor (-48 dB) + voiced speech below 3.4 kHz,
        // with zero energy above 4 kHz, and a model that under-scores narrowband speech (0.1f).
        val fakeLowModel = object : SpeechModel {
            override fun feed(samples: ShortArray, count: Int) {}
            override val speechProbability: Float = 0.1f
            override fun reset() {}
            override fun close() {}
        }
        val detector = SpeechDetector().apply { model = fakeLowModel }
        val input = ShortArray(n)
        val output = ShortArray(n)
        val random = Random(7)
        var speechCount = 0
        for (f in 0 until 150) {
            for (i in 0 until n) {
                val s = f * n + i
                // Narrowband background (300..1500 Hz) + voiced 140 Hz harmonics (<= 2800 Hz) after frame 60
                val bg = 120.0 * kotlin.math.sin(2 * Math.PI * 350.0 * s / fs) + (random.nextGaussian() * 40.0)
                val voice = if (f in 60..120) {
                    var sum = 0.0
                    for (k in 1..15) sum += kotlin.math.sin(2 * Math.PI * k * 140.0 * s / fs) / k
                    5000.0 * sum
                } else 0.0
                input[i] = (bg + voice).toInt().coerceIn(-32768, 32767).toShort()
            }
            if (detector.process(input, output)) speechCount++
        }
        assertTrue("expected narrowband speech to open, got $speechCount frames", speechCount >= 40)
    }
}
