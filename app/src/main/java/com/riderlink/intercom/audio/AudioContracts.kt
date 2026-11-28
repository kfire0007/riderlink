package com.riderlink.intercom.audio

object AudioConfig {
    const val SAMPLE_RATE_HZ: Int = 16_000
    const val FRAME_DURATION_MS: Int = 20
    const val SAMPLES_PER_FRAME: Int = 320
    const val BYTES_PER_FRAME: Int = 640
}

interface AudioCodec {
    val codecId: Byte
    fun encode(pcm: ShortArray, sampleCount: Int, outBytes: ByteArray, outOffset: Int = 0): Int
    fun decode(inBytes: ByteArray, inOffset: Int, length: Int, outPcm: ShortArray): Int
}
