package com.riderlink.intercom.ride

import com.riderlink.intercom.protocol.RosterEntry
import com.riderlink.intercom.protocol.RosterSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RideRosterTest {

    private val scheduler = FakeScheduler()
    private val hotspot = FakeHotspotFormer()
    private val android = FakeGateway(LinkKind.ANDROID, port = 49152)
    private val safari = FakeGateway(LinkKind.SAFARI, port = 8443)
    private val dialer = FakeDialer()

    private val ride = Ride(
        scheduler = scheduler,
        hotspotFormer = hotspot,
        wifiJoiner = FakeWifiJoiner(),
        sharedWifi = FakeSharedWifi(),
        androidGateway = android,
        safariGateway = safari,
        hostDialer = dialer,
        voiceReceiver = RecordingVoiceReceiver(),
        hostRiderName = { "Kenneth" },
        newSessionToken = { 1234 }
    )

    private val state get() = ride.state.value
    private fun drain() = scheduler.runUntilIdle()

    private fun hostWith(vararg riders: Pair<Int, String>): List<FakeLink> {
        ride.host(NetworkKind.HOTSPOT); drain()
        hotspot.ready(); drain()
        return riders.map { (id, name) -> android.riderJoins(id, name).also { drain() } }
    }

    // --- Host ------------------------------------------------------------------------------

    // --- Two-way rides (ADR 0006) ------------------------------------------------------------

    @Test
    fun aTwoWayRideTakesOneOtherRider_andTurnsTheNextPhoneAway() {
        ride.host(NetworkKind.HOTSPOT, RideKind.TWO_WAY); drain()
        hotspot.ready(); drain()
        assertEquals(RideKind.TWO_WAY, state.kind)
        assertTrue(android.isTwoWay())
        assertTrue("the first phone may join", android.mayAdmit())
        android.riderJoins(1, "Ana"); drain()
        assertFalse("a second Android phone is turned away", android.mayAdmit())
        assertFalse("so is an iPhone", safari.mayAdmit())
        drain()
        assertEquals(2, state.refusedRiders)
    }

    @Test
    fun aTwoWayRiderWhoIsReconnecting_keepsTheirPlace() {
        ride.host(NetworkKind.HOTSPOT, RideKind.TWO_WAY); drain()
        hotspot.ready(); drain()
        val ana = android.riderJoins(1, "Ana"); drain()
        android.riderReconnecting(ana); drain()
        assertFalse("still taken while Ana reconnects", android.mayAdmit())
    }

    @Test
    fun aGroupRideAdmitsAnyone_andIsNotTwoWay() {
        hostWith(1 to "Ana", 2 to "Ben")
        assertEquals(RideKind.GROUP, state.kind)
        assertTrue(android.mayAdmit())
        assertFalse(android.isTwoWay())
    }

    @Test
    fun choosingTheOtherKindStartsANewRide() {
        ride.host(NetworkKind.HOTSPOT, RideKind.TWO_WAY); drain()
        hotspot.ready(); drain()
        ride.host(NetworkKind.HOTSPOT, RideKind.GROUP); drain()
        hotspot.ready(); drain()
        assertEquals(RideKind.GROUP, state.kind)
        ride.host(NetworkKind.HOTSPOT, RideKind.GROUP); drain()
        assertEquals("the same kind again changes nothing", RidePhase.WaitingForPeers, state.phase)
    }

    @Test
    fun aRecordingRiderAndARecordingHostAreMarkedInTheRosterForEveryone() {
        val (ana, ben) = hostWith(1 to "Ana", 2 to "Ben")
        android.musicPref(ana, com.riderlink.intercom.music.MusicLevel.LOW, recording = true); drain()
        assertEquals(listOf(false, true, false), state.roster.map { it.recording })
        assertTrue(ben.rostersSent.last().entries.first { it.name == "Ana" }.has(RosterEntry.RECORDING))

        ride.setRecording(true); drain()
        assertTrue(state.roster.first().recording)
        assertTrue(ben.rostersSent.last().entries.first().has(RosterEntry.RECORDING))

        android.musicPref(ana, com.riderlink.intercom.music.MusicLevel.LOW, recording = false); drain()
        assertEquals(listOf(true, false, false), state.roster.map { it.recording })
    }

    @Test
    fun theHostsRosterListsItselfAndEveryRiderByName() {
        val (ana, ben) = hostWith(1 to "Ana", 2 to "Ben")

        assertEquals(listOf("Kenneth", "Ana", "Ben"), state.roster.map { it.name })
        assertEquals(listOf(0, 1, 2), state.roster.map { it.riderId })
        assertTrue(state.roster.first().isHost && state.roster.first().isYou)

        val sent = ben.rostersSent.last().entries
        assertEquals(listOf("Kenneth", "Ana", "Ben"), sent.map { it.name })
        assertTrue(sent.first().has(RosterEntry.HOST))
        assertTrue(ana.rostersSent.isNotEmpty())
    }

    @Test
    fun aSafariRiderGetsItsOwnSlotAndName() {
        hostWith(1 to "Ana")
        safari.linkUp(); drain()

        val iphone = state.roster.single { it.isSafari }
        assertEquals(SAFARI_RIDER_ID, iphone.riderId)
        assertEquals("iPhone", iphone.name)
    }

    @Test
    fun anIphoneWhosePageIsHidden_isAway_forEveryone_untilItIsBack() {
        val (ana) = hostWith(1 to "Ana")
        safari.linkUp(); drain()
        safari.control(PeerControl.AWAY); drain()
        assertTrue(state.roster.single { it.isSafari }.away)
        val entry = ana.rostersSent.last().entries.single { it.has(RosterEntry.SAFARI) }
        assertFalse("Away is neither connected nor reconnecting", entry.has(RosterEntry.CONNECTED) || entry.has(RosterEntry.RECONNECTING))
        safari.reconnecting(); drain() // the socket drops while hidden: still Away, never dropped
        assertTrue(state.roster.single { it.isSafari }.away)
        safari.control(PeerControl.BACK); drain()
        assertFalse(state.roster.single { it.isSafari }.away)
    }

    @Test
    fun aPeerReadsAwayFromTheHostsRoster() {
        joinAndLinkForAway()
        dialer.roster(RosterSync(1, listOf(
            RosterEntry(0, "Kenneth", RosterEntry.HOST or RosterEntry.CONNECTED),
            RosterEntry(SAFARI_RIDER_ID, "iPhone", RosterEntry.SAFARI)
        )), yourId = 1); drain()
        assertTrue(state.roster.single { it.isSafari }.away)
    }

    private fun joinAndLinkForAway() {
        ride.join(PairingInvitation(null, "192.168.1.20", 49152, 1234), JoinVia.CURRENT_WIFI); drain()
        dialer.linkUp(); drain()
    }

    @Test
    fun speakingAndCallsShowInTheRoster_andTheChangeIsSentAtOnce() {
        val (ana, _) = hostWith(1 to "Ana", 2 to "Ben")
        val before = ana.rostersSent.size

        ride.reportSpeaking(hostTalking = true, talking = setOf(ana)); drain()
        ride.setOnCall(true); drain()

        assertTrue(state.roster.single { it.isHost }.speaking)
        assertTrue(state.roster.single { it.isHost }.onCall)
        assertTrue(state.roster.single { it.name == "Ana" }.speaking)
        assertFalse(state.roster.single { it.name == "Ben" }.speaking)
        assertTrue(ana.rostersSent.size > before)
        assertTrue(ana.rostersSent.last().entries.single { it.name == "Ana" }.has(RosterEntry.SPEAKING))
    }

    @Test
    fun theRosterIsResentEverySecondEvenWhenNothingChanged() {
        val (ana) = hostWith(1 to "Ana")
        val before = ana.rostersSent.size
        val version = ana.rostersSent.last().version

        scheduler.advanceBy(Ride.STATS_INTERVAL_MS)

        assertEquals(before + 1, ana.rostersSent.size)
        assertEquals(version, ana.rostersSent.last().version)
    }

    @Test
    fun hostMute_takesTheRiderOutOfTheRelay_andShowsInTheRoster() {
        val (ana, ben) = hostWith(1 to "Ana", 2 to "Ben")

        ride.setHostMuted(1, true); drain()
        assertTrue(ride.isHostMuted(ana))
        assertFalse(ride.isHostMuted(ben))
        assertTrue(state.roster.single { it.name == "Ana" }.hostMuted)
        assertTrue(ben.rostersSent.last().entries.single { it.name == "Ana" }.has(RosterEntry.HOST_MUTED))

        ride.setHostMuted(1, false); drain()
        assertFalse(ride.isHostMuted(ana))
    }

    @Test
    fun removingARider_tellsIt_andDropsItFromTheRide() {
        val (ana, ben) = hostWith(1 to "Ana", 2 to "Ben")

        ride.remove(1); drain()

        assertEquals(1, ana.removedCount)
        assertEquals(listOf("Kenneth", "Ben"), state.roster.map { it.name })
        assertEquals(1, state.links.size)
        assertEquals(RidePhase.Riding, state.phase)

        ride.remove(2); drain()
        assertEquals(1, ben.removedCount)
        assertEquals(RidePhase.WaitingForPeers, state.phase)
    }

    @Test
    fun aRiderWhoLeavesIsNoLongerMutedOrListed() {
        val (ana, _) = hostWith(1 to "Ana", 2 to "Ben")
        ride.setHostMuted(1, true); drain()

        android.riderLeaves(ana); drain()

        assertFalse(ride.isHostMuted(ana))
        assertEquals(listOf("Kenneth", "Ben"), state.roster.map { it.name })
    }

    // --- Group music ------------------------------------------------------------------------

    @Test
    fun aRidersMusicLevelReachesTheHostsMixer() {
        val (ana, ben) = hostWith(1 to "Ana", 2 to "Ben")
        assertEquals(com.riderlink.intercom.music.MusicLevel.DEFAULT, ride.musicLevelOf(ana))

        android.musicPref(ana, com.riderlink.intercom.music.MusicLevel.OFF); drain()

        assertEquals(com.riderlink.intercom.music.MusicLevel.OFF, ride.musicLevelOf(ana))
        assertEquals(com.riderlink.intercom.music.MusicLevel.DEFAULT, ride.musicLevelOf(ben))
    }

    @Test
    fun aRiderOnItsSpeaker_doesNotDuckTheMusic_untilItPutsAHeadsetOn() {
        val (ana, ben) = hostWith(1 to "Ana", 2 to "Ben")
        assertTrue(ride.ducksMusic(ana))

        android.musicPref(ana, com.riderlink.intercom.music.MusicLevel.LOW, onSpeaker = true); drain()
        assertFalse(ride.ducksMusic(ana))
        assertTrue(ride.ducksMusic(ben))

        android.musicPref(ana, com.riderlink.intercom.music.MusicLevel.LOW, onSpeaker = false); drain()
        assertTrue(ride.ducksMusic(ana))
    }

    @Test
    fun nowPlayingShowsForTheHost_andTravelsInTheRoster() {
        val (ana) = hostWith(1 to "Ana")

        ride.setNowPlaying("Highway Song"); drain()

        assertEquals("Highway Song", state.nowPlaying)
        assertEquals("Highway Song", ana.rostersSent.last().nowPlaying)

        ride.setNowPlaying(null); drain()
        assertEquals(null, ana.rostersSent.last().nowPlaying)
    }

    @Test
    fun aPeerSendsItsMusicLevelWhenItLinks_andWhenItChanges() {
        ride.setMusicLevel(com.riderlink.intercom.music.MusicLevel.LOW); drain()
        joinAndLink()
        assertEquals(listOf(com.riderlink.intercom.music.MusicLevel.LOW), dialer.link.musicPrefsSent)

        ride.setMusicLevel(com.riderlink.intercom.music.MusicLevel.FULL); drain()
        assertEquals(com.riderlink.intercom.music.MusicLevel.FULL, dialer.link.musicPrefsSent.last())
        assertEquals(com.riderlink.intercom.music.MusicLevel.FULL, ride.musicLevel.value)
    }

    @Test
    fun aPeerRepeatsItsMusicLevel_soALostPacketHeals() {
        ride.setMusicLevel(com.riderlink.intercom.music.MusicLevel.LOW); drain()
        joinAndLink()
        val afterLink = dialer.link.musicPrefsSent.size
        repeat(Ride.MUSIC_PREF_RESEND_TICKS) { scheduler.advanceBy(Ride.STATS_INTERVAL_MS) }
        assertTrue("resent within ${Ride.MUSIC_PREF_RESEND_TICKS} s", dialer.link.musicPrefsSent.size > afterLink)
        assertEquals(com.riderlink.intercom.music.MusicLevel.LOW, dialer.link.musicPrefsSent.last())
    }

    @Test
    fun aPeerTellsItsHostWhenItGoesOnSpeaker_andWhenItStops() {
        joinAndLink()
        assertEquals(false, dialer.link.onSpeakerSent.last())

        ride.setOnSpeaker(true); drain()
        assertEquals(true, dialer.link.onSpeakerSent.last())
        val sent = dialer.link.onSpeakerSent.size
        ride.setOnSpeaker(true); drain()
        assertEquals("no repeat for no change", sent, dialer.link.onSpeakerSent.size)

        ride.setOnSpeaker(false); drain()
        assertEquals(false, dialer.link.onSpeakerSent.last())
    }

    @Test
    fun aPeerShowsWhatTheHostIsPlaying() {
        joinAndLink()
        dialer.roster(RosterSync(1, listOf(RosterEntry(0, "Kenneth", RosterEntry.HOST)), nowPlaying = "Highway Song"), yourId = 1); drain()
        assertEquals("Highway Song", state.nowPlaying)
    }

    // --- Peer ------------------------------------------------------------------------------

    private fun joinAndLink() {
        ride.join(PairingInvitation(null, "192.168.1.20", 49152, 1234), JoinVia.CURRENT_WIFI); drain()
        dialer.linkUp(); drain()
    }

    @Test
    fun aPeerLearnsFromTheHostThatThisIsATwoWayRide() {
        joinAndLink()
        assertEquals(RideKind.GROUP, state.kind)
        dialer.rideKind(RideKind.TWO_WAY); drain()
        assertEquals(RideKind.TWO_WAY, state.kind)
    }

    @Test
    fun aPeerShowsTheHostsRoster_withItsOwnEntryMarked() {
        joinAndLink()

        dialer.roster(
            RosterSync(
                3,
                listOf(
                    RosterEntry(0, "Kenneth", RosterEntry.HOST or RosterEntry.CONNECTED),
                    RosterEntry(1, "Ana", RosterEntry.CONNECTED or RosterEntry.HOST_MUTED),
                    RosterEntry(2, "Ben", RosterEntry.RECONNECTING)
                )
            ),
            yourId = 1
        ); drain()

        assertEquals(listOf("Kenneth", "Ana", "Ben"), state.roster.map { it.name })
        assertTrue(state.roster.single { it.name == "Ana" }.isYou)
        assertTrue(state.youAreHostMuted)
        assertTrue(state.roster.single { it.name == "Ben" }.reconnecting)
        assertTrue(state.roster.single { it.name == "Kenneth" }.isHost)
    }

    @Test
    fun aPeerRemovedByTheHost_endsItsRide() {
        joinAndLink()

        dialer.removed(); drain()

        assertEquals(RidePhase.Idle, state.phase)
        assertEquals(RideOutcome.RemovedByHost, state.lastOutcome)
    }
}
