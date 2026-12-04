package com.riderlink.intercom.record

import java.io.File
import java.io.RandomAccessFile

/**
 * Writes 16-bit mono PCM as a series of WAV files, `<prefix>-0001.wav`, `<prefix>-0002.wav`, …,
 * each [chunkSamples] long, and stops for good after [maxSamples] in all (the ride's cap). Each
 * file's header is fixed up when it closes, so a file cut short by a crash is still readable
 * (its header just says 0 length; most tools read on anyway).
 * Writer thread only.
 */
class WavChunkWriter(
    private val dir: File,
    private val prefix: String,
    private val sampleRate: Int,
    private val chunkSamples: Int,
    private val maxSamples: Long
) {
    private var file: RandomAccessFile? = null
    private var index = 0
    private var inChunk = 0
    private var total = 0L
    private val bytes = ByteArray(4096)

    /** True once [maxSamples] were written; later audio is ignored. */
    var full = false
        private set

    val samplesWritten: Long get() = total

    fun write(pcm: ShortArray, count: Int) {
        var off = 0
        while (off < count && !full) {
            if (file == null) open()
            val room = minOf(chunkSamples - inChunk, (maxSamples - total).toInt().coerceAtLeast(0))
            val n = minOf(count - off, room, bytes.size / 2)
            for (i in 0 until n) {
                val s = pcm[off + i].toInt()
                bytes[2 * i] = s.toByte()
                bytes[2 * i + 1] = (s shr 8).toByte()
            }
            file!!.write(bytes, 0, 2 * n)
            off += n; inChunk += n; total += n
            if (total >= maxSamples) { closeChunk(); full = true }
            else if (inChunk >= chunkSamples) closeChunk()
        }
    }

    fun close() = closeChunk()

    private fun open() {
        index++
        inChunk = 0
        val f = RandomAccessFile(File(dir, "%s-%04d.wav".format(prefix, index)), "rw")
        try {
            f.setLength(0)
            f.write(header(0))
            file = f
        } catch (e: Exception) {
            runCatching { f.close() }
            throw e
        }
    }

    private fun closeChunk() {
        val f = file ?: return
        file = null
        runCatching {
            f.seek(0)
            f.write(header(inChunk))
        }
        runCatching { f.close() }
    }

    private fun header(samples: Int): ByteArray {
        val dataBytes = samples * 2
        val h = ByteArray(44)
        fun str(at: Int, s: String) = s.forEachIndexed { i, c -> h[at + i] = c.code.toByte() }
        fun int(at: Int, v: Int) { for (i in 0 until 4) h[at + i] = (v shr (8 * i)).toByte() }
        fun short(at: Int, v: Int) { h[at] = v.toByte(); h[at + 1] = (v shr 8).toByte() }
        str(0, "RIFF"); int(4, 36 + dataBytes); str(8, "WAVE")
        str(12, "fmt "); int(16, 16); short(20, 1); short(22, 1)
        int(24, sampleRate); int(28, sampleRate * 2); short(32, 2); short(34, 16)
        str(36, "data"); int(40, dataBytes)
        return h
    }
}
