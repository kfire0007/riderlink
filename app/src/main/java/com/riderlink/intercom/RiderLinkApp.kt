package com.riderlink.intercom

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.riderlink.intercom.audio.OpusSelfCheck
import com.riderlink.intercom.audio.SileroSpeechModel
import com.riderlink.intercom.music.HostMusicPlayer
import com.riderlink.intercom.ride.Ride
import com.riderlink.intercom.ride.adapters.AndroidHotspotFormer
import com.riderlink.intercom.ride.adapters.AndroidSharedWifi
import com.riderlink.intercom.ride.adapters.AndroidWifiJoiner
import com.riderlink.intercom.ride.adapters.MainThreadScheduler
import com.riderlink.intercom.ride.adapters.SafariPeerGateway
import com.riderlink.intercom.ride.adapters.UdpHostDialer
import com.riderlink.intercom.ride.adapters.UdpGroupGateway
import com.riderlink.intercom.service.IntercomForegroundService
import com.riderlink.intercom.service.MusicMediaSession
import com.riderlink.intercom.service.SessionLockManager
import com.riderlink.intercom.voice.RideVoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

/**
 * Builds the app's long-lived objects once, by hand (docs/adr/0001): the [Ride], its Android
 * adapters, the [RideVoice] side, and the watcher that keeps the foreground service running
 * while a ride is live.
 */
class RiderLinkApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var ride: Ride
        private set
    lateinit var voice: RideVoice
        private set
    lateinit var locks: SessionLockManager
        private set
    lateinit var profile: RiderProfile
        private set
    lateinit var music: HostMusicPlayer
        private set

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        com.riderlink.intercom.ui.SunMode.apply(this)
        profile = RiderProfile(this)
        val io = Executors.newSingleThreadExecutor { r ->
            Thread(r, "RiderLink-Ride-IO").apply { isDaemon = true }
        }
        ride = Ride(
            scheduler = MainThreadScheduler(),
            hotspotFormer = AndroidHotspotFormer(this, appScope),
            wifiJoiner = AndroidWifiJoiner(this),
            sharedWifi = AndroidSharedWifi(this),
            androidGateway = UdpGroupGateway(io, log = { AppLog.i(it) }),
            safariGateway = SafariPeerGateway(
                openKeystore = { resources.openRawResource(R.raw.riderlink_local) },
                keystorePassword = "riderlink",
                loadHtmlBytes = { assets.open("web/index.html").use { it.readBytes() } },
                log = { AppLog.i(it) }
            ),
            hostDialer = UdpHostDialer(io, identity = { profile.joinRequest() }),
            voiceReceiver = { link, codecId, sequence, senderTimeMs, bytes, offset, length ->
                voice.onVoice(link, codecId, sequence, senderTimeMs, bytes, offset, length)
            },
            hostRiderName = { profile.displayName },
            initialMusicVolume = profile.musicVolume,
            log = { AppLog.i(it) }
        )
        music = HostMusicPlayer(this, log = { AppLog.w(it) }) // into files/app.log: vivo hides logcat
        voice = RideVoice(this, ride, music, profile, appScope)
        locks = SessionLockManager(this)
        MusicMediaSession(this, ride.state, music, appScope).start() // lock-screen controls for the Host's music
        loadSpeechModel()
        keepForegroundWhileRiding()
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) logOpusCost()
    }

    /**
     * Loads Silero VAD (docs/adr/0004) off the main thread; until it's ready, or if it can't load on
     * this phone, the speech detector uses its pitch rules.
     */
    private fun loadSpeechModel() {
        Thread({
            val started = System.nanoTime()
            runCatching { SileroSpeechModel(assets.open(SileroSpeechModel.ASSET_PATH).use { it.readBytes() }) }
                .onSuccess { model ->
                    voice.useSpeechModel(model)
                    Log.i(TAG, "Speech model ready in ${(System.nanoTime() - started) / 1_000_000} ms")
                }
                .onFailure { Log.w(TAG, "Speech model unavailable, using the pitch rules: ${it.message}") }
        }, "RiderLink-SpeechModel").start()
    }

    /** Debug builds: time Opus on this phone once, off the main thread, for field checks. */
    private fun logOpusCost() {
        Thread({
            val r = OpusSelfCheck.run()
            val impl = if (com.riderlink.intercom.audio.OpusCodec().isNative) "libopus" else "Concentus"
            Log.i(TAG, "Opus ($impl) on this device: encode ${"%.0f".format(r.encodeMicros)} us, " +
                "decode ${"%.0f".format(r.decodeMicros)} us, ${r.averageBytes} B/frame; " +
                "~${r.encodesPerFrameBudget()} encodes fit in half a 20 ms frame")
        }, "RiderLink-OpusCheck").apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
            start()
        }
    }

    /** Starts the foreground service whenever a ride leaves Idle; the service stops itself at Idle. */
    private fun keepForegroundWhileRiding() {
        appScope.launch {
            ride.state.map { !it.isIdle }.distinctUntilChanged().collect { live ->
                if (live) {
                    try {
                        ContextCompat.startForegroundService(
                            this@RiderLinkApp,
                            Intent(this@RiderLinkApp, IntercomForegroundService::class.java)
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not start the foreground service: ${e.message}")
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "RiderLink"

        fun from(context: Context): RiderLinkApp = context.applicationContext as RiderLinkApp
    }
}
