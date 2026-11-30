package com.riderlink.intercom.service

import com.riderlink.intercom.ride.LinkKind
import com.riderlink.intercom.network.LinkState
import com.riderlink.intercom.ride.LinkStatus
import com.riderlink.intercom.ride.RideLink
import com.riderlink.intercom.ride.RidePhase
import com.riderlink.intercom.ride.RideState
import com.riderlink.intercom.ride.RosterRider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotificationContentTest {

    private val riding = RideState(
        phase = RidePhase.Riding,
        links = listOf(RideLink(LinkKind.ANDROID, LinkStatus.LINKED)),
        roster = listOf(RosterRider(0, "Host", isHost = true, isYou = false))
    )

    @Test
    fun speakingBadgesAndMusic_leaveTheNotificationAlone() {
        // On the road the Ride's state changed ~50 times a second and each one redrew the notification.
        val talking = riding.copy(
            roster = listOf(RosterRider(0, "Host", isHost = true, isYou = false, speaking = true)),
            nowPlaying = "Song"
        )
        assertEquals(NotificationContent.of(riding, isMuted = false), NotificationContent.of(talking, isMuted = false))
    }

    @Test
    fun linkAndMuteChanges_redrawIt() {
        val base = NotificationContent.of(riding, isMuted = false)
        assertNotEquals(base, NotificationContent.of(riding, isMuted = true))
        val reconnecting = riding.copy(links = listOf(RideLink(LinkKind.ANDROID, LinkStatus.RECONNECTING)))
        assertEquals(LinkState.RECONNECTING, NotificationContent.of(reconnecting, isMuted = false)?.linkState)
    }

    @Test
    fun idleRide_hasNoNotification() {
        assertNull(NotificationContent.of(RideState(), isMuted = false))
    }
}
