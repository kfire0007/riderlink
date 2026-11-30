package com.riderlink.intercom.ride

import com.riderlink.intercom.protocol.MusicCommand
import com.riderlink.intercom.protocol.RosterEntry
import com.riderlink.intercom.protocol.RosterSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Riders' buttons on the Host's group music, when the Host allows it. */
class RideMusicControlTest {

    private val scheduler = FakeScheduler()
    private val hotspot = FakeHotspotFormer()
    private val android = MusicGateway()
    private val dialer = MusicDialer()
    private val remote = FakeMusicRemote()
    private val logLines = mutableListOf<String>()

    private val ride = Ride(
        scheduler = scheduler,
        hotspotFormer = hotspot,
        wifiJoiner = FakeWifiJoiner(),
        sharedWifi = FakeSharedWifi(),
        androidGateway = android,
        safariGateway = null,
        hostDialer = dialer,
        voiceReceiver = RecordingVoiceReceiver(),
        hostRiderName = { "Kenneth" },
        newSessionToken = { 1234 },
        log = { logLines += it },
        nowMs = { scheduler.nowMs }
    )

    private val state get() = ride.state.value
    private fun drain() = scheduler.runUntilIdle()

    private fun hostWith(vararg riders: Pair<Int, String>): List<MusicLink> {
        ride.attachMusicRemote(remote); drain()
        ride.host(NetworkKind.HOTSPOT); drain()
        hotspot.ready(); drain()
        return riders.map { (id, name) -> android.riderJoins(id, name).also { drain() } }
    }

    // --- Host ------------------------------------------------------------------------------

    @Test
    fun theSwitchIsOffByDefault_soARidersButtonIsIgnored() {
        val (ana) = hostWith(1 to "Ana")
        assertFalse(state.musicControlAllowed)
        assertFalse(ana.rostersSent.last().musicControlAllowed)

        android.press(ana, MusicCommand.NEXT); drain()
        assertTrue(remote.commands.isEmpty())
    }

    @Test
    fun onceAllowed_aRidersButtonsReachThePlayer_andTheRosterSaysSo() {
        val (ana) = hostWith(1 to "Ana")
        ride.setMusicControlAllowed(true); drain()

        assertTrue(state.musicControlAllowed)
        assertEquals(listOf(true), remote.saved)
        assertTrue("the next roster tells the riders", ana.rostersSent.last().musicControlAllowed)

        android.press(ana, MusicCommand.PLAY_PAUSE); drain()
        android.press(ana, MusicCommand.NEXT); drain()
        android.press(ana, MusicCommand.PREVIOUS); drain()
        assertEquals(listOf(MusicCommand.PLAY_PAUSE, MusicCommand.NEXT, MusicCommand.PREVIOUS), remote.commands)
        assertTrue(logLines.any { "Rider 1 'Ana' pressed NEXT" in it })
    }

    @Test
    fun turningItOffAgain_stopsTheButtons_andTellsTheRiders() {
        val (ana) = hostWith(1 to "Ana")
        ride.setMusicControlAllowed(true); drain()
        ride.setMusicControlAllowed(false); drain()

        assertFalse(state.musicControlAllowed)
        assertFalse(ana.rostersSent.last().musicControlAllowed)
        assertEquals(listOf(true, false), remote.saved)
        android.press(ana, MusicCommand.NEXT); drain()
        assertTrue(remote.commands.isEmpty())
    }

    @Test
    fun theSavedSwitchIsUsedForTheNextRide() {
        remote.allowed = true
        val (ana) = hostWith(1 to "Ana")
        assertTrue(state.musicControlAllowed)
        assertTrue(ana.rostersSent.last().musicControlAllowed)
        android.press(ana, MusicCommand.PLAY_PAUSE); drain()
        assertEquals(listOf(MusicCommand.PLAY_PAUSE), remote.commands)
    }

    @Test
    fun aStuckButtonIsLimitedToFourASecond_perRider() {
        remote.allowed = true
        val (ana, ben) = hostWith(1 to "Ana", 2 to "Ben")

        repeat(10) { android.press(ana, MusicCommand.NEXT) }; drain()
        assertEquals(Ride.MAX_MUSIC_COMMANDS_PER_WINDOW, remote.commands.size)

        android.press(ben, MusicCommand.PREVIOUS); drain()
        assertEquals("Ana's stuck button doesn't block Ben", MusicCommand.PREVIOUS, remote.commands.last())

        scheduler.advanceBy(Ride.MUSIC_COMMAND_WINDOW_MS / 2)
        android.press(ana, MusicCommand.NEXT); drain()
        assertEquals("still inside Ana's second", 5, remote.commands.size)

        scheduler.advanceBy(Ride.MUSIC_COMMAND_WINDOW_MS / 2)
        android.press(ana, MusicCommand.NEXT); drain()
        assertEquals("a second later Ana may press again", 6, remote.commands.size)
    }

    @Test
    fun aRiderWhoLeft_cantPressButtons() {
        remote.allowed = true
        val (ana) = hostWith(1 to "Ana")
        android.leaves(ana); drain()
        android.press(ana, MusicCommand.NEXT); drain()
        assertTrue(remote.commands.isEmpty())
    }

    @Test
    fun theHostItselfSendsNoMusicCommands() {
        remote.allowed = true
        val (ana) = hostWith(1 to "Ana")
        ride.sendMusicCommand(MusicCommand.NEXT); drain()
        assertTrue(ana.commandsSent.isEmpty())
        assertTrue("the Host's own buttons drive its player directly", remote.commands.isEmpty())
    }

    // --- Peer ------------------------------------------------------------------------------

    private fun joinAsPeer(): MusicLink {
        ride.join(PairingInvitation(null, "192.168.1.20", 49152, 1234), JoinVia.CURRENT_WIFI); drain()
        dialer.linkUp(); drain()
        return dialer.link
    }

    private fun roster(allowed: Boolean) = RosterSync(
        version = 1,
        entries = listOf(RosterEntry(0, "Kenneth", RosterEntry.HOST or RosterEntry.CONNECTED), RosterEntry(1, "Ana", RosterEntry.CONNECTED)),
        musicControlAllowed = allowed
    )

    @Test
    fun aPeerLearnsFromTheRosterThatItMayControlMusic_andSendsItsButtons() {
        val host = joinAsPeer()
        assertFalse("not until the Host says", state.musicControlAllowed)

        dialer.roster(roster(allowed = true), yourId = 1); drain()
        assertTrue(state.musicControlAllowed)

        ride.sendMusicCommand(MusicCommand.PLAY_PAUSE); drain()
        assertEquals(listOf(MusicCommand.PLAY_PAUSE), host.commandsSent)

        dialer.roster(roster(allowed = false), yourId = 1); drain()
        assertFalse(state.musicControlAllowed)
        ride.sendMusicCommand(MusicCommand.NEXT); drain()
        assertEquals("nothing more once the Host says no", listOf(MusicCommand.PLAY_PAUSE), host.commandsSent)
    }

    @Test
    fun aPeerSendsNothingWhileTheHostHasNotAllowedIt() {
        val host = joinAsPeer()
        dialer.roster(roster(allowed = false), yourId = 1); drain()
        ride.sendMusicCommand(MusicCommand.NEXT); drain()
        assertTrue(host.commandsSent.isEmpty())
    }

    // --- Fakes -----------------------------------------------------------------------------

    class FakeMusicRemote : MusicRemote {
        var allowed = false
        val saved = mutableListOf<Boolean>()
        val commands = mutableListOf<MusicCommand>()
        override fun loadAllowed() = allowed
        override fun saveAllowed(allowed: Boolean) {
            saved += allowed
            this.allowed = allowed
        }
        override fun onMusicCommand(command: MusicCommand) {
            commands += command
        }
    }

    class MusicLink(override val riderId: Int = -1, override val riderName: String = "") : PeerLink {
        override val kind = LinkKind.ANDROID
        val rostersSent = mutableListOf<RosterSync>()
        val commandsSent = mutableListOf<MusicCommand>()
        override fun sendRoster(roster: RosterSync) {
            rostersSent += roster
        }
        override fun sendMusicCommand(command: MusicCommand) {
            commandsSent += command
        }
        override fun sendVoice(bytes: ByteArray, offset: Int, length: Int) {}
        override fun sendControl(control: PeerControl) {}
        override fun sayGoodbye() {}
        override fun stats() = LinkStats()
    }

    class MusicGateway : PeerGateway {
        override val kind = LinkKind.ANDROID
        private var events: LinkEvents? = null
        override fun open(sessionToken: Int, events: LinkEvents): Int {
            this.events = events
            return 49152
        }
        override fun close() {}
        fun riderJoins(id: Int, name: String) = MusicLink(id, name).also { events!!.onLinked(it) }
        fun leaves(link: MusicLink) = events!!.onGoodbye(link)
        fun press(link: MusicLink, command: MusicCommand) = events!!.onMusicCommand(link, command)
    }

    class MusicDialer : HostDialer {
        var link = MusicLink()
            private set
        private var events: LinkEvents? = null
        override fun dial(hostIp: String, port: Int, sessionToken: Int, network: BoundNetwork?, events: LinkEvents): PeerLink {
            this.events = events
            link = MusicLink()
            return link
        }
        override fun hangUp() {}
        fun linkUp() = events!!.onLinked(link)
        fun roster(sync: RosterSync, yourId: Int) = events!!.onRoster(link, sync, yourId)
    }
}
