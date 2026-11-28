package com.riderlink.intercom.protocol

import com.riderlink.intercom.music.MusicLevel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MusicPrefTest {

    @Test
    fun encodesMutedThenVolume() {
        assertArrayEquals(byteArrayOf(0, 66), MusicPref(muted = false, volume = 66).encode())
        assertArrayEquals(byteArrayOf(1, 0), MusicPref(muted = true, volume = 0).encode())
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
