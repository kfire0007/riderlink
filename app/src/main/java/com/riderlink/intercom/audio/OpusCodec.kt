package com.riderlink.intercom.audio

import com.riderlink.intercom.protocol.CodecId
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusException
import io.github.jaredmdobson.concentus.OpusSignal
import java.lang.ref.Reference
import java.util.concurrent.atomic.AtomicLong

/**
 * Opus voice for one stream, 16 kHz mono, 20 ms frames.
 *
 * On a phone it runs **libopus** through JNI ([NativeOpus], spec B2: about 20x faster than Concentus
 * on a realme 5, with almost no garbage). Where the native library can't load (the desktop JVM in
 * unit tests) it falls back to **Concentus**, the pure-Java port, with the same settings. Both make
 * standard Opus packets, so either side can decode the other's.
 *
 * Opus keeps state between frames, so use one [OpusCodec] per direction per stream: a Peer has one
 * for its mic and one for the Host's mix; a Host has one per rider for each direction. Not thread
 * safe: confine each instance to the thread that feeds it. Call [close] when done with it, to free
 * the native state (a finalizer frees it too, later, if that's missed).
 *
 * [encode] fails soft: on an encoder error it returns 0 and the caller sends nothing for that frame.
 * [decode] fills silence on a bad packet so the jitter buffer keeps its timing.
 */
class OpusCodec(
    bitrateBps: Int = DEFAULT_BITRATE_BPS,
    private val complexity: Int = DEFAULT_COMPLEXITY,
    /** Tests can force the Concentus path; phones use libopus whenever it loads. */
    useNative: Boolean = NativeOpus.available
) : AudioCodec {
    override val codecId: Byte = CodecId.OPUS

    /** True when this instance runs libopus, false when it runs Concentus. */
    val isNative: Boolean = useNative

    private var bitrate = bitrateBps

    /** Changes the encoder's bitrate from the next frame on (e.g. more bits while music plays). */
    fun setBitrate(bps: Int) {
        bitrate = bps
        if (isNative) {
            val h = nativeEncoder.get()
            if (h != 0L) {
                try {
                    NativeOpus.encoderSetBitrate(h, bps)
                } finally {
                    Reference.reachabilityFence(this)
                }
            }
        } else {
            concentusEncoder.setBitrate(bps)
        }
    }

    // --- libopus ------------------------------------------------------------------------------

    private val nativeEncoder = AtomicLong(0L)
    private val nativeDecoder = AtomicLong(0L)

    private fun encoderHandle(): Long {
        val current = nativeEncoder.get()
        if (current != 0L) return current
        val created = NativeOpus.encoderCreate(bitrate, complexity, EXPECTED_LOSS_PERCENT)
        if (created == 0L) return 0L
        if (!nativeEncoder.compareAndSet(0L, created)) {
            NativeOpus.encoderDestroy(created)
            return nativeEncoder.get()
        }
        return created
    }

    private fun decoderHandle(): Long {
        val current = nativeDecoder.get()
        if (current != 0L) return current
        val created = NativeOpus.decoderCreate()
        if (created == 0L) return 0L
        if (!nativeDecoder.compareAndSet(0L, created)) {
            NativeOpus.decoderDestroy(created)
            return nativeDecoder.get()
        }
        return created
    }

    // --- Concentus (desktop tests, fallback) ---------------------------------------------------

    private val concentusEncoder by lazy {
        OpusEncoder(AudioConfig.SAMPLE_RATE_HZ, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
            setBitrate(bitrate)
            setComplexity(complexity)
            setSignalType(OpusSignal.OPUS_SIGNAL_VOICE)
            // In-band FEC lets a decoder rebuild one lost frame from the next; cheap insurance on bikes.
            setUseInbandFEC(true)
            setPacketLossPercent(EXPECTED_LOSS_PERCENT)
            // We skip silent frames ourselves (the speech detector), so no DTX.
            setUseDTX(false)
        }
    }

    private val concentusDecoder by lazy { OpusDecoder(AudioConfig.SAMPLE_RATE_HZ, 1) }

    // --- AudioCodec ---------------------------------------------------------------------------

    override fun encode(pcm: ShortArray, sampleCount: Int, outBytes: ByteArray, outOffset: Int): Int {
        if (isNative) {
            if (sampleCount != AudioConfig.SAMPLES_PER_FRAME || pcm.size < sampleCount || outOffset !in 0..outBytes.size) return 0
            val h = encoderHandle()
            if (h == 0L) return 0
            return try {
                NativeOpus.encode(h, pcm, outBytes, outOffset, outBytes.size - outOffset).coerceAtLeast(0)
            } finally {
                Reference.reachabilityFence(this)
            }
        }
        return try {
            concentusEncoder.encode(pcm, 0, sampleCount, outBytes, outOffset, outBytes.size - outOffset)
        } catch (_: OpusException) {
            0
        }
    }

    override fun decode(inBytes: ByteArray, inOffset: Int, length: Int, outPcm: ShortArray): Int =
        decodeInto(inBytes, inOffset, length, outPcm, fec = false)

    /**
     * Rebuilds the frame lost just *before* [inBytes] from that packet's in-band FEC (then decode
     * [inBytes] itself as usual on the next tick). Silence if there's nothing to rebuild from.
     */
    fun decodeFec(inBytes: ByteArray, inOffset: Int, length: Int, outPcm: ShortArray): Int =
        decodeInto(inBytes, inOffset, length, outPcm, fec = true)

    /** Opus's own concealment for one lost frame (no packet to go on). */
    fun conceal(outPcm: ShortArray): Int = decodeInto(null, 0, 0, outPcm, fec = false)

    private fun decodeInto(inBytes: ByteArray?, inOffset: Int, length: Int, outPcm: ShortArray, fec: Boolean): Int {
        val n = AudioConfig.SAMPLES_PER_FRAME
        val got = if (isNative) {
            val h = decoderHandle()
            if (h == 0L) {
                -1
            } else {
                try {
                    NativeOpus.decode(h, inBytes, inOffset, length, outPcm, fec)
                } finally {
                    Reference.reachabilityFence(this)
                }
            }
        } else {
            try {
                concentusDecoder.decode(inBytes, inOffset, length, outPcm, 0, n, fec)
            } catch (_: OpusException) {
                -1
            }
        }
        if (got <= 0) {
            outPcm.fill(0, 0, n)
            return n
        }
        return got
    }

    /** Frees the native encoder and decoder. The codec mustn't be used afterwards. */
    fun close() {
        val enc = nativeEncoder.getAndSet(0L)
        if (enc != 0L) NativeOpus.encoderDestroy(enc)
        val dec = nativeDecoder.getAndSet(0L)
        if (dec != 0L) NativeOpus.decoderDestroy(dec)
    }

    @Suppress("ProtectedInFinal", "unused")
    protected fun finalize() = close()

    companion object {
        /** Spec: 24–32 kbps for voice. 24 kbps is ~10x less airtime than PCM16's 256 kbps. */
        const val DEFAULT_BITRATE_BPS = 24_000

        /** A Two-way ride's voice (ADR 0006): one stream each way, so it gets the top of the spec's range. */
        const val TWO_WAY_BITRATE_BPS = 32_000

        /** While group music plays (docs/adr/0003): enough for radio-quality music at 16 kHz. */
        const val MUSIC_BITRATE_BPS = 40_000

        /**
         * 0..10. On a realme 5, complexity barely moves Concentus's cost (encode ~2.1 ms at 0/1, ~2.3 ms
         * at 3; same ~43 B/frame), so 1 takes the cheapest end.
         */
        const val DEFAULT_COMPLEXITY = 1

        const val EXPECTED_LOSS_PERCENT = 10

        /** Comfortably above a 24 kbps 20 ms frame (~60 B) and any Opus frame we'd make. */
        const val MAX_PACKET_BYTES = 400
    }
}
