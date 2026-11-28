package com.riderlink.intercom.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How easily a rider's voice counts as **Speaking** (docs/adr/0004): how far above the learned
 * noise floor, and above an absolute minimum, voice-band sound must be.
 */
enum class MicSensitivity(val marginDb: Float, val minLevelDb: Float) {
    LOW(14f, -46f),
    NORMAL(10f, -50f),
    HIGH(6f, -54f);

    companion object {
        val DEFAULT = NORMAL
    }
}

/** A snapshot of a [SpeechDetector] for diagnostics. */
data class SpeechReading(val noiseFloorDb: Float, val levelDb: Float, val speaking: Boolean)

/**
 * Decides, frame by frame, whether this phone's rider is speaking (docs/adr/0004). That one
 * decision drives what the phone sends, the music ducking and the speaking badge.
 *
 * Sound counts as speech only when, in the voice band (300–3,400 Hz):
 *  - it is [MicSensitivity.marginDb] above the noise floor the detector keeps learning (the
 *    quietest moments of the last two seconds) and above [MicSensitivity.minLevelDb];
 *  - it lasts [ONSET_FRAMES] frames (60 ms), so taps and clicks don't count;
 *  - at least [ONSET_VOICED] of those frames have a pitch (a voice is periodic; breathing, rustling,
 *    wind and fans are not).
 * Once speaking, energy alone keeps it open (unvoiced consonants), with a few dB of hysteresis,
 * until [HANGOVER_FRAMES] (300 ms) after the voice drops away.
 *
 * So that the start of a word isn't lost while the detector confirms it, [process] returns each
 * frame [DELAY_FRAMES] frames (40 ms) late, with its verdict. For the first second after [reset]
 * (the mic just opened) the floor isn't known yet, so a cautious fixed level applies.
 *
 * One instance per mic, used from the capture thread only; the readings for diagnostics are
 * safe to read from any thread. Allocates nothing per frame.
 */
class SpeechDetector(
    private val frameSamples: Int = AudioConfig.SAMPLES_PER_FRAME,
    sampleRate: Int = AudioConfig.SAMPLE_RATE_HZ
) {
    @Volatile
    var sensitivity: MicSensitivity = MicSensitivity.DEFAULT

    /** Learned background level in the voice band, dBFS (for diagnostics). */
    @Volatile
    var noiseFloorDb: Float = SILENCE_DB
        private set

    /** Voice-band level of the latest frame, dBFS (for diagnostics). */
    @Volatile
    var levelDb: Float = SILENCE_DB
        private set

    /** Capture thread: whether the latest frame had a pitch, and the level it had to reach. */
    var lastVoiced: Boolean = false
        private set
    var lastOpenDb: Float = SILENCE_DB
        private set

    /** Whether the latest frame counts as speech (before the delay; for diagnostics). */
    @Volatile
    var speaking: Boolean = false
        private set

    private val highPass = Biquad.highPass(BAND_LOW_HZ, sampleRate)
    private val lowPass = Biquad.lowPass(BAND_HIGH_HZ, sampleRate)

    // Pitch: the band-passed signal at half rate, previous frame then current frame.
    private val half = frameSamples / 2
    private val pitch = FloatArray(half * 2)
    private val minLag = (sampleRate / 2) / MAX_PITCH_HZ
    private val maxLag = minOf(half, (sampleRate / 2) / MIN_PITCH_HZ)

    // Noise floor: the quietest frame of each block, over the last FLOOR_BLOCKS blocks.
    private val blockMins = FloatArray(FLOOR_BLOCKS)
    private var blocksFilled = 0
    private var blockIndex = 0
    private var framesInBlock = 0
    private var blockMin = Float.MAX_VALUE
    private var quietestSoFar = Float.MAX_VALUE
    private var framesSeen = 0

    // Onset and hangover.
    private var open = false
    private var hangover = 0
    private var candidateRun = 0
    private val recentVoiced = BooleanArray(ONSET_FRAMES)

    // Delay line: DELAY_FRAMES + 1 frames, each with its verdict.
    private val delayed = Array(DELAY_FRAMES + 1) { ShortArray(frameSamples) }
    private val delayedSpeech = BooleanArray(DELAY_FRAMES + 1)
    private var head = 0

    /** The live readings, for the diagnostics drawer (any thread). */
    fun reading(): SpeechReading = SpeechReading(noiseFloorDb, levelDb, speaking)

    /** Forget everything: call when the mic (re)opens, since a new mic has a new floor. */
    fun reset() {
        highPass.reset()
        lowPass.reset()
        pitch.fill(0f)
        blockMins.fill(0f)
        blocksFilled = 0
        blockIndex = 0
        framesInBlock = 0
        blockMin = Float.MAX_VALUE
        quietestSoFar = Float.MAX_VALUE
        framesSeen = 0
        open = false
        hangover = 0
        candidateRun = 0
        recentVoiced.fill(false)
        delayed.forEach { it.fill(0) }
        delayedSpeech.fill(false)
        head = 0
        noiseFloorDb = SILENCE_DB
        levelDb = SILENCE_DB
        speaking = false
    }

    /**
     * Takes one frame of mic audio in [input] and writes the frame from [DELAY_FRAMES] frames ago
     * into [output]. Returns whether that delayed frame is speech. [forceSpeech] (push-to-talk held)
     * marks this frame as speech whatever the detector thinks; the detector keeps learning.
     */
    fun process(input: ShortArray, output: ShortArray, forceSpeech: Boolean = false): Boolean {
        System.arraycopy(input, 0, delayed[head], 0, frameSamples)

        val level = analyse(input)
        val voiced = isVoiced()
        val floor = currentFloor()
        val s = sensitivity
        val openDb = if (framesSeen < LEARN_FRAMES) {
            maxOf(LEARN_LEVEL_DB, floor + s.marginDb)
        } else {
            maxOf(floor + s.marginDb, s.minLevelDb)
        }
        lastVoiced = voiced
        lastOpenDb = openDb

        var isSpeech: Boolean
        if (open) {
            if (level >= openDb - HOLD_DB) {
                hangover = HANGOVER_FRAMES
                isSpeech = true
            } else if (hangover > 0) {
                hangover--
                isSpeech = true
            } else {
                open = false
                isSpeech = false
            }
        } else {
            if (level >= openDb) {
                recentVoiced[candidateRun % ONSET_FRAMES] = voiced
                candidateRun++
            } else {
                candidateRun = 0
                recentVoiced.fill(false)
            }
            isSpeech = candidateRun >= ONSET_FRAMES && recentVoiced.count { it } >= ONSET_VOICED
            if (isSpeech) {
                open = true
                hangover = HANGOVER_FRAMES
                candidateRun = 0
                recentVoiced.fill(false)
                // The frames that confirmed it are speech too: they're still in the delay line.
                for (back in 1..DELAY_FRAMES) delayedSpeech[(head - back + delayed.size) % delayed.size] = true
            }
        }
        speaking = open
        delayedSpeech[head] = isSpeech || forceSpeech

        learnFloor(level)
        framesSeen++

        val oldest = (head + 1) % delayed.size
        System.arraycopy(delayed[oldest], 0, output, 0, frameSamples)
        val verdict = delayedSpeech[oldest]
        head = oldest
        return verdict
    }

    /** Band-passes the frame, fills the half-rate pitch buffer, and returns its level in dBFS. */
    private fun analyse(input: ShortArray): Float {
        System.arraycopy(pitch, half, pitch, 0, half)
        var sumSq = 0.0
        var pair = 0f
        for (i in 0 until frameSamples) {
            val y = lowPass.next(highPass.next(input[i].toFloat()))
            sumSq += (y * y).toDouble()
            if (i % 2 == 0) {
                pair = y
            } else {
                pitch[half + i / 2] = (pair + y) * 0.5f
            }
        }
        val meanSquare = sumSq / frameSamples / FULL_SCALE_SQ
        val db = (10.0 * log10(meanSquare + 1e-12)).toFloat()
        levelDb = db
        return db
    }

    /** Whether the current frame has a pitch: a strong normalised autocorrelation at 70–400 Hz. */
    private fun isVoiced(): Boolean {
        var energy = 0f
        for (n in half until 2 * half) energy += pitch[n] * pitch[n]
        if (energy <= 0f) return false
        var best = 0f
        for (lag in minLag..maxLag) {
            var corr = 0f
            var lagEnergy = 0f
            for (n in half until 2 * half) {
                val past = pitch[n - lag]
                corr += pitch[n] * past
                lagEnergy += past * past
            }
            if (corr > 0f && lagEnergy > 0f) {
                val nacf = corr / sqrt(energy * lagEnergy)
                if (nacf > best) best = nacf
            }
        }
        return best >= VOICED_NACF
    }

    private fun currentFloor(): Float = when {
        blocksFilled > 0 -> {
            var min = blockMin
            for (i in 0 until blocksFilled) if (blockMins[i] < min) min = blockMins[i]
            min + FLOOR_BIAS_DB
        }
        quietestSoFar < Float.MAX_VALUE -> quietestSoFar + FLOOR_BIAS_DB
        else -> SILENCE_DB
    }.also { noiseFloorDb = it }

    private fun learnFloor(level: Float) {
        if (level < quietestSoFar) quietestSoFar = level
        if (level < blockMin) blockMin = level
        if (++framesInBlock == FLOOR_BLOCK_FRAMES) {
            blockMins[blockIndex] = blockMin
            blockIndex = (blockIndex + 1) % FLOOR_BLOCKS
            if (blocksFilled < FLOOR_BLOCKS) blocksFilled++
            framesInBlock = 0
            blockMin = Float.MAX_VALUE
        }
    }

    /** A second-order filter (RBJ cookbook), transposed direct form II. */
    private class Biquad(
        private val b0: Float,
        private val b1: Float,
        private val b2: Float,
        private val a1: Float,
        private val a2: Float
    ) {
        private var z1 = 0f
        private var z2 = 0f

        fun next(x: Float): Float {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        fun reset() {
            z1 = 0f
            z2 = 0f
        }

        companion object {
            private const val Q = 0.7071

            fun highPass(cutoffHz: Int, sampleRate: Int): Biquad {
                val w0 = 2 * PI * cutoffHz / sampleRate
                val alpha = sin(w0) / (2 * Q)
                val cosW = cos(w0)
                val a0 = 1 + alpha
                return Biquad(
                    ((1 + cosW) / 2 / a0).toFloat(), (-(1 + cosW) / a0).toFloat(), ((1 + cosW) / 2 / a0).toFloat(),
                    (-2 * cosW / a0).toFloat(), ((1 - alpha) / a0).toFloat()
                )
            }

            fun lowPass(cutoffHz: Int, sampleRate: Int): Biquad {
                val w0 = 2 * PI * cutoffHz / sampleRate
                val alpha = sin(w0) / (2 * Q)
                val cosW = cos(w0)
                val a0 = 1 + alpha
                return Biquad(
                    ((1 - cosW) / 2 / a0).toFloat(), ((1 - cosW) / a0).toFloat(), ((1 - cosW) / 2 / a0).toFloat(),
                    (-2 * cosW / a0).toFloat(), ((1 - alpha) / a0).toFloat()
                )
            }
        }
    }

    companion object {
        /** Sound must last this many frames (60 ms) before it counts; taps and clicks are shorter. */
        const val ONSET_FRAMES = 3

        /** Of those frames, at least this many must have a pitch. */
        const val ONSET_VOICED = 2

        /** [process] hands each frame back this late (40 ms), so a confirmed word starts whole. */
        const val DELAY_FRAMES = ONSET_FRAMES - 1

        /** Speaking lasts this long after the voice drops away (15 x 20 ms = 300 ms). */
        const val HANGOVER_FRAMES = 15

        /** For the first second after the mic opens, sound must reach this level (dBFS). */
        const val LEARN_FRAMES = 50
        const val LEARN_LEVEL_DB = -38f

        const val SILENCE_DB = -120f

        private const val BAND_LOW_HZ = 300
        private const val BAND_HIGH_HZ = 3400
        private const val MIN_PITCH_HZ = 70
        private const val MAX_PITCH_HZ = 400
        private const val VOICED_NACF = 0.45f

        /** Once speaking, the voice may dip this far below the opening level and still count. */
        private const val HOLD_DB = 4f

        /** The floor is the quietest frame of the last 20 blocks of 5 frames (2 s), plus a small bias. */
        private const val FLOOR_BLOCK_FRAMES = 5
        private const val FLOOR_BLOCKS = 20
        private const val FLOOR_BIAS_DB = 1.5f

        private const val FULL_SCALE_SQ = 32768.0 * 32768.0
    }
}

/**
 * Half a second of a [SpeechDetector]'s view, for the debug log: the floor, the loudest frame, and
 * how many frames were loud enough, had a pitch, and counted as speech. Reused; capture thread only.
 */
class SpeechWindow {
    var floorDb = SpeechDetector.SILENCE_DB
        private set
    var maxLevelDb = SpeechDetector.SILENCE_DB
        private set
    var openDb = SpeechDetector.SILENCE_DB
        private set
    var loudFrames = 0
        private set
    var voicedFrames = 0
        private set
    var speechFrames = 0
        private set
    private var frames = 0

    /** Adds one frame; returns true when the window is full (read it, and it starts over next time). */
    fun add(detector: SpeechDetector, verdict: Boolean): Boolean {
        if (frames == FRAMES) clear()
        val level = detector.levelDb
        if (level > maxLevelDb) maxLevelDb = level
        if (level >= detector.lastOpenDb) loudFrames++
        if (detector.lastVoiced) voicedFrames++
        if (verdict) speechFrames++
        floorDb = detector.noiseFloorDb
        openDb = detector.lastOpenDb
        return ++frames == FRAMES
    }

    private fun clear() {
        maxLevelDb = SpeechDetector.SILENCE_DB
        loudFrames = 0
        voicedFrames = 0
        speechFrames = 0
        frames = 0
    }

    override fun toString(): String = String.format(
        java.util.Locale.US,
        "floor %.1f open %.1f max %.1f dBFS | loud %d voiced %d speech %d of %d",
        floorDb, openDb, maxLevelDb, loudFrames, voicedFrames, speechFrames, FRAMES
    )

    companion object {
        const val FRAMES = 25
    }
}
