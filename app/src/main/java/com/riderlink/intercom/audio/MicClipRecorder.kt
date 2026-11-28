package com.riderlink.intercom.audio

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Debug builds only: keeps the last [seconds] of raw mic audio (before the speech detector), so a
 * field test can save exactly what the mic heard as a WAV and replay it in unit tests. The capture
 * thread calls [add]; [writeWav] may run on any thread.
 */
class MicClipRecorder(seconds: Int = 20, private val sampleRate: Int = AudioConfig.SAMPLE_RATE_HZ) {
    private val ring = ShortArray(seconds * sampleRate)
    private var writePos = 0
    private var filled = 0
    private val lock = Any()

    fun add(frame: ShortArray, count: Int = frame.size) = synchronized(lock) {
        for (i in 0 until count) {
            ring[writePos] = frame[i]
            writePos = (writePos + 1) % ring.size
        }
        filled = minOf(ring.size, filled + count)
    }

    /** Writes what's buffered, oldest first, as 16-bit mono PCM WAV. */
    fun writeWav(file: File) {
        val samples: ShortArray
        synchronized(lock) {
            samples = ShortArray(filled)
            val start = (writePos - filled + ring.size) % ring.size
            for (i in 0 until filled) samples[i] = ring[(start + i) % ring.size]
        }
        val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { data.putShort(it) }
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + samples.size * 2); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(sampleRate)
            putInt(sampleRate * 2); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(samples.size * 2)
        }
        FileOutputStream(file).use {
            it.write(header.array())
            it.write(data.array())
        }
    }
}
