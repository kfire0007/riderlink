package com.riderlink.intercom.protocol

/**
 * MUSIC_PREF payload (after the control code byte): `[muted:1][volume0to100:1]`.
 * A Peer sends it to its Host when it links, whenever its rider changes level, and again every few
 * seconds, because it travels over UDP and a lost one would otherwise stick until the next change.
 */
data class MusicPref(val muted: Boolean, val volume: Int) {

    fun encode(): ByteArray = byteArrayOf(if (muted) 1 else 0, volume.coerceIn(0, 100).toByte())

    companion object {
        const val PAYLOAD_SIZE = 2

        /** Reads a MUSIC_PREF payload at [offset]; null if fewer than [PAYLOAD_SIZE] bytes. */
        fun decode(bytes: ByteArray, offset: Int, length: Int): MusicPref? {
            if (length < PAYLOAD_SIZE || offset < 0 || offset + PAYLOAD_SIZE > bytes.size) return null
            return MusicPref(
                muted = bytes[offset].toInt() != 0,
                volume = (bytes[offset + 1].toInt() and 0xFF).coerceIn(0, 100)
            )
        }
    }
}
