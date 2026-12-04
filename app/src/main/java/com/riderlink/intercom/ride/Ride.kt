package com.riderlink.intercom.ride

import com.riderlink.intercom.music.MusicLevel
import com.riderlink.intercom.protocol.MusicCommand
import com.riderlink.intercom.protocol.RosterEntry
import com.riderlink.intercom.protocol.RosterSync
import com.riderlink.intercom.protocol.SessionToken
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * One Ride: pairing, the local network, the links to other phones, and ending.
 *
 * Commands may be called from any thread; they run in order on [scheduler], which is the only
 * place ride state changes. Adapter events hop onto [scheduler] too, and events from anything
 * this Ride has already let go of are dropped. Voice is the exception: [sendVoice] and incoming
 * frames never touch ride state and never wait for the scheduler.
 *
 * See docs/adr/0001 for why this lives at app scope rather than inside the foreground service.
 */
class Ride(
    private val scheduler: RideScheduler,
    private val hotspotFormer: HotspotFormer,
    private val wifiJoiner: WifiJoiner,
    private val sharedWifi: SharedWifi,
    private val androidGateway: PeerGateway,
    private val safariGateway: PeerGateway?,
    private val hostDialer: HostDialer,
    private val voiceReceiver: VoiceReceiver,
    /** This phone's Rider name, for the Host's own roster entry. */
    private val hostRiderName: () -> String = { "Rider" },
    private val newSessionToken: () -> Int = SessionToken::generate,
    initialMusicVolume: Int = DEFAULT_MUSIC_VOLUME,
    private val log: (String) -> Unit = {},
    /** A monotonic clock in ms, for rate-limiting riders' music buttons. */
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private val _state = MutableStateFlow(RideState())
    val state: StateFlow<RideState> = _state.asStateFlow()

    private val _stats = MutableStateFlow(RideStats())
    val stats: StateFlow<RideStats> = _stats.asStateFlow()

    private val _musicVolume = MutableStateFlow(initialMusicVolume.coerceIn(0, 100))

    /** How loud this phone's rider wants the group music (0..100); kept across rides. */
    val musicVolume: StateFlow<Int> = _musicVolume.asStateFlow()

    private val _musicLevel = MutableStateFlow(MusicLevel.fromWire(initialMusicVolume <= 0, initialMusicVolume))

    /** How loud this phone's rider wants the group music; kept across rides. */
    val musicLevel: StateFlow<MusicLevel> = _musicLevel.asStateFlow()

    private sealed interface Command {
        /** [sessionToken] null means "issue a new one". */
        data class Host(val kind: NetworkKind, val rideKind: RideKind = RideKind.GROUP, val sessionToken: Int? = null) : Command
        data class Join(val invitation: PairingInvitation, val via: JoinVia) : Command
    }

    // Everything below is touched only on the scheduler, except where marked @Volatile.

    /** Bumped whenever the Ride lets go of its adapters; callbacks from an older epoch are dropped. */
    private var epoch = 0L
    private var currentCommand: Command? = null
    private var queuedCommand: Command? = null
    private val links = LinkedHashMap<PeerLink, RideLink>()
    private var localOnCall = false
    private var goodbyeTimer: Cancellable? = null
    private var statsTimer: Cancellable? = null
    private var statsTicks = 0

    /** Links that may send and receive voice. Read on audio threads. */
    @Volatile
    private var voiceLinks: List<PeerLink> = emptyList()

    // Group roster (Phase 2 M1). The Host builds it; a Peer keeps the Host's latest copy in state.
    private val mutedLinks = HashSet<PeerLink>()

    @Volatile
    private var mutedSnapshot: Set<PeerLink> = emptySet()
    private var hostSpeaking = false
    private var speakingLinks: Set<PeerLink> = emptySet()
    private var rosterVersion = 0
    private var lastSentRoster: RosterSync? = null

    // Group music (docs/adr/0003).
    private var hostNowPlaying: String? = null
    private val musicLevels = ConcurrentHashMap<PeerLink, MusicLevel>()
    private val musicVolumes = ConcurrentHashMap<PeerLink, Int>()

    /** Host: riders whose phone plays through its speaker; their voice doesn't duck the music. */
    private val speakerLinks: MutableSet<PeerLink> = ConcurrentHashMap.newKeySet()

    /** This phone plays through its speaker (no headset); a Peer tells its Host (docs/adr/0004). */
    private var onSpeaker = false

    /** This phone records the ride (ride logger); a Peer tells its Host, and the Roster shows it. */
    private var recording = false

    /** Host: the kind of ride being hosted, readable from gateway threads (admission). */
    @Volatile private var hostRideKind = RideKind.GROUP
    private val twoWaySlotTaken = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Host: riders whose phone records the ride. */
    private val recordingLinks: MutableSet<PeerLink> = ConcurrentHashMap.newKeySet()

    /** Host: the music player riders' buttons reach, and where the Host's switch is kept. */
    private var musicRemote: MusicRemote? = null

    /** Host: riders may control the group music (the Host's switch; kept across rides). */
    private var hostAllowsMusicControl = false

    /** Host: when each rider's recent accepted music commands arrived, for the rate limit. */
    private val musicCommandTimes = HashMap<PeerLink, ArrayDeque<Long>>()

    /** Peer: after losing the Host, retry on a backoff and end the ride if it doesn't come back. */
    private val linkLostRetry = LinkLostRetry(
        scheduler = scheduler,
        retry = {
            log("Retrying the lost link to the Host")
            onRetry()
        },
        giveUp = ::onGiveUpOnHost,
        onAttempts = { n -> if (_state.value.rejoinAttempts != n) _state.value = _state.value.copy(rejoinAttempts = n) }
    )

    /** Host: a pending restart of a hotspot Android shut down. */
    private var hotspotRestart: Cancellable? = null

    // --- Commands --------------------------------------------------------------------------

    /**
     * Hosts a [rideKind] ride on [kind]. Does nothing if already hosting that; retries if that ride
     * failed; a different [rideKind] starts a new ride (a ride never changes kind).
     */
    fun host(kind: NetworkKind, rideKind: RideKind = RideKind.GROUP) {
        val from = caller()
        scheduler.post {
            log("host($kind, $rideKind) from $from, now ${_state.value.role} ${_state.value.networkKind} ${_state.value.kind} ${_state.value.phase}")
            onHost(kind, rideKind)
        }
    }

    fun join(invitation: PairingInvitation, via: JoinVia) {
        val from = caller()
        scheduler.post {
            log("join($via) from $from, now ${_state.value.role} ${_state.value.phase}")
            submit(Command.Join(invitation, via))
        }
    }

    /** Repeats the command behind a Failed or Network lost ride. Does nothing otherwise. */
    fun retry() = scheduler.post { onRetry() }

    fun end() {
        val from = caller()
        scheduler.post {
            log("end() from $from, now ${_state.value.role} ${_state.value.phase}")
            onEnd()
        }
    }

    /** Who asked, for the log: the first stack frame outside this class (ride ends were silent). */
    private fun caller(): String =
        Throwable().stackTrace.firstOrNull { !it.className.startsWith(Ride::class.java.name) }
            ?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } ?: "unknown"


    /** Tells every link (and every link that arrives later) whether this phone is on a call. */
    fun setOnCall(onCall: Boolean) = scheduler.post { onSetOnCall(onCall) }

    /** Hot path, any thread: sends one voice frame to every link. Never blocks. */
    fun sendVoice(bytes: ByteArray, offset: Int, length: Int) {
        for (link in voiceLinks) link.sendVoice(bytes, offset, length)
    }

    /** Hot path, any thread: the links that can send and receive voice right now. */
    val voiceTargets: List<PeerLink>
        get() = voiceLinks

    /** Hot path, any thread: sends one frame to one link (the Host's per-rider mix). Never blocks. */
    fun sendVoiceTo(link: PeerLink, bytes: ByteArray, offset: Int, length: Int) {
        if (link in voiceLinks) link.sendVoice(bytes, offset, length)
    }

    /** Hot path, any thread: the Host muted this rider, so its voice isn't relayed to anyone. */
    fun isHostMuted(link: PeerLink): Boolean = link in mutedSnapshot

    /** Host: stop (or resume) relaying rider [riderId]'s voice to the group. */
    fun setHostMuted(riderId: Int, muted: Boolean) = scheduler.post { onSetHostMuted(riderId, muted) }

    /** Host: remove rider [riderId] from the ride; it can't rejoin until this ride ends. */
    fun remove(riderId: Int) = scheduler.post { onRemove(riderId) }

    /** Hot path, any thread: how loud [link]'s rider wants the group music. */
    fun musicLevelOf(link: PeerLink): MusicLevel = musicLevels[link] ?: MusicLevel.DEFAULT

    /** Hot path, any thread: how loud [link]'s rider wants the group music (0..100). */
    fun musicVolumeOf(link: PeerLink): Int = musicVolumes[link] ?: DEFAULT_MUSIC_VOLUME

    /** Hot path, any thread: whether [link]'s rider talking ducks the music (not while on speaker). */
    fun ducksMusic(link: PeerLink): Boolean = link !in speakerLinks

    /** Host, from the music player: what's playing for the group (null when paused or stopped). */
    fun setNowPlaying(title: String?) = scheduler.post {
        if (hostNowPlaying == title) return@post
        hostNowPlaying = title
        publishRoster()
    }

    /** Either role: how loud this rider wants the group music. A Peer tells its Host. */
    fun setMusicLevel(level: MusicLevel) = setMusicVolume(if (level == MusicLevel.OFF) 0 else level.wireVolume)

    /** Either role: how loud this rider wants the group music (0..100). A Peer tells its Host. */
    fun setMusicVolume(volume: Int) = scheduler.post {
        val clamped = volume.coerceIn(0, 100)
        _musicVolume.value = clamped
        _musicLevel.value = MusicLevel.fromWire(clamped <= 0, clamped)
        sendMusicPrefToHost()
    }

    /** Either role: whether this phone plays through its speaker. A Peer tells its Host. */
    fun setOnSpeaker(onSpeaker: Boolean) = scheduler.post {
        if (this.onSpeaker == onSpeaker) return@post
        this.onSpeaker = onSpeaker
        sendMusicPrefToHost()
    }

    /** Either role: whether this phone records the ride. A Peer tells its Host; a Host shows it. */
    fun setRecording(recording: Boolean) = scheduler.post {
        if (this.recording == recording) return@post
        this.recording = recording
        sendMusicPrefToHost()
        publishRoster()
    }

    /**
     * Host: where riders' accepted music commands go (the group music player), and where the
     * "riders may control music" switch is kept. Loads the saved switch.
     */
    fun attachMusicRemote(remote: MusicRemote) = scheduler.post {
        musicRemote = remote
        hostAllowsMusicControl = remote.loadAllowed()
        publishRoster()
    }

    /** Host: let riders play/pause and skip the group music from their phones. Kept on this phone. */
    fun setMusicControlAllowed(allowed: Boolean) = scheduler.post {
        musicRemote?.saveAllowed(allowed)
        if (hostAllowsMusicControl == allowed) return@post
        hostAllowsMusicControl = allowed
        log("Riders ${if (allowed) "may" else "may not"} control the group music")
        publishRoster()
    }

    /** Peer: press Play/Pause, Next or Previous on the Host's group music. Does nothing unless the Host allows it. */
    fun sendMusicCommand(command: MusicCommand) = scheduler.post {
        val s = _state.value
        if (s.role != RideRole.PEER || !s.musicControlAllowed) return@post
        links.keys.forEach { it.sendMusicCommand(command) }
    }

    /** Peer: tells the Host this rider's music volume, whether it's on speaker, and if it records (MUSIC_PREF). */
    private fun sendMusicPrefToHost() {
        if (_state.value.role == RideRole.PEER) links.keys.forEach { it.sendMusicPref(_musicVolume.value, onSpeaker, recording) }
    }

    /** Host, from the voice side: who is talking right now (for the roster's speaking badges). */
    fun reportSpeaking(hostTalking: Boolean, talking: Set<PeerLink>) =
        scheduler.post { onSpeaking(hostTalking, talking) }

    // --- Command handling ------------------------------------------------------------------

    private fun onHost(kind: NetworkKind, rideKind: RideKind) {
        val s = _state.value
        if (s.role == RideRole.HOST && s.networkKind == kind && s.kind == rideKind) {
            when (s.phase) {
                RidePhase.FormingNetwork, RidePhase.WaitingForPeers, RidePhase.Riding -> return
                is RidePhase.Failed, is RidePhase.NetworkLost -> {
                    onRetry()
                    return
                }
                else -> Unit
            }
        }
        submit(Command.Host(kind, rideKind))
    }

    private fun submit(command: Command) {
        linkLostRetry.stop() // a new ride, not a way back to the lost one
        when (_state.value.phase) {
            RidePhase.Idle -> start(command)
            RidePhase.Ending -> queuedCommand = command
            else -> {
                log("Ending the current ride (${_state.value.phase}) to start ${command::class.simpleName}")
                queuedCommand = command
                beginEnding(RideOutcome.EndedByYou)
            }
        }
    }

    private fun onRetry() {
        val phase = _state.value.phase
        if (phase !is RidePhase.Failed && phase !is RidePhase.NetworkLost) return
        val command = currentCommand ?: return
        linkLostRetry.onRetryStarted()
        val again = when (command) {
            // Android hands out a new SSID and passphrase for every Hotspot, so the old token is no use.
            is Command.Host -> if (command.kind == NetworkKind.HOTSPOT) command.copy(sessionToken = null) else command
            is Command.Join -> command
        }
        start(again)
    }

    private fun onEnd() {
        queuedCommand = null
        when (val phase = _state.value.phase) {
            RidePhase.Idle, RidePhase.Ending -> Unit
            is RidePhase.Failed -> finishIdle(RideOutcome.Failed(phase.message))
            is RidePhase.NetworkLost -> finishIdle(RideOutcome.Failed(phase.message))
            else -> beginEnding(RideOutcome.EndedByYou)
        }
    }

    /** Peer: the Host stayed gone for [LinkLostRetry.GIVE_UP_AFTER_MS]; end the ride as End ride would. */
    private fun onGiveUpOnHost() {
        log("Giving up on the Host after ${LinkLostRetry.GIVE_UP_AFTER_MS / 60_000} minutes without it")
        queuedCommand = null
        when (_state.value.phase) {
            RidePhase.Idle, RidePhase.Ending -> Unit
            is RidePhase.Failed, is RidePhase.NetworkLost -> finishIdle(RideOutcome.GaveUpAfterLinkLost)
            else -> beginEnding(RideOutcome.GaveUpAfterLinkLost)
        }
    }

    private fun onSetOnCall(onCall: Boolean) {
        if (localOnCall == onCall) return
        localOnCall = onCall
        val control = if (onCall) PeerControl.ON_CALL else PeerControl.CALL_ENDED
        links.keys.forEach { it.sendControl(control) }
        publishRoster()
    }

    // --- Starting --------------------------------------------------------------------------

    private fun start(command: Command) {
        releaseAll()
        val myEpoch = epoch
        startStatsTimer(myEpoch)
        when (command) {
            is Command.Host -> {
                val token = command.sessionToken ?: newSessionToken()
                currentCommand = command.copy(sessionToken = token)
                hostRideKind = command.rideKind
                _state.value = RideState(
                    phase = RidePhase.FormingNetwork,
                    role = RideRole.HOST,
                    networkKind = command.kind,
                    kind = command.rideKind,
                    musicControlAllowed = hostAllowsMusicControl
                )
                when (command.kind) {
                    NetworkKind.HOTSPOT -> hotspotFormer.start(hotspotEvents(myEpoch, token))
                    NetworkKind.SHARED_WIFI -> {
                        val ip = sharedWifi.localIpv4()
                        if (ip == null) {
                            fail("No active Wi-Fi or Hotspot IP found. Enable your phone Hotspot or connect both phones to the same Wi-Fi.")
                        } else {
                            openGateways(myEpoch, wifi = null, hostIp = ip, token = token)
                        }
                    }
                }
            }
            is Command.Join -> {
                currentCommand = command
                val invitation = command.invitation
                val joinWifi = invitation.wifi
                _state.value = RideState(
                    phase = if (command.via == JoinVia.INVITATION_WIFI && joinWifi != null) {
                        RidePhase.JoiningNetwork(1)
                    } else {
                        RidePhase.Linking
                    },
                    role = RideRole.PEER,
                    networkKind = invitation.networkKind,
                    invitation = invitation
                )
                if (command.via == JoinVia.INVITATION_WIFI && joinWifi != null) {
                    wifiJoiner.join(joinWifi, joinEvents(myEpoch, invitation))
                } else {
                    dialHost(myEpoch, invitation, sharedWifi.currentNetwork())
                }
            }
        }
    }

    private fun openGateways(myEpoch: Long, wifi: WifiCredentials?, hostIp: String, token: Int) {
        val port = try {
            androidGateway.open(token, linkEvents(myEpoch))
        } catch (e: Exception) {
            fail("Failed to listen for riders: ${e.message}")
            return
        }
        safariGateway?.let { gateway ->
            runCatching { gateway.open(token, linkEvents(myEpoch)) }
                .onFailure { log("Safari peers unavailable for this ride: ${it.message}") }
        }
        _state.value = _state.value.copy(
            phase = RidePhase.WaitingForPeers,
            invitation = PairingInvitation(wifi, hostIp, port, token)
        )
        publishRoster()
    }

    private fun dialHost(myEpoch: Long, invitation: PairingInvitation, network: JoinedNetwork?) {
        // On a Hotspot the Host is the network's gateway, which is more reliable than the address
        // in the invitation. On Shared Wi-Fi the gateway is just the router.
        val target = if (invitation.wifi != null) network?.gatewayIp ?: invitation.hostIp else invitation.hostIp
        _state.value = _state.value.copy(phase = RidePhase.Linking)
        try {
            hostDialer.dial(target, invitation.port, invitation.sessionToken, network?.bound, linkEvents(myEpoch))
        } catch (e: Exception) {
            fail("Failed to start the voice link: ${e.message}")
        }
    }

    // --- Ending and failing ----------------------------------------------------------------

    private fun beginEnding(outcome: RideOutcome) {
        val goodbyeTo = links.keys.toList()
        epoch++ // ignore link events from here on
        voiceLinks = emptyList()
        _state.value = _state.value.copy(phase = RidePhase.Ending)
        if (goodbyeTo.isEmpty()) {
            finishEnding(outcome)
            return
        }
        goodbyeTo.forEach { it.sayGoodbye() }
        goodbyeTimer = scheduler.postDelayed(GOODBYE_GRACE_MS) { finishEnding(outcome) }
    }

    private fun finishEnding(outcome: RideOutcome) {
        goodbyeTimer = null
        val next = queuedCommand
        queuedCommand = null
        if (next != null) start(next) else finishIdle(outcome)
    }

    private fun finishIdle(outcome: RideOutcome) {
        log("Ride over: $outcome")
        linkLostRetry.stop()
        hotspotRestart?.cancel()
        hotspotRestart = null
        releaseAll()
        currentCommand = null
        _state.value = RideState(lastOutcome = outcome)
    }

    private fun fail(message: String) {
        stopWith(RidePhase.Failed(message))
        linkLostRetry.onAttemptFailed()
    }

    /** The Host's Hotspot stopped, or a Peer lost the Host's Wi-Fi. A Peer keeps trying (the Host can't). */
    private fun networkLost(message: String) {
        stopWith(RidePhase.NetworkLost(message))
        if (_state.value.role == RideRole.PEER) linkLostRetry.onLinkLost()
    }

    /**
     * Host: Android shuts a private hotspot down a few minutes after the last rider leaves (second
     * road test: 6 and 9 minutes), and a new one gets a new name and password. Start the new one at
     * once, so the Host shows its new code (the ride screen goes back to the invitation) instead of
     * sitting on "Network lost". A Peer coming back scans it; see [RideState.rejoinAttempts].
     */
    private fun restartHotspotSoon() {
        if (_state.value.role != RideRole.HOST) return
        hotspotRestart?.cancel()
        hotspotRestart = scheduler.postDelayed(HOTSPOT_RESTART_DELAY_MS) {
            hotspotRestart = null
            // Only if nothing happened since: no Retry by hand, no End ride.
            if (_state.value.phase !is RidePhase.NetworkLost || _state.value.role != RideRole.HOST) return@postDelayed
            log("Restarting the hotspot Android stopped")
            onRetry()
        }
    }

    /** Lets go of everything but keeps the ride (role, network kind) so it can be retried. */
    private fun stopWith(phase: RidePhase) {
        log("Ride stopped: $phase")
        releaseAll()
        val s = _state.value
        _state.value = s.copy(
            phase = phase,
            links = emptyList(),
            roster = emptyList(),
            invitation = if (s.role == RideRole.HOST) null else s.invitation,
            // A Peer waits for the Host to say again; a Host keeps its own switch.
            musicControlAllowed = s.role == RideRole.HOST && s.musicControlAllowed
        )
    }

    private fun releaseAll() {
        epoch++
        goodbyeTimer?.cancel()
        goodbyeTimer = null
        statsTimer?.cancel()
        statsTimer = null
        hotspotFormer.stop()
        wifiJoiner.stop()
        hostDialer.hangUp()
        androidGateway.close()
        safariGateway?.close()
        links.clear()
        twoWaySlotTaken.set(false)
        voiceLinks = emptyList()
        mutedLinks.clear()
        mutedSnapshot = emptySet()
        musicLevels.clear()
        musicVolumes.clear()
        speakerLinks.clear()
        recordingLinks.clear()
        musicCommandTimes.clear()
        hostSpeaking = false
        speakingLinks = emptySet()
        lastSentRoster = null
        _stats.value = RideStats()
    }

    // --- Links -----------------------------------------------------------------------------

    private fun onLinked(link: PeerLink) {
        if (hostRideKind == RideKind.TWO_WAY) twoWaySlotTaken.set(true)
        val existing = links[link]
        log("${link.kind} link ${if (existing == null) "linked" else "recovered"}")
        links[link] = existing?.copy(status = LinkStatus.LINKED) ?: RideLink(link.kind, LinkStatus.LINKED)
        if (existing == null && localOnCall) link.sendControl(PeerControl.ON_CALL)
        if (existing == null && _state.value.role == RideRole.PEER) link.sendMusicPref(_musicVolume.value, onSpeaker, recording)
        publishLinks()
        val phase = _state.value.phase
        if (phase == RidePhase.WaitingForPeers || phase == RidePhase.Linking) {
            _state.value = _state.value.copy(phase = RidePhase.Riding)
        }
        if (linkLostRetry.active) {
            log("Back with the Host")
            linkLostRetry.stop()
        }
    }

    private fun onReconnecting(link: PeerLink) {
        val existing = links[link] ?: return
        log("${link.kind} link reconnecting")
        links[link] = existing.copy(status = LinkStatus.RECONNECTING)
        publishLinks()
    }

    private fun onGoodbye(link: PeerLink) {
        if (link !in links) return
        log("${link.kind} link said goodbye")
        if (_state.value.role == RideRole.PEER) {
            finishIdle(RideOutcome.EndedByHost)
            return
        }
        dropLink(link)
    }

    /** Host: a rider left (goodbye) or was removed. */
    private fun dropLink(link: PeerLink) {
        links.remove(link)
        musicLevels.remove(link)
        musicVolumes.remove(link)
        speakerLinks.remove(link)
        recordingLinks.remove(link)
        musicCommandTimes.remove(link)
        if (mutedLinks.remove(link)) mutedSnapshot = mutedLinks.toSet()
        speakingLinks = speakingLinks - link
        publishLinks()
        if (links.isEmpty()) {
            twoWaySlotTaken.set(false)
            if (_state.value.phase == RidePhase.Riding) {
                _state.value = _state.value.copy(phase = RidePhase.WaitingForPeers)
            }
        }
    }

    private fun onControl(link: PeerLink, control: PeerControl) {
        val existing = links[link] ?: return
        log("${link.kind} link control $control")
        links[link] = when (control) {
            PeerControl.ON_CALL -> existing.copy(onCall = true)
            PeerControl.CALL_ENDED -> existing.copy(onCall = false)
            PeerControl.MUTED -> existing.copy(muted = true)
            PeerControl.UNMUTED -> existing.copy(muted = false)
            PeerControl.AWAY -> existing.copy(away = true)
            PeerControl.BACK -> existing.copy(away = false)
        }
        publishLinks()
    }

    private fun publishLinks() {
        voiceLinks = links.keys.toList()
        _state.value = _state.value.copy(links = links.values.toList())
        publishRoster()
    }

    // --- Group roster ----------------------------------------------------------------------

    private fun onSetHostMuted(riderId: Int, muted: Boolean) {
        if (_state.value.role != RideRole.HOST) return
        val link = links.keys.firstOrNull { riderIdOf(it) == riderId } ?: return
        val changed = if (muted) mutedLinks.add(link) else mutedLinks.remove(link)
        if (!changed) return
        log("Rider $riderId ${if (muted) "muted" else "unmuted"} by the Host")
        mutedSnapshot = mutedLinks.toSet()
        publishRoster()
    }

    private fun onRemove(riderId: Int) {
        if (_state.value.role != RideRole.HOST) return
        val link = links.keys.firstOrNull { riderIdOf(it) == riderId } ?: return
        log("Rider $riderId removed by the Host")
        link.remove()
        dropLink(link)
    }

    private fun onSpeaking(hostTalking: Boolean, talking: Set<PeerLink>) {
        val nowTalking = talking.filterTo(HashSet()) { it in links }
        if (hostTalking == hostSpeaking && nowTalking == speakingLinks) return
        hostSpeaking = hostTalking
        speakingLinks = nowTalking
        publishRoster()
    }

    private fun riderIdOf(link: PeerLink): Int =
        link.riderId.takeIf { it >= 0 } ?: if (link.kind == LinkKind.SAFARI) SAFARI_RIDER_ID else 1

    private fun riderNameOf(link: PeerLink): String =
        link.riderName.ifBlank { if (link.kind == LinkKind.SAFARI) "iPhone" else "Rider" }

    /** Host: rebuilds the roster into state and sends it to every rider if it changed. */
    private fun publishRoster() {
        val s = _state.value
        if (s.role != RideRole.HOST) return
        val roster = buildList {
            add(RosterRider(0, hostRiderName(), isHost = true, isYou = true, speaking = hostSpeaking, onCall = localOnCall, recording = recording))
            links.forEach { (link, ride) ->
                add(
                    RosterRider(
                        riderId = riderIdOf(link),
                        name = riderNameOf(link),
                        isHost = false,
                        isYou = false,
                        isSafari = link.kind == LinkKind.SAFARI,
                        reconnecting = ride.status == LinkStatus.RECONNECTING,
                        speaking = link in speakingLinks,
                        onCall = ride.onCall,
                        away = ride.away,
                        hostMuted = link in mutedLinks,
                        recording = link in recordingLinks
                    )
                )
            }
        }
        if (roster != s.roster || s.nowPlaying != hostNowPlaying || s.musicControlAllowed != hostAllowsMusicControl) {
            _state.value = s.copy(roster = roster, nowPlaying = hostNowPlaying, musicControlAllowed = hostAllowsMusicControl)
        }
        sendRoster(force = false)
    }

    /** Host: sends the roster to every rider; [force] resends unchanged (the once-a-second refresh). */
    private fun sendRoster(force: Boolean) {
        if (_state.value.role != RideRole.HOST || links.isEmpty()) return
        val entries = _state.value.roster.map { it.toEntry() }
        val last = lastSentRoster
        val changed = last == null || last.entries != entries || last.nowPlaying != hostNowPlaying ||
            last.musicControlAllowed != hostAllowsMusicControl
        if (!force && !changed) return
        if (changed) rosterVersion = (rosterVersion + 1) and 0xFF
        val sync = RosterSync(rosterVersion, entries, hostNowPlaying, hostAllowsMusicControl)
        lastSentRoster = sync
        links.keys.forEach { it.sendRoster(sync) }
    }

    private fun RosterRider.toEntry(): RosterEntry {
        // Away (a hidden Safari page) is neither connected nor reconnecting: older Peers just see it connected.
        var flags = when {
            away -> 0
            reconnecting -> RosterEntry.RECONNECTING
            else -> RosterEntry.CONNECTED
        }
        if (speaking) flags = flags or RosterEntry.SPEAKING
        if (onCall) flags = flags or RosterEntry.ON_CALL
        if (hostMuted) flags = flags or RosterEntry.HOST_MUTED
        if (isHost) flags = flags or RosterEntry.HOST
        if (isSafari) flags = flags or RosterEntry.SAFARI
        if (recording) flags = flags or RosterEntry.RECORDING
        return RosterEntry(riderId, name, flags)
    }

    /** Peer: the Host's roster arrived; show it with this phone's own entry marked. */
    private fun onRoster(roster: RosterSync, yourId: Int) {
        if (_state.value.role != RideRole.PEER) return
        val riders = roster.entries.map {
            RosterRider(
                riderId = it.senderId,
                name = it.name,
                isHost = it.has(RosterEntry.HOST),
                isYou = !it.has(RosterEntry.HOST) && it.senderId == yourId,
                isSafari = it.has(RosterEntry.SAFARI),
                reconnecting = it.has(RosterEntry.RECONNECTING),
                away = it.has(RosterEntry.SAFARI) && !it.has(RosterEntry.CONNECTED) && !it.has(RosterEntry.RECONNECTING),
                speaking = it.has(RosterEntry.SPEAKING),
                onCall = it.has(RosterEntry.ON_CALL),
                hostMuted = it.has(RosterEntry.HOST_MUTED),
                recording = it.has(RosterEntry.RECORDING)
            )
        }
        val s = _state.value
        if (riders != s.roster || roster.nowPlaying != s.nowPlaying || roster.musicControlAllowed != s.musicControlAllowed) {
            if (roster.musicControlAllowed != s.musicControlAllowed) {
                log("The Host ${if (roster.musicControlAllowed) "lets" else "no longer lets"} riders control the music")
            }
            _state.value = s.copy(roster = riders, nowPlaying = roster.nowPlaying, musicControlAllowed = roster.musicControlAllowed)
        }
    }

    // --- Riders' music buttons (Host) --------------------------------------------------------

    /** Host: a rider pressed Play/Pause, Next or Previous. Acted on only if allowed and not too often. */
    private fun onMusicCommand(link: PeerLink, command: MusicCommand) {
        if (_state.value.role != RideRole.HOST || link !in links) return
        if (!withinMusicCommandRate(link)) return
        val who = "Rider ${riderIdOf(link)} '${riderNameOf(link)}'"
        if (!hostAllowsMusicControl) {
            log("$who pressed $command on the group music: ignored, riders may not control it")
            return
        }
        log("$who pressed $command on the group music")
        musicRemote?.onMusicCommand(command)
    }

    /** At most [MAX_MUSIC_COMMANDS_PER_WINDOW] per rider in any [MUSIC_COMMAND_WINDOW_MS], so a stuck button can't spam. */
    private fun withinMusicCommandRate(link: PeerLink): Boolean {
        val now = nowMs()
        val times = musicCommandTimes.getOrPut(link) { ArrayDeque() }
        while (times.isNotEmpty() && now - times.first() >= MUSIC_COMMAND_WINDOW_MS) times.removeFirst()
        if (times.size >= MAX_MUSIC_COMMANDS_PER_WINDOW) return false
        times.addLast(now)
        return true
    }

    // --- Stats -----------------------------------------------------------------------------

    private fun startStatsTimer(myEpoch: Long) {
        statsTimer = scheduler.postDelayed(STATS_INTERVAL_MS) {
            if (myEpoch != epoch) return@postDelayed
            _stats.value = RideStats(links.keys.map { RideLinkStats(it.kind, it.stats()) })
            sendRoster(force = true)
            // MUSIC_PREF goes over UDP once per change; repeat it now and then so a lost one heals.
            if (++statsTicks % MUSIC_PREF_RESEND_TICKS == 0) sendMusicPrefToHost()
            startStatsTimer(myEpoch)
        }
    }

    // --- Adapter events, hopped onto the scheduler and dropped once stale --------------------

    private fun onScheduler(myEpoch: Long, block: () -> Unit) = scheduler.post {
        if (myEpoch == epoch) block()
    }

    private fun hotspotEvents(myEpoch: Long, token: Int) = object : HotspotFormer.Events {
        override fun onReady(credentials: HotspotCredentials) = onScheduler(myEpoch) {
            openGateways(myEpoch, credentials.wifi, credentials.hostIp, token)
        }

        override fun onFailed(reason: String) = onScheduler(myEpoch) { fail(reason) }

        override fun onLost() = onScheduler(myEpoch) {
            networkLost("Android stopped the Hotspot.")
            restartHotspotSoon()
        }
    }

    private fun joinEvents(myEpoch: Long, invitation: PairingInvitation) = object : WifiJoiner.Events {
        override fun onJoined(network: JoinedNetwork) = onScheduler(myEpoch) {
            dialHost(myEpoch, invitation, network)
        }

        override fun onRetrying(attempt: Int) = onScheduler(myEpoch) {
            _state.value = _state.value.copy(phase = RidePhase.JoiningNetwork(attempt))
        }

        override fun onFailed(reason: String) = onScheduler(myEpoch) { fail(reason) }

        override fun onLost() = onScheduler(myEpoch) {
            networkLost("Lost the Wi-Fi link to the Host. Stay close to the Host's phone.")
        }
    }

    private fun linkEvents(myEpoch: Long) = object : LinkEvents {
        override fun onLinked(link: PeerLink) = onScheduler(myEpoch) { this@Ride.onLinked(link) }
        override fun onReconnecting(link: PeerLink) = onScheduler(myEpoch) { this@Ride.onReconnecting(link) }
        override fun onGoodbye(link: PeerLink) = onScheduler(myEpoch) { this@Ride.onGoodbye(link) }
        override fun onControl(link: PeerLink, control: PeerControl) =
            onScheduler(myEpoch) { this@Ride.onControl(link, control) }

        override fun onVoice(link: PeerLink, codecId: Byte, sequence: Long, senderTimeMs: Long, bytes: ByteArray, offset: Int, length: Int) {
            if (link in voiceLinks) voiceReceiver.onVoice(link, codecId, sequence, senderTimeMs, bytes, offset, length)
        }

        override fun onRejected(link: PeerLink, reason: String) = onScheduler(myEpoch) {
            linkLostRetry.stop()
            fail(reason)
        }

        override fun isTwoWayRide(): Boolean = hostRideKind == RideKind.TWO_WAY

        override fun admitNewRider(kind: LinkKind): Boolean {
            if (hostRideKind != RideKind.TWO_WAY || twoWaySlotTaken.compareAndSet(false, true)) return true
            onScheduler(myEpoch) {
                log("Turned away a $kind phone: this is a two-way ride")
                _state.value = _state.value.copy(refusedRiders = _state.value.refusedRiders + 1)
            }
            return false
        }

        override fun onRideKind(link: PeerLink, kind: RideKind) = onScheduler(myEpoch) {
            if (_state.value.role == RideRole.PEER && _state.value.kind != kind) {
                log("The Host says this is a $kind ride")
                _state.value = _state.value.copy(kind = kind)
            }
        }

        override fun onRoster(link: PeerLink, roster: RosterSync, yourId: Int) =
            onScheduler(myEpoch) { this@Ride.onRoster(roster, yourId) }

        override fun onMusicPref(link: PeerLink, level: MusicLevel, onSpeaker: Boolean, recording: Boolean) =
            onMusicPref(link, if (level == MusicLevel.OFF) 0 else level.wireVolume, onSpeaker, recording)

        override fun onMusicPref(link: PeerLink, volume: Int, onSpeaker: Boolean, recording: Boolean) = onScheduler(myEpoch) {
            if (link !in links) return@onScheduler
            val clamped = volume.coerceIn(0, 100)
            musicVolumes[link] = clamped
            musicLevels[link] = MusicLevel.fromWire(clamped <= 0, clamped)
            if (onSpeaker) speakerLinks.add(link) else speakerLinks.remove(link)
            val changed = if (recording) recordingLinks.add(link) else recordingLinks.remove(link)
            if (changed) publishRoster()
        }

        override fun onMusicCommand(link: PeerLink, command: MusicCommand) =
            onScheduler(myEpoch) { this@Ride.onMusicCommand(link, command) }

        override fun onRemoved(link: PeerLink) = onScheduler(myEpoch) {
            if (_state.value.role == RideRole.PEER) finishIdle(RideOutcome.RemovedByHost)
        }
    }

    companion object {
        /** How soon the Host starts a new hotspot after Android stopped its last one. */
        const val HOTSPOT_RESTART_DELAY_MS = 1_500L

        /** How long a ride waits for its goodbyes to go out before releasing the network. */
        const val GOODBYE_GRACE_MS = 250L
        const val STATS_INTERVAL_MS = 1_000L

        /** A Peer repeats its music level every 5 stats ticks (5 s). */
        const val MUSIC_PREF_RESEND_TICKS = 5

        /** A rider's music buttons: at most this many accepted per [MUSIC_COMMAND_WINDOW_MS]. */
        const val MAX_MUSIC_COMMANDS_PER_WINDOW = 4
        const val MUSIC_COMMAND_WINDOW_MS = 1_000L
        const val DEFAULT_MUSIC_VOLUME = 60
    }
}
