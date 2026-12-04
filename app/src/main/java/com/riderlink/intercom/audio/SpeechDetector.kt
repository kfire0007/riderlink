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
    HIGH(6f, -54f),
    ALWAYS_OPEN(0f, -120f);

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
 *  - all [ONSET_FRAMES] frames have a pitch, and the same one (a vowel holds its pitch for 60 ms and
 *    more; breathing, rustling, wind and fans have none, and a knock on the earbuds rings for a
 *    frame or two at a pitch of its own);
 *  - it is still going: the last frame within [STILL_GOING_DB] of the loudest, not dying away as a
 *    tap ringing out does.
 * Once speaking, each loud frame that holds the pitch of the two before it keeps it open; consonants
 * and short pauses ride on the [HANGOVER_FRAMES] (300 ms) after the last of them.
 *
 * With a [model] (Silero VAD, the normal case on a phone), the model replaces the pitch rules: loud
 * sound starts speech once the model says it's a voice ([MODEL_ON]) and stays open while it keeps
 * saying so ([MODEL_HOLD]). On the realme 5 with Redmi Buds, taps rang as steady tones that no pitch
 * rule could tell from a voice; the model can. It hears every frame, silence included: given the
 * unbroken stream it was trained on it scores those taps near 0, but straight after a reset it
 * scored some of them 0.7-0.97.
 *
 * So that the start of a word isn't lost while the detector confirms it, [process] returns each
 * frame [DELAY_FRAMES] frames (60 ms) late, with its verdict: the confirming frames and the one
 * before them (the consonant before the vowel, the "h" of "hey") go out as speech. For the first second after [reset]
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

    /** The learned voice judge; null until it loads (or if it can't), then the pitch rules decide. */
    @Volatile
    var model: SpeechModel? = null

    /** Capture thread: the model's latest probability (for the debug log); 0 without a model. */
    var lastModelProbability: Float = 0f
        private set

    /** Learned background level in the voice band, dBFS (for diagnostics). */
    @Volatile
    var noiseFloorDb: Float = SILENCE_DB
        private set

    /** Voice-band level of the latest frame, dBFS (for diagnostics). */
    @Volatile
    var levelDb: Float = SILENCE_DB
        private set

    /** Capture thread: whether the latest frame had a pitch (its period and strength), and the level it had to reach. */
    var lastVoiced: Boolean = false
        private set
    var lastPitchLag: Int = 0
        private set
    var lastPitchStrength: Float = 0f
        private set
    var lastPitchHeld: Boolean = false
        private set
    var lastOpenDb: Float = SILENCE_DB
        private set

    /** Whether the latest frame counts as speech (before the delay; for diagnostics). */
    @Volatile
    var speaking: Boolean = false
        private set

    private val highPass = Biquad.highPass(BAND_LOW_HZ, sampleRate)
    private val lowPass = Biquad.lowPass(BAND_HIGH_HZ, sampleRate)
    private val hfHighPass = Biquad.highPass(HF_CUTOFF_HZ, sampleRate)
    private var narrowbandCount = 0
    private var widebandCount = 0
    private val isNarrowband: Boolean
        get() = narrowbandCount >= NARROWBAND_MIN_FRAMES && narrowbandCount > widebandCount * 2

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
    private val recentLevels = FloatArray(ONSET_FRAMES)
    private var previousLag = 0
    private var lagBeforePrevious = 0
    private val nacfByLag = FloatArray(maxLag + 2)

    // Delay line: lookAheadFrames + 1 frames, each with its verdict.
    private var lookAheadFrames = DELAY_FRAMES
    private var delayed = Array(DELAY_FRAMES + 1) { ShortArray(frameSamples) }
    private var delayedSpeech = BooleanArray(DELAY_FRAMES + 1)
    private var head = 0

    /** How late [process] hands each frame back, in frames. */
    val lookAhead: Int get() = lookAheadFrames

    /**
     * Sets how late each frame is handed back: [DELAY_FRAMES] (60 ms) by default; a Two-way ride uses
     * [TWO_WAY_LOOK_AHEAD_FRAMES] (100 ms) so a soft word start goes out too. Every frame in the line
     * when speech is confirmed is sent, so a longer line is a longer lead-in. At least [ONSET_FRAMES].
     * Resizes the line (empty); call from the capture thread between frames, once per ride.
     */
    fun setLookAhead(frames: Int) {
        val n = frames.coerceAtLeast(ONSET_FRAMES)
        if (n == lookAheadFrames) return
        lookAheadFrames = n
        delayed = Array(n + 1) { ShortArray(frameSamples) }
        delayedSpeech = BooleanArray(n + 1)
        head = 0
    }

    /** The live readings, for the diagnostics drawer (any thread). */
    fun reading(): SpeechReading = SpeechReading(noiseFloorDb, levelDb, speaking)

    /** Forget everything: call when the mic (re)opens, since a new mic has a new floor. */
    fun reset() {
        highPass.reset()
        lowPass.reset()
        hfHighPass.reset()
        narrowbandCount = 0
        widebandCount = 0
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
        recentLevels.fill(0f)
        model?.reset()
        lastModelProbability = 0f
        previousLag = 0
        lagBeforePrevious = 0
        delayed.forEach { it.fill(0) }
        delayedSpeech.fill(false)
        head = 0
        noiseFloorDb = SILENCE_DB
        levelDb = SILENCE_DB
        speaking = false
    }

    /**
     * Takes one frame of mic audio in [input] and writes the frame from [lookAhead] frames ago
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

        val lag = if (voiced) lastPitchLag else 0
        lastPitchHeld = pitchHeld(lag)
        var voiceModel = model
        val probability = if (voiceModel != null) {
            try {
                voiceModel.feed(input, frameSamples)
                voiceModel.speechProbability
            } catch (t: Throwable) {
                com.riderlink.intercom.AppLog.w("Speech model failed; falling back to pitch rules: ${t.message}")
                model = null
                voiceModel = null
                0f
            }
        } else {
            0f
        }
        lastModelProbability = probability
        var isSpeech: Boolean
        if (open) {
            // Only the voice going on keeps it open: loud, and the model (or the held pitch) says voice.
            val narrowbandHold = isNarrowband && (pitchHeld(lag) || level >= floor + s.marginDb + NARROWBAND_HOLD_BOOST_DB)
            val carriesOn = level >= openDb - HOLD_DB &&
                (if (voiceModel != null) probability >= MODEL_HOLD || narrowbandHold else pitchHeld(lag))
            if (carriesOn) {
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
                recentLevels[candidateRun % ONSET_FRAMES] = level
                candidateRun++
            } else {
                candidateRun = 0
            }
            val narrowbandOn = isNarrowband && (
                (pitchHeld(lag) && stillGoing(level)) ||
                    (candidateRun >= NARROWBAND_SNR_ONSET_FRAMES && level >= floor + s.marginDb + NARROWBAND_SNR_BOOST_DB)
                )
            isSpeech = candidateRun >= ONSET_FRAMES &&
                (if (voiceModel != null) probability >= MODEL_ON || narrowbandOn else pitchHeld(lag) && stillGoing(level))
            if (isSpeech) {
                open = true
                hangover = HANGOVER_FRAMES
                candidateRun = 0
                // The frames that confirmed it are speech too: they're still in the delay line.
                for (back in 1..lookAheadFrames) delayedSpeech[(head - back + delayed.size) % delayed.size] = true
            }
        }
        speaking = open
        lagBeforePrevious = previousLag
        previousLag = lag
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
        var hfSumSq = 0.0
        var pair = 0f
        for (i in 0 until frameSamples) {
            val raw = input[i].toFloat()
            val y = lowPass.next(highPass.next(raw))
            val hf = hfHighPass.next(raw)
            sumSq += (y * y).toDouble()
            hfSumSq += (hf * hf).toDouble()
            if (i % 2 == 0) {
                pair = y
            } else {
                pitch[half + i / 2] = (pair + y) * 0.5f
            }
        }
        val meanSquare = sumSq / frameSamples / FULL_SCALE_SQ
        val db = (10.0 * log10(meanSquare + 1e-12)).toFloat()
        if (db >= -40f && sumSq > 0.0) {
            val hfRatio = hfSumSq / sumSq
            if (hfRatio < NARROWBAND_HF_RATIO) narrowbandCount++ else widebandCount++
        }
        levelDb = db
        return db
    }

    /** Whether this frame and the two before it all have the same pitch. */
    private fun pitchHeld(lag: Int): Boolean = samePitch(lag, previousLag) && samePitch(previousLag, lagBeforePrevious)

    /** Whether the sound is still going at [level], not falling away from its onset like a tap. */
    private fun stillGoing(level: Float): Boolean {
        var loudest = -Float.MAX_VALUE
        for (l in recentLevels) if (l > loudest) loudest = l
        return level >= loudest - STILL_GOING_DB
    }

    /**
     * Whether the current frame has a pitch: a strong normalised autocorrelation that peaks inside
     * 70–400 Hz. A best value at the edge of the range isn't a pitch, just sound above or below it.
     */
    private fun isVoiced(): Boolean {
        lastPitchLag = 0
        lastPitchStrength = 0f
        var energy = 0.0
        for (n in half until 2 * half) energy += (pitch[n] * pitch[n]).toDouble()
        if (energy <= MIN_PITCH_ENERGY) return false
        for (lag in minLag..maxLag) {
            var corr = 0.0
            var lagEnergy = 0.0
            for (n in half until 2 * half) {
                val past = pitch[n - lag]
                corr += (pitch[n] * past).toDouble()
                lagEnergy += (past * past).toDouble()
            }
            nacfByLag[lag] = if (corr > 0.0 && lagEnergy > MIN_PITCH_ENERGY) (corr / sqrt(energy * lagEnergy)).toFloat() else 0f
        }
        var best = 0f
        var bestLag = 0
        for (lag in minLag + 1 until maxLag) {
            val v = nacfByLag[lag]
            if (v > best && v >= nacfByLag[lag - 1] && v >= nacfByLag[lag + 1]) {
                best = v
                bestLag = lag
            }
        }
        lastPitchLag = bestLag
        lastPitchStrength = best
        return bestLag > 0 && best >= VOICED_NACF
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

        /** [process] hands each frame back this late (60 ms), so a confirmed word starts whole. */
        const val DELAY_FRAMES = ONSET_FRAMES

        /** A Two-way ride's look-ahead (100 ms): two more frames of lead-in before the word (road test: first words cut). */
        const val TWO_WAY_LOOK_AHEAD_FRAMES = 5

        /** Speaking lasts this long after the voice drops away (15 x 20 ms = 300 ms). */
        const val HANGOVER_FRAMES = 15

        /** For the first second after the mic opens, sound must reach this level (dBFS). */
        const val LEARN_FRAMES = 50
        const val LEARN_LEVEL_DB = -38f

        const val SILENCE_DB = -120f

        private const val BAND_LOW_HZ = 300
        private const val BAND_HIGH_HZ = 3400
        private const val HF_CUTOFF_HZ = 4000
        private const val NARROWBAND_HF_RATIO = 0.005
        private const val NARROWBAND_MIN_FRAMES = 3
        private const val NARROWBAND_SNR_ONSET_FRAMES = 4
        private const val NARROWBAND_SNR_BOOST_DB = 6f
        private const val NARROWBAND_HOLD_BOOST_DB = 4f
        private const val MIN_PITCH_HZ = 70
        private const val MAX_PITCH_HZ = 400
        private const val VOICED_NACF = 0.45f

        /** With a model: it must be at least this sure of a voice to start speech, and this to keep it. */
        const val MODEL_ON = 0.5f
        const val MODEL_HOLD = 0.35f

        /** A voice's pitch moves less than this from one 20 ms frame to the next. */
        private const val SAME_PITCH_TOLERANCE = 0.10f

        /** When speech is confirmed, the sound is within this of its loudest onset frame; a tap isn't. */
        private const val STILL_GOING_DB = 6f

        /** Below this (in squared half-rate samples) a frame is too quiet to judge its pitch. */
        private const val MIN_PITCH_ENERGY = 1e-3

        /** Whether two pitch periods (in half-rate samples; 0 = no pitch) are the same pitch. */
        internal fun samePitch(a: Int, b: Int): Boolean =
            a > 0 && b > 0 && kotlin.math.abs(a - b) <= SAME_PITCH_TOLERANCE * maxOf(a, b)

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
 * how many frames were loud enough, had a pitch, held it from the two frames before, and counted as
 * speech. Reused; capture thread only.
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
    var heldFrames = 0
        private set
    var maxModelProbability = 0f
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
        if (detector.lastPitchHeld) heldFrames++
        if (detector.lastModelProbability > maxModelProbability) maxModelProbability = detector.lastModelProbability
        if (verdict) speechFrames++
        floorDb = detector.noiseFloorDb
        openDb = detector.lastOpenDb
        return ++frames == FRAMES
    }

    private fun clear() {
        maxLevelDb = SpeechDetector.SILENCE_DB
        loudFrames = 0
        voicedFrames = 0
        heldFrames = 0
        maxModelProbability = 0f
        speechFrames = 0
        frames = 0
    }

    override fun toString(): String = String.format(
        java.util.Locale.US,
        "floor %.1f open %.1f max %.1f dBFS | loud %d voiced %d held %d voice %.2f speech %d of %d",
        floorDb, openDb, maxLevelDb, loudFrames, voicedFrames, heldFrames, maxModelProbability, speechFrames, FRAMES
    )

    companion object {
        const val FRAMES = 25
    }
}
