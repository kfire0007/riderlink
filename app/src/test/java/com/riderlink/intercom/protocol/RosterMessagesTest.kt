package com.riderlink.intercom.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RosterMessagesTest {

    @Test
    fun aLongSongTitleIsCutWithAnEllipsis_andAShortOneIsSentWhole() {
        val long = "Queen - Another One Bites The Dust (Remastered 2011)"
        val sent = RosterSync.decode(RosterSync(1, emptyList(), long).encode().let { it }, 0, RosterSync(1, emptyList(), long).encode().size)!!
        assertTrue(sent.nowPlaying!!.endsWith("…"))
        assertTrue(sent.nowPlaying!!.toByteArray(Charsets.UTF_8).size <= RosterSync.MAX_TITLE_BYTES)
        assertTrue(long.startsWith(sent.nowPlaying!!.dropLast(1)))

        val short = "Queen - Under Pressure"
        assertEquals(short, RosterSync.decode(RosterSync(1, emptyList(), short).encode(), 0, RosterSync(1, emptyList(), short).encode().size)!!.nowPlaying)
    }

    @Test
    fun rosterRoundTrips() {
        val roster = RosterSync(
            version = 4,
            entries = listOf(
                RosterEntry(0, "Rider (Host)", RosterEntry.HOST or RosterEntry.CONNECTED or RosterEntry.SPEAKING),
                RosterEntry(1, "Ana", RosterEntry.CONNECTED or RosterEntry.ON_CALL),
                RosterEntry(2, "Ben", RosterEntry.RECONNECTING or RosterEntry.HOST_MUTED),
                RosterEntry(10, "iPhone", RosterEntry.CONNECTED or RosterEntry.SAFARI)
            )
        )
        val bytes = roster.encode()
        assertEquals(roster, RosterSync.decode(bytes, 0, bytes.size))
    }

    @Test
    fun aFullGroupFitsInOneDatagram() {
        val entries = (0 until RosterSync.MAX_ENTRIES).map { RosterEntry(it, "x".repeat(40), RosterEntry.CONNECTED) }
        val bytes = RosterSync(1, entries).encode()
        assertTrue("roster is ${bytes.size} B", bytes.size < PacketHeader.MAX_DATAGRAM_SIZE - PacketHeader.HEADER_SIZE - 1)
        assertEquals(32, RosterSync.decode(bytes, 0, bytes.size)!!.entries.first().name.length)
    }

    @Test
    fun truncatedRosterIsRejected() {
        val bytes = RosterSync(1, listOf(RosterEntry(1, "Ana", 1))).encode()
        // Cut into the entry's name, not just the optional title and host-flags bytes.
        assertNull(RosterSync.decode(bytes, 0, bytes.size - 3))
    }

    @Test
    fun nowPlayingRidesAlongAtTheEnd_andAnOldRosterStillDecodes() {
        val withMusic = RosterSync(2, listOf(RosterEntry(0, "Kenneth", RosterEntry.HOST)), nowPlaying = "Highway Song")
        val bytes = withMusic.encode()
        assertEquals(withMusic, RosterSync.decode(bytes, 0, bytes.size))

        val old = bytes.copyOf(bytes.size - 1 - "Highway Song".length) // a v0.2 Host sends no title
        assertEquals(null, RosterSync.decode(old, 0, old.size)!!.nowPlaying)
    }

    @Test
    fun aRemovedRiderIsRefused() {
        val ack = JoinAck(JoinAck.REMOVED, CodecId.PCM16_16K, 0)
        val decoded = JoinAck.decode(ack.encode(), 0, 3)!!
        assertTrue(decoded.isRefused)
        assertTrue(decoded.wasRemoved)
    }
}
