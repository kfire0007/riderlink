package com.riderlink.intercom.ride.adapters

import com.riderlink.intercom.music.MusicLevel
import com.riderlink.intercom.protocol.CodecId
import com.riderlink.intercom.protocol.MusicCommand
import com.riderlink.intercom.protocol.RosterSync
import com.riderlink.intercom.ride.LinkEvents
import com.riderlink.intercom.ride.LinkKind
import com.riderlink.intercom.ride.LinkStats
import com.riderlink.intercom.ride.PeerControl
import com.riderlink.intercom.ride.PeerGateway
import com.riderlink.intercom.ride.PeerLink
import com.riderlink.intercom.ride.SAFARI_RIDER_ID
import com.riderlink.intercom.web.LocalWebBridgeServer
import java.io.InputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.security.SecureRandom

/**
 * Host side: accepts one Safari peer through [LocalWebBridgeServer] (HTTPS page + WSS voice).
 *
 * Owns the Safari dialect: `ping:`/`pong:` heartbeats (sent every second here), `ctrl:` controls
 * (including `ctrl:music:<OFF|LOW|MEDIUM|FULL>`, the rider's music level, and
 * `ctrl:musiccmd:<PLAY_PAUSE|NEXT|PREVIOUS>`, a music button the Ride acts on only if the Host allows;
 * the page is told `ctrl:musiccontrol:<on|off>`),
 * and a per-link voice sequence counter. A dropped WebSocket is Reconnecting; Safari's page
 * reconnects by itself and is reported as the same link recovering.
 */
class SafariPeerGateway(
    openKeystore: () -> InputStream,
    keystorePassword: String,
    loadHtmlBytes: () -> ByteArray,
    private val port: Int = LocalWebBridgeServer.DEFAULT_HTTPS_PORT,
    private val log: (String) -> Unit = {}
) : PeerGateway {
    override val kind = LinkKind.SAFARI

    /** Start, stop and every text send run here, in order, off the main thread. */
    private val io: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RiderLink-Safari-IO").apply { isDaemon = true }
    }
    private val pingTimer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "RiderLink-Safari-Ping").apply { isDaemon = true }
    }
    private var pingTask: ScheduledFuture<*>? = null

    @Volatile
    private var session: Session? = null

    private inner class Session(val events: LinkEvents) : PeerLink {
        override val kind = LinkKind.SAFARI
        override val riderId: Int = SAFARI_RIDER_ID
        override val riderName: String = "iPhone"

        /** Set when the Host removed this iPhone; its page can't reconnect for the rest of the ride. */
        val removed = AtomicBoolean(false)
        val sequence = AtomicLong(0L)
        val received = AtomicLong(0L)
        val saidGoodbye = AtomicBoolean(false)

        /** This iPhone linked before in this ride: reconnecting, not a new rider. */
        @Volatile var linkedOnce = false

        @Volatile
        var rttMs = 0L

        @Volatile
        var address: String? = null

        override fun sendVoice(bytes: ByteArray, offset: Int, length: Int) {
            server.sendAudio(bytes, offset, length)
        }

        override fun sendControl(control: PeerControl) {
            val text = when (control) {
                PeerControl.ON_CALL -> "ctrl:peer_on_call"
                PeerControl.CALL_ENDED -> "ctrl:peer_call_ended"
                PeerControl.MUTED, PeerControl.UNMUTED, PeerControl.AWAY, PeerControl.BACK -> return // not sent to the page
            }
            io.execute { server.sendTextControl(text) }
        }

        override fun sayGoodbye() {
            io.execute { server.sendTextControl("ctrl:goodbye") }
        }

        override fun stats() = LinkStats(rttMs = rttMs, packetsReceived = received.get(), address = address)

        /** What the page was last told about music control; null means tell it again (after it reconnects). */
        @Volatile var toldMusicControl: Boolean? = null

        /**
         * The page gets no Roster, only `ctrl:musiccontrol:<on|off>` (whether its rider may press the
         * group music's buttons) when that changes or the page reconnects. Older pages ignore it.
         */
        override fun sendRoster(roster: RosterSync) {
            val allowed = roster.musicControlAllowed
            if (toldMusicControl == allowed) return
            toldMusicControl = allowed
            io.execute {
                val sent = server.sendTextControl(MUSIC_CONTROL_STATE_PREFIX + if (allowed) "on" else "off")
                if (!sent && toldMusicControl == allowed) toldMusicControl = null
            }
        }

        override fun remove() {
            if (!removed.compareAndSet(false, true)) return
            io.execute {
                server.sendTextControl("ctrl:goodbye")
                // A token nobody holds: the page's automatic reconnect is refused until the ride ends.
                server.updateSessionToken(10_000 + SecureRandom().nextInt(50_000))
                server.disconnectClient()
            }
        }
    }

    private val server: LocalWebBridgeServer = LocalWebBridgeServer(
        openKeystore = openKeystore,
        keystorePassword = keystorePassword,
        loadHtmlBytes = loadHtmlBytes,
        listener = object : LocalWebBridgeServer.Listener {
            override fun onClientConnected(clientIp: String) {
                val s = session?.takeUnless { it.removed.get() } ?: return
                // A Two-way ride that already has its other rider turns a new iPhone away (ADR 0006).
                if (!s.linkedOnce && !s.events.admitNewRider(LinkKind.SAFARI)) {
                    io.execute {
                        server.sendTextControl("ctrl:goodbye")
                        server.disconnectClient()
                    }
                    return
                }
                s.linkedOnce = true
                s.toldMusicControl = null
                s.sequence.set(0L)
                s.saidGoodbye.set(false)
                s.address = clientIp
                s.events.onLinked(s)
            }

            override fun onAudioFrame(pcmBytes: ByteArray, offset: Int, length: Int) {
                val s = session?.takeUnless { it.removed.get() } ?: return
                s.received.incrementAndGet()
                // The page's frames carry no send time: the receive buffer makes one up from arrival.
                s.events.onVoice(s, CodecId.PCM16_16K, s.sequence.incrementAndGet(), -1L, pcmBytes, offset, length)
            }

            override fun onHeartbeat(rttMs: Long?) {
                val s = session ?: return
                if (rttMs != null) s.rttMs = rttMs
            }

            override fun onClientControl(message: String) {
                val s = session?.takeUnless { it.removed.get() } ?: return
                when (message) {
                    "ctrl:goodbye" -> {
                        s.saidGoodbye.set(true)
                        s.events.onGoodbye(s)
                    }
                    "ctrl:muted" -> s.events.onControl(s, PeerControl.MUTED)
                    "ctrl:unmuted" -> s.events.onControl(s, PeerControl.UNMUTED)
                    "ctrl:hidden" -> s.events.onControl(s, PeerControl.AWAY)
                    "ctrl:visible" -> s.events.onControl(s, PeerControl.BACK)
                    // A web page can't tell AirPods from the speaker: Safari riders count as on a headset.
                    else -> if (message.startsWith(LOG_PREFIX)) {
                        // The page's lifecycle log (spec section 9): into the app's log, for the first iPhone ride.
                        log("Safari page: " + message.removePrefix(LOG_PREFIX).take(300))
                    } else {
                        parseMusicLevel(message)?.let { s.events.onMusicPref(s, it, onSpeaker = false) }
                            ?: parseMusicCommand(message)?.let { s.events.onMusicCommand(s, it) }
                    }
                }
            }

            override fun onClientDisconnected() {
                val s = session?.takeUnless { it.removed.get() } ?: return
                // A goodbye already removed the link; the socket closing after it is not a dropout.
                if (!s.saidGoodbye.get()) s.events.onReconnecting(s)
            }
        }
    )

    override fun open(sessionToken: Int, events: LinkEvents): Int {
        session = Session(events)
        io.execute {
            runCatching { server.start(port = port, sessionToken = sessionToken) }
                .onFailure { log("Safari bridge failed to start: ${it.message}") }
        }
        pingTask?.cancel(false)
        pingTask = pingTimer.scheduleWithFixedDelay({
            runCatching {
                if (server.isClientConnected) {
                    io.execute { server.sendPing(System.nanoTime() / 1_000_000L) }
                }
            }
        }, PING_INTERVAL_MS, PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
        return port
    }

    override fun close() {
        session = null
        pingTask?.cancel(false)
        pingTask = null
        io.execute { server.stop() }
    }

    private companion object {
        const val PING_INTERVAL_MS = 1_000L
    }
}

/** The Safari page's `ctrl:music:<LEVEL>` message, or null for anything else. */
internal fun parseMusicLevel(message: String): MusicLevel? {
    if (!message.startsWith(MUSIC_CONTROL_PREFIX)) return null
    val name = message.removePrefix(MUSIC_CONTROL_PREFIX)
    return MusicLevel.entries.firstOrNull { it.name == name }
}

/** The Safari page's `ctrl:musiccmd:<PLAY_PAUSE|NEXT|PREVIOUS>` message (a rider's music button), or null. */
internal fun parseMusicCommand(message: String): MusicCommand? {
    if (!message.startsWith(MUSIC_COMMAND_PREFIX)) return null
    return MusicCommand.fromName(message.removePrefix(MUSIC_COMMAND_PREFIX))
}

private const val MUSIC_CONTROL_PREFIX = "ctrl:music:"
private const val MUSIC_COMMAND_PREFIX = "ctrl:musiccmd:"

/** Host → page: `ctrl:musiccontrol:on` or `ctrl:musiccontrol:off`. */
internal const val MUSIC_CONTROL_STATE_PREFIX = "ctrl:musiccontrol:"
private const val LOG_PREFIX = "ctrl:log:"
