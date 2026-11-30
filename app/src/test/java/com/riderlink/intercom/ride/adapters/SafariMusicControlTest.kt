package com.riderlink.intercom.ride.adapters

import com.riderlink.intercom.music.MusicLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SafariMusicControlTest {

    @Test
    fun theSafariPageSetsItsMusicLevel() {
        for (level in MusicLevel.entries) assertEquals(level, parseMusicLevel("ctrl:music:${level.name}"))
    }

    @Test
    fun otherControlsAndUnknownLevelsAreIgnored() {
        assertNull(parseMusicLevel("ctrl:muted"))
        assertNull(parseMusicLevel("ctrl:music:LOUD"))
        assertNull(parseMusicLevel("ctrl:music:"))
    }
}
