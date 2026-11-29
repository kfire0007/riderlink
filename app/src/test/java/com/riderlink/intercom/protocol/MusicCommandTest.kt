package com.riderlink.intercom.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicCommandTest {

    @Test
    fun everyCommandRoundTripsInOneByte() {
        for (command in MusicCommand.entries) {
            val bytes = command.encode()
            assertEquals(MusicCommand.PAYLOAD_SIZE, bytes.size)
            assertEquals(command, MusicCommand.decode(bytes, 0, bytes.size))
        }
        assertArrayEquals(byteArrayOf(1), MusicCommand.PLAY_PAUSE.encode())
        assertArrayEquals(byteArrayOf(2), MusicCommand.NEXT.encode())
        assertArrayEquals(byteArrayOf(3), MusicCommand.PREVIOUS.encode())
    }

    @Test
    fun decodesAtAnOffset_andIgnoresBytesAfterIt() {
        val packet = byteArrayOf(ControlCode.MUSIC_CMD, 2, 99, 99)
        assertEquals(MusicCommand.NEXT, MusicCommand.decode(packet, 1, packet.size - 1))
    }

    @Test
    fun anEmptyOrUnknownCommandIsIgnored() {
        assertNull(MusicCommand.decode(ByteArray(0), 0, 0))
        assertNull(MusicCommand.decode(byteArrayOf(0), 0, 1))
        assertNull(MusicCommand.decode(byteArrayOf(42), 0, 1)) // a newer Peer's command
        assertNull(MusicCommand.decode(byteArrayOf(1), 1, 1))
    }

    @Test
    fun theSafariSpellingIsTheName() {
        assertEquals(MusicCommand.PLAY_PAUSE, MusicCommand.fromName("PLAY_PAUSE"))
        assertNull(MusicCommand.fromName("STOP"))
    }

    @Test
    fun theControlCodeIsNew() {
        val others = listOf(
            ControlCode.PEER_ON_CALL, ControlCode.PEER_CALL_ENDED, ControlCode.GOODBYE, ControlCode.JOIN_REQ,
            ControlCode.JOIN_ACK, ControlCode.ROSTER_SYNC, ControlCode.HOST_KICK_PEER, ControlCode.MUSIC_PREF,
            0x13.toByte() // HOST_MUTE_PEER in the Phase 2 spec
        )
        assertFalse(ControlCode.MUSIC_CMD in others)
    }

    // --- The Roster's "riders may control music" flag ---------------------------------------

    private val host = RosterEntry(0, "Kenneth", RosterEntry.HOST or RosterEntry.CONNECTED)

    @Test
    fun theMusicControlFlagRoundTrips_withAndWithoutASong() {
        for (title in listOf(null, "Highway Song")) {
            for (allowed in listOf(false, true)) {
                val roster = RosterSync(3, listOf(host), nowPlaying = title, musicControlAllowed = allowed)
                val bytes = roster.encode()
                assertEquals(roster, RosterSync.decode(bytes, 0, bytes.size))
            }
        }
    }

    @Test
    fun theFlagIsOneByteAfterTheTitle_soOlderPeersReadTheSameRoster() {
        val roster = RosterSync(3, listOf(host), nowPlaying = "Highway Song", musicControlAllowed = true)
        val bytes = roster.encode()
        val withoutFlags = RosterSync(3, listOf(host), nowPlaying = "Highway Song").encode()
        assertEquals(RosterSync.FLAG_MUSIC_CONTROL.toByte(), bytes.last())
        // Everything an older Peer reads is unchanged; it stops after the title.
        assertArrayEquals(withoutFlags.copyOf(withoutFlags.size - 1), bytes.copyOf(bytes.size - 1))
    }

    @Test
    fun anOlderHostsRoster_meansRidersMayNotControlMusic() {
        val bytes = RosterSync(3, listOf(host), nowPlaying = "Highway Song", musicControlAllowed = true).encode()
        val v03 = bytes.copyOf(bytes.size - 1) // title, no flags byte
        val decoded = RosterSync.decode(v03, 0, v03.size)!!
        assertEquals("Highway Song", decoded.nowPlaying)
        assertFalse(decoded.musicControlAllowed)

        val v02 = RosterSync(3, listOf(host)).encode().let { it.copyOf(it.size - 2) } // no title, no flags
        val old = RosterSync.decode(v02, 0, v02.size)!!
        assertNull(old.nowPlaying)
        assertFalse(old.musicControlAllowed)
    }

    @Test
    fun theFlagIsReadAtAnOffset() {
        val payload = RosterSync(9, listOf(host), musicControlAllowed = true).encode()
        val packet = byteArrayOf(ControlCode.ROSTER_SYNC) + payload
        assertTrue(RosterSync.decode(packet, 1, payload.size)!!.musicControlAllowed)
    }
}
