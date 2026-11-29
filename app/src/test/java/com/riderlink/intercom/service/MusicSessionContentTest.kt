package com.riderlink.intercom.service

import com.riderlink.intercom.music.MusicState
import com.riderlink.intercom.ride.RidePhase
import com.riderlink.intercom.ride.RideRole
import com.riderlink.intercom.ride.RideState
import com.riderlink.intercom.ride.RosterRider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MusicSessionContentTest {

    private val hosting = RideState(phase = RidePhase.Riding, role = RideRole.HOST)

    @Test
    fun hostOfALiveRideWithSongs_seesTheCurrentSong() {
        assertEquals(
            MusicSessionContent(title = "Highway", songNumber = 3, songCount = 14, playing = true),
            MusicSessionContent.of(hosting, queueSize = 14, index = 2, currentTitle = "Highway", playing = true)
        )
    }

    @Test
    fun nothingShows_whenIdlePeerOrEmptyQueue() {
        assertNull(MusicSessionContent.of(RideState(), 14, 2, "Highway", true))
        assertNull(MusicSessionContent.of(hosting.copy(phase = RidePhase.Idle), 14, 2, "Highway", true))
        assertNull(MusicSessionContent.of(hosting.copy(role = RideRole.PEER), 14, 2, "Highway", true))
        assertNull(MusicSessionContent.of(hosting.copy(role = null), 14, 2, "Highway", true))
        assertNull(MusicSessionContent.of(hosting, MusicState()))
    }

    @Test
    fun hostWaitingForPeers_alreadyHasTheControls() {
        val waiting = hosting.copy(phase = RidePhase.WaitingForPeers)
        assertEquals(1, MusicSessionContent.of(waiting, 5, 0, "Intro", false)?.songNumber)
    }

    @Test
    fun noCurrentSong_showsTheQueueAndIsNeverPlaying() {
        val content = MusicSessionContent.of(hosting, queueSize = 4, index = -1, currentTitle = null, playing = true)
        assertEquals(MusicSessionContent(title = null, songNumber = 0, songCount = 4, playing = false), content)
    }

    @Test
    fun speakingBadgesAndLinks_leaveTheNotificationAlone() {
        // The Ride's state changes many times a second; only the music decides what is drawn.
        val talking = hosting.copy(
            roster = listOf(RosterRider(0, "Host", isHost = true, isYou = true, speaking = true)),
            nowPlaying = "Highway"
        )
        assertEquals(
            MusicSessionContent.of(hosting, 14, 2, "Highway", true),
            MusicSessionContent.of(talking, 14, 2, "Highway", true)
        )
    }

    @Test
    fun pausingOrSkipping_redrawsIt() {
        val playing = MusicSessionContent.of(hosting, 14, 2, "Highway", true)
        assertEquals(false, MusicSessionContent.of(hosting, 14, 2, "Highway", false)?.playing)
        assertEquals(4, MusicSessionContent.of(hosting, 14, 3, "Coast", true)?.songNumber)
        assertEquals(true, playing?.playing)
    }
}
