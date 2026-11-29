package com.riderlink.intercom.ride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A Peer that loses the Host retries on a backoff, and ends the ride after 10 minutes without it. */
class LinkLostRetryTest {

    private val scheduler = FakeScheduler()
    private val hotspot = FakeHotspotFormer()
    private val joiner = FakeWifiJoiner()
    private val android = FakeGateway(LinkKind.ANDROID, port = 49152)
    private val dialer = FakeDialer()

    private val ride = Ride(
        scheduler = scheduler,
        hotspotFormer = hotspot,
        wifiJoiner = joiner,
        sharedWifi = FakeSharedWifi(),
        androidGateway = android,
        safariGateway = null,
        hostDialer = dialer,
        voiceReceiver = RecordingVoiceReceiver(),
        newSessionToken = { 1111 }
    )

    private val state get() = ride.state.value

    private val invitation = PairingInvitation(
        wifi = WifiCredentials("DIRECT-rl", "secret12"),
        hostIp = "192.168.49.1",
        port = 49152,
        sessionToken = 1234
    )

    private fun drain() = scheduler.runUntilIdle()

    private fun peerRidingThenLosesTheHost() {
        ride.join(invitation, JoinVia.INVITATION_WIFI); drain()
        joiner.events!!.onJoined(JoinedNetwork("192.168.49.1", FakeBoundNetwork)); drain()
        dialer.linkUp(); drain()
        assertEquals(RidePhase.Riding, state.phase)
        joiner.events!!.onLost(); drain()
        assertTrue(state.phase is RidePhase.NetworkLost)
    }

    /** The retry that just started couldn't find the Host's Wi-Fi. */
    private fun attemptFails() {
        assertTrue(state.phase is RidePhase.JoiningNetwork)
        joiner.events!!.onFailed("Could not connect"); drain()
        assertTrue(state.phase is RidePhase.Failed)
    }

    @Test
    fun retriesAfter3_6_12_20_thenEvery30Seconds() {
        peerRidingThenLosesTheHost()
        val joinsBefore = joiner.joined.size

        for ((n, delay) in listOf(3_000L, 6_000L, 12_000L, 20_000L, 30_000L, 30_000L).withIndex()) {
            scheduler.advanceBy(delay - 1)
            assertEquals("no retry yet before attempt ${n + 1}", joinsBefore + n, joiner.joined.size)
            scheduler.advanceBy(1)
            assertEquals("retry ${n + 1} after $delay ms", joinsBefore + n + 1, joiner.joined.size)
            assertEquals(invitation.wifi, joiner.joined.last())
            attemptFails()
        }
    }

    @Test
    fun aRetryThatLosesTheWifiAgain_stillBacksOff() {
        peerRidingThenLosesTheHost()
        scheduler.advanceBy(3_000)
        assertEquals(2, joiner.joined.size)

        joiner.events!!.onLost(); drain() // joined, then lost again
        scheduler.advanceBy(5_999)
        assertEquals(2, joiner.joined.size)
        scheduler.advanceBy(1)
        assertEquals(3, joiner.joined.size)
    }

    @Test
    fun relinking_stopsTheRetries_andTheGivingUp() {
        peerRidingThenLosesTheHost()
        scheduler.advanceBy(3_000)
        joiner.events!!.onJoined(JoinedNetwork("192.168.49.1", FakeBoundNetwork)); drain()
        dialer.linkUp(); drain()
        assertEquals(RidePhase.Riding, state.phase)
        val joins = joiner.joined.size

        scheduler.advanceBy(LinkLostRetry.GIVE_UP_AFTER_MS * 2)

        assertEquals(RidePhase.Riding, state.phase)
        assertEquals(joins, joiner.joined.size)
    }

    @Test
    fun aLaterLoss_startsAFreshBackoffAndAFreshTenMinutes() {
        peerRidingThenLosesTheHost()
        scheduler.advanceBy(9 * 60_000L) // the 3 s retry is still joining
        joiner.events!!.onJoined(JoinedNetwork("192.168.49.1", FakeBoundNetwork)); drain()
        dialer.linkUp(); drain()
        assertEquals(RidePhase.Riding, state.phase)

        joiner.events!!.onLost(); drain()
        val joins = joiner.joined.size
        scheduler.advanceBy(3_000)
        assertEquals(joins + 1, joiner.joined.size)

        scheduler.advanceBy(LinkLostRetry.GIVE_UP_AFTER_MS - 3_000 - 1)
        assertTrue(state.phase !is RidePhase.Idle)
        scheduler.advanceBy(1)
        assertEquals(RideOutcome.GaveUpAfterLinkLost, state.lastOutcome)
    }

    @Test
    fun afterTenMinutesWithoutTheHost_theRideEnds() {
        peerRidingThenLosesTheHost()
        val hangUps = dialer.hangUpCount

        scheduler.advanceBy(LinkLostRetry.GIVE_UP_AFTER_MS - 1)
        assertTrue(state.phase !is RidePhase.Idle)

        scheduler.advanceBy(1)
        assertEquals(RidePhase.Idle, state.phase)
        assertEquals(RideOutcome.GaveUpAfterLinkLost, state.lastOutcome)
        assertTrue(dialer.hangUpCount > hangUps)
        assertTrue(joiner.stopCount >= 1)

        val joins = joiner.joined.size
        scheduler.advanceBy(LinkLostRetry.GIVE_UP_AFTER_MS)
        assertEquals("no retries once the ride is over", joins, joiner.joined.size)
    }

    @Test
    fun givingUpWhileARetryIsStillJoining_endsTheRideToo() {
        peerRidingThenLosesTheHost()
        scheduler.advanceBy(3_000)
        assertTrue(state.phase is RidePhase.JoiningNetwork) // and it never gets anywhere
        val stops = joiner.stopCount

        scheduler.advanceBy(LinkLostRetry.GIVE_UP_AFTER_MS - 3_000)

        assertEquals(RidePhase.Idle, state.phase)
        assertEquals(RideOutcome.GaveUpAfterLinkLost, state.lastOutcome)
        assertTrue(joiner.stopCount > stops)
    }

    @Test
    fun endingTheRideByHand_stopsTheRetries() {
        peerRidingThenLosesTheHost()
        ride.end(); drain()
        assertEquals(RidePhase.Idle, state.phase)
        val joins = joiner.joined.size

        scheduler.advanceBy(LinkLostRetry.GIVE_UP_AFTER_MS * 2)

        assertEquals(joins, joiner.joined.size)
        assertTrue(state.lastOutcome is RideOutcome.Failed) // what End ride after Network lost always said
    }

    @Test
    fun tappingRetry_replacesThePendingRetry() {
        peerRidingThenLosesTheHost()
        scheduler.advanceBy(1_000)
        ride.retry(); drain()
        assertEquals(2, joiner.joined.size)

        scheduler.advanceBy(2_000) // when the automatic one was due
        assertEquals(2, joiner.joined.size)

        attemptFails()
        scheduler.advanceBy(6_000)
        assertEquals(3, joiner.joined.size)
    }

    @Test
    fun aFirstJoinThatFails_isNotRetriedAutomatically() {
        ride.join(invitation, JoinVia.INVITATION_WIFI); drain()
        joiner.events!!.onFailed("Could not connect"); drain()

        scheduler.advanceBy(LinkLostRetry.GIVE_UP_AFTER_MS * 2)

        assertEquals(1, joiner.joined.size)
        assertTrue(state.phase is RidePhase.Failed)
    }

    @Test
    fun theHost_neverRetriesByItself() {
        ride.host(NetworkKind.HOTSPOT); drain()
        hotspot.ready(); drain()
        android.linkUp(); drain()
        hotspot.lose(); drain()
        assertTrue(state.phase is RidePhase.NetworkLost)

        scheduler.advanceBy(LinkLostRetry.GIVE_UP_AFTER_MS * 2)

        assertEquals(1, hotspot.startCount)
        assertTrue(state.phase is RidePhase.NetworkLost)
        assertEquals(RideRole.HOST, state.role)
    }
}
