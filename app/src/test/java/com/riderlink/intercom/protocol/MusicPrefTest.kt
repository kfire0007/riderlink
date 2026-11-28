package com.riderlink.intercom.protocol

import com.riderlink.intercom.music.MusicLevel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MusicPrefTest {

    @Test
    fun encodesMutedThenVolumeThenOnSpeaker() {
        assertArrayEquals(byteArrayOf(0, 66, 0), MusicPref(muted = false, volume = 66).encode())
        assertArrayEquals(byteArrayOf(1, 0, 1), MusicPref(muted = true, volume = 0, onSpeaker = true).encode())
    }

    @Test
    fun aPeerOnItsSpeakerSaysSo_andATwoByteOneFromAnOlderPeerMeansAHeadset() {
        val speaker = MusicPref(muted = false, volume = 33, onSpeaker = true).encode()
        assertEquals(true, MusicPref.decode(speaker, 0, speaker.size)!!.onSpeaker)
        val older = byteArrayOf(0, 33)
        assertEquals(MusicPref(muted = false, volume = 33, onSpeaker = false), MusicPref.decode(older, 0, older.size))
        // The gateway's receive buffer is longer than the packet: only [length] counts.
        val inBigBuffer = byteArrayOf(0, 33, 1, 1)
        assertEquals(false, MusicPref.decode(inBigBuffer, 0, 2)!!.onSpeaker)
    }

    @Test
    fun roundTripsAtAnOffset_asTheGatewayReadsItAfterTheControlCode() {
        val packet = byteArrayOf(9, 9, ControlCode.MUSIC_PREF) + MusicPref(muted = false, volume = 100).encode()
        assertEquals(MusicPref(muted = false, volume = 100), MusicPref.decode(packet, 3, packet.size - 3))
    }

    @Test
    fun aVolumeAbove127ReadsUnsigned_andIsCappedAt100() {
        assertEquals(100, MusicPref.decode(byteArrayOf(0, 200.toByte()), 0, 2)!!.volume)
    }

    @Test
    fun aShortPayloadIsRejected() {
        assertNull(MusicPref.decode(byteArrayOf(0), 0, 1))
        assertNull(MusicPref.decode(byteArrayOf(0, 50), 1, 2))
    }

    @Test
    fun everyMusicLevelSurvivesTheWire() {
        for (level in MusicLevel.entries) {
            val wire = MusicPref(muted = level == MusicLevel.OFF, volume = level.wireVolume).encode()
            val back = MusicPref.decode(wire, 0, wire.size)!!
            assertEquals(level, MusicLevel.fromWire(back.muted, back.volume))
        }
    }
}
