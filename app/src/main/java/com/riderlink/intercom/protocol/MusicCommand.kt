package com.riderlink.intercom.protocol

/**
 * A rider's button on the Host's group music player (docs/adr/0003): Play/Pause, Next or Previous.
 *
 * MUSIC_CMD payload (after the control code byte): `[command:1]`, one of the [wire] values below.
 * A Peer sends it only while the Host's Roster says riders may control the music
 * ([RosterSync.musicControlAllowed]); the Host checks again and ignores it otherwise. Older Hosts
 * don't know the code and drop it. The Safari page sends `ctrl:musiccmd:<name>` instead.
 */
enum class MusicCommand(val wire: Byte) {
    PLAY_PAUSE(1),
    NEXT(2),
    PREVIOUS(3);

    fun encode(): ByteArray = byteArrayOf(wire)

    companion object {
        const val PAYLOAD_SIZE = 1

        /** Reads a MUSIC_CMD payload at [offset]; null if empty or an unknown command (a newer Peer's). */
        fun decode(bytes: ByteArray, offset: Int, length: Int): MusicCommand? {
            if (length < PAYLOAD_SIZE || offset < 0 || offset >= bytes.size) return null
            val value = bytes[offset]
            return entries.firstOrNull { it.wire == value }
        }

        /** The Safari page's spelling: the enum name, e.g. `PLAY_PAUSE`. */
        fun fromName(name: String): MusicCommand? = entries.firstOrNull { it.name == name }
    }
}
