package com.riderlink.intercom.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPipelineTest {

    @Test
    fun pcm16CodecRoundTripsBoundarySamples() {
        val codec = Pcm16Codec()
        val input = ShortArray(AudioConfig.SAMPLES_PER_FRAME) { idx ->
            when (idx % 4) {
                0 -> Short.MIN_VALUE
                1 -> Short.MAX_VALUE
                2 -> 0
                else -> -1
            }
        }
        val encoded = ByteArray(AudioConfig.BYTES_PER_FRAME)
        val byteLen = codec.encode(input, AudioConfig.SAMPLES_PER_FRAME, encoded)
        assertEquals(AudioConfig.BYTES_PER_FRAME, byteLen)

        val decoded = ShortArray(AudioConfig.SAMPLES_PER_FRAME)
        val decodedCount = codec.decode(encoded, 0, byteLen, decoded)
        assertEquals(AudioConfig.SAMPLES_PER_FRAME, decodedCount)
        assertArrayEquals(input, decoded)
    }
    // The receive buffer's rules are tested in JitterBufferTest (spec section 4).
}
