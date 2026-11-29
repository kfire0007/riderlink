package com.riderlink.intercom.protocol

/**
 * MUSIC_PREF payload (after the control code byte): `[muted:1][volume0to100:1][onSpeaker:1][recording:1]`.
 * [onSpeaker] (v0.3+, docs/adr/0004) says the Peer plays through its speaker, so its voice mustn't
 * duck the music; older Hosts read only the first two bytes, and a two-byte one means a headset.
 * [recording] (ride logger, ticket 21) says the Peer is recording the ride, so the Roster can say so;
 * older Hosts ignore the fourth byte, and a shorter payload means not recording.
 * A Peer sends it to its Host when it links, whenever its rider changes level, and again every few
 * seconds, because it travels over UDP and a lost one would otherwise stick until the next change.
 */
data class MusicPref(val muted: Boolean, val volume: Int, val onSpeaker: Boolean = false, val recording: Boolean = false) {

    fun encode(): ByteArray =
        byteArrayOf(if (muted) 1 else 0, volume.coerceIn(0, 100).toByte(), if (onSpeaker) 1 else 0, if (recording) 1 else 0)

    companion object {
        /** The two bytes every version sends; v0.3+ adds the on-speaker byte. */
        const val PAYLOAD_SIZE = 2

        /** Reads a MUSIC_PREF payload at [offset]; null if fewer than [PAYLOAD_SIZE] bytes. */
        fun decode(bytes: ByteArray, offset: Int, length: Int): MusicPref? {
            if (length < PAYLOAD_SIZE || offset < 0 || offset + PAYLOAD_SIZE > bytes.size) return null
            val hasSpeakerByte = length > PAYLOAD_SIZE && offset + PAYLOAD_SIZE < bytes.size
            return MusicPref(
                muted = bytes[offset].toInt() != 0,
                volume = (bytes[offset + 1].toInt() and 0xFF).coerceIn(0, 100),
                onSpeaker = hasSpeakerByte && bytes[offset + PAYLOAD_SIZE].toInt() != 0,
                recording = length > PAYLOAD_SIZE + 1 && offset + PAYLOAD_SIZE + 1 < bytes.size &&
                    bytes[offset + PAYLOAD_SIZE + 1].toInt() != 0
            )
        }
    }
}
