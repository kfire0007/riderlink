package com.riderlink.intercom.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * A learned judge of "is this a voice?" for [SpeechDetector] (docs/adr/0004). Fed 16 kHz mono audio
 * as it comes; [speechProbability] is its latest view, 0 (not a voice) to 1 (a voice).
 */
interface SpeechModel : AutoCloseable {
    /** Feeds [count] samples; runs the model whenever a full window has arrived. Capture thread. */
    fun feed(samples: ShortArray, count: Int)

    /** The probability from the latest window, 0..1. */
    val speechProbability: Float

    /** Forgets the past (a new mic, or after a long silence). */
    fun reset()
}

/**
 * Silero VAD v6.2.3 (MIT, assets/silero) on ONNX Runtime: each [WINDOW] samples (32 ms at 16 kHz),
 * with the [CONTEXT] samples before them, it returns a speech probability and carries a small
 * recurrent state to the next window. One thread at a time; buffers are reused, so a window costs
 * only the runtime's own few small objects.
 */
class SileroSpeechModel(modelBytes: ByteArray) : SpeechModel {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = env.createSession(
        modelBytes,
        OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
        }
    )

    private val pending = FloatArray(WINDOW)
    private var pendingCount = 0
    private val input = FloatBuffer.allocate(CONTEXT + WINDOW)
    private val context = FloatArray(CONTEXT)
    private val state = FloatBuffer.allocate(STATE_SIZE)
    private val sampleRate = LongBuffer.wrap(longArrayOf(SAMPLE_RATE.toLong()))

    @Volatile
    override var speechProbability: Float = 0f
        private set

    override fun feed(samples: ShortArray, count: Int) {
        for (i in 0 until count) {
            pending[pendingCount++] = samples[i] / 32768f
            if (pendingCount == WINDOW) {
                run()
                pendingCount = 0
            }
        }
    }

    private fun run() {
        input.clear()
        input.put(context)
        input.put(pending)
        input.flip()
        state.rewind()
        sampleRate.rewind()
        OnnxTensor.createTensor(env, input, INPUT_SHAPE).use { x ->
            OnnxTensor.createTensor(env, state, STATE_SHAPE).use { h ->
                OnnxTensor.createTensor(env, sampleRate, SR_SHAPE).use { sr ->
                    session.run(mapOf("input" to x, "state" to h, "sr" to sr)).use { out ->
                        speechProbability = (out.get(0) as OnnxTensor).floatBuffer.get(0)
                        val next = (out.get(1) as OnnxTensor).floatBuffer
                        state.clear()
                        state.put(next)
                        state.flip()
                    }
                }
            }
        }
        System.arraycopy(pending, WINDOW - CONTEXT, context, 0, CONTEXT)
    }

    override fun reset() {
        pendingCount = 0
        context.fill(0f)
        state.clear()
        while (state.hasRemaining()) state.put(0f)
        state.flip()
        speechProbability = 0f
    }

    override fun close() {
        session.close()
    }

    init {
        reset()
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val WINDOW = 512
        const val CONTEXT = 64
        private const val STATE_SIZE = 2 * 1 * 128
        private val INPUT_SHAPE = longArrayOf(1, (CONTEXT + WINDOW).toLong())
        private val STATE_SHAPE = longArrayOf(2, 1, 128)
        private val SR_SHAPE = longArrayOf(1)

        /** The model as shipped in the app's assets. */
        const val ASSET_PATH = "silero/silero_vad.onnx"
    }
}
