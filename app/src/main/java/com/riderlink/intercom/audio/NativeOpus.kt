package com.riderlink.intercom.audio

/**
 * libopus through JNI (spec B2; `src/main/cpp`). [available] is false where the native library
 * can't load (the desktop JVM in unit tests), and [OpusCodec] then uses Concentus instead.
 */
internal object NativeOpus {
    val available: Boolean = runCatching { System.loadLibrary("riderlink_opus"); version() }.isSuccess

    @JvmStatic external fun encoderCreate(bitrate: Int, complexity: Int, lossPercent: Int): Long
    @JvmStatic external fun encoderSetBitrate(handle: Long, bitrate: Int)
    @JvmStatic external fun encode(handle: Long, pcm: ShortArray, out: ByteArray, outOffset: Int, outCapacity: Int): Int
    @JvmStatic external fun encoderDestroy(handle: Long)
    @JvmStatic external fun decoderCreate(): Long
    @JvmStatic external fun decode(handle: Long, packet: ByteArray?, offset: Int, length: Int, out: ShortArray, fec: Boolean): Int
    @JvmStatic external fun decoderDestroy(handle: Long)
    @JvmStatic external fun version(): String
}
