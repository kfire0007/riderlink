package com.riderlink.intercom.voice

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.FileProvider
import com.riderlink.intercom.RiderProfile
import com.riderlink.intercom.audio.IntercomAudioEngine
import com.riderlink.intercom.record.RideFolders
import com.riderlink.intercom.record.RideRecorder
import com.riderlink.intercom.ride.Ride
import com.riderlink.intercom.ride.RideRole
import com.riderlink.intercom.ride.RideState
import com.riderlink.intercom.service.AudioRouteState
import com.riderlink.intercom.service.TalkControlState
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The ride logger's link to the voice side (ticket 21): records every Ride in debug builds, and in
 * release builds when the rider turned on "Ride recorder" in Diagnostics. Starts and stops with
 * the voice pipeline, samples the voice side once a second, writes what changes as events, and
 * hands the last ride's folder to the share sheet as a zip. Main thread, except the audio hooks.
 */
class RideRecording(
    context: Context,
    private val engine: IntercomAudioEngine,
    private val ride: Ride,
    private val route: StateFlow<AudioRouteState>,
    private val talk: StateFlow<TalkControlState>,
    private val profile: RiderProfile,
    private val scope: CoroutineScope
) {
    private val appContext = context.applicationContext
    private val folders = RideFolders(File(appContext.filesDir, "rides"))
    val recorder = RideRecorder(folders)

    /** True while this phone records the ride (the ride screen's badge). */
    val recording: StateFlow<Boolean> = recorder.recording

    val debugBuild = appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    /** Debug builds always record; release builds only with the Diagnostics switch on. */
    var enabled: Boolean
        get() = debugBuild || profile.rideRecorderOn
        set(value) { profile.rideRecorderOn = value }

    private var jobs: List<Job> = emptyList()

    init {
        scope.launch(Dispatchers.IO) {
            runCatching {
                File(appContext.cacheDir, "ride-logs").listFiles()?.forEach { it.delete() }
            }
        }
    }

    fun onPipelineStarted(role: RideRole?) {
        if (!enabled || recorder.recording.value) return
        recorder.start(header(role))
        ride.setRecording(true)
        jobs = listOf(
            scope.launch(Dispatchers.IO) { sampleEverySecond() },
            scope.launch { ride.state.collect { logRide(it) } },
            scope.launch { route.map { describe(it) }.distinctUntilChanged().collect { recorder.event("route $it") } },
            scope.launch { talk.map { describe(it) }.distinctUntilChanged().collect { recorder.event("talk $it") } }
        )
    }

    fun onPipelineStopped() {
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        lastRide = null
        if (!recorder.recording.value) return
        ride.setRecording(false)
        if (!debugBuild) profile.rideRecorderOn = false
        scope.launch(Dispatchers.IO) { recorder.stop() }
    }

    /** A marker ("something was wrong here"), from the ride screen or a headset triple press. */
    fun mark(source: String): Boolean {
        if (!recorder.recording.value) return false
        recorder.mark(source)
        return true
    }

    /** Any thread: a line for events.txt (debug logs, capture changes, …). */
    fun event(text: String) = recorder.event(text)

    /** The newest ride log that isn't being written right now, if any. */
    fun lastFinishedRide(): File? =
        folders.rides().lastOrNull { !(recorder.recording.value && it == recorder.currentRide) }

    /** A share-sheet intent for [ride] zipped, or null if there's nothing to share. Runs off the main thread. */
    fun shareIntent(ride: File? = lastFinishedRide()): Intent? {
        ride ?: return null
        val zip = folders.zip(ride, File(appContext.cacheDir, "ride-logs").apply {
            listFiles()?.forEach { it.delete() } // only the zip being shared is kept
        })
        val uri = FileProvider.getUriForFile(appContext, appContext.packageName + ".ridelogs", zip)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "RiderLink ride log ${ride.name}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Share ride log").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    // --- What gets written -------------------------------------------------------------------

    private fun header(role: RideRole?): List<String> {
        val version = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        }.getOrNull()
        val s = ride.state.value
        return listOf(
            "ride log started: RiderLink $version${if (debugBuild) " (debug)" else ""}",
            "phone ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
            "role $role, network ${s.networkKind}, rider ${profile.displayName}",
            "capture ${engine.captureSettings}",
            "talk ${describe(talk.value)}",
            "route ${describe(route.value)}"
        )
    }

    private var lastRide: RideState? = null

    private fun logRide(s: RideState) {
        val before = lastRide
        lastRide = s
        if (before == null || before.phase != s.phase) recorder.event("ride phase ${s.phase}")
        val links = s.links.joinToString { "${it.kind} ${it.status}${if (it.onCall) " on call" else ""}" }
        if (before == null || before.links != s.links) recorder.event("links [$links]")
        val roster = s.roster.map { r ->
            buildString {
                append(r.riderId).append(' ').append(r.name)
                if (r.isHost) append(" host")
                if (r.isSafari) append(" iPhone")
                if (r.reconnecting) append(" reconnecting")
                if (r.onCall) append(" on call")
                if (r.hostMuted) append(" muted by host")
                if (r.recording) append(" recording")
            }
        }
        val beforeRoster = before?.roster?.map { "${it.riderId} ${it.name} ${it.isHost} ${it.isSafari} ${it.reconnecting} ${it.onCall} ${it.hostMuted} ${it.recording}" }
        val nowRoster = s.roster.map { "${it.riderId} ${it.name} ${it.isHost} ${it.isSafari} ${it.reconnecting} ${it.onCall} ${it.hostMuted} ${it.recording}" }
        if (beforeRoster != nowRoster) recorder.event("roster [${roster.joinToString("; ")}]")
        if (before?.nowPlaying != s.nowPlaying) recorder.event("music ${s.nowPlaying ?: "stopped"}")
    }

    private suspend fun sampleEverySecond() {
        while (scope.isActive) {
            delay(1_000)
            runCatching { recorder.telemetry(sample()) }
        }
    }

    private fun sample(): String {
        val r = route.value
        val t = talk.value
        val speech = engine.speech.reading()
        val s = ride.state.value
        val stats = ride.stats.value.links.joinToString(" ") { l ->
            "%s(rtt=%d loss=%.1f rx=%d)".format(Locale.US, l.kind, l.stats.rttMs, l.stats.packetLossPercent, l.stats.packetsReceived)
        }
        val speaking = s.roster.filter { it.speaking }.joinToString(",") { it.name }
        // Mouth to ear without Bluetooth: the other phone's send side (same app and ride kind, so the
        // same as ours) + half the round trip + our receive buffer and playback.
        val rtt = ride.stats.value.links.maxOfOrNull { it.stats.rttMs } ?: 0L
        val sendMs = engine.sendDelayMs()
        val delays = engine.receiveDelaysMs().joinToString(",") { rx -> (sendMs + rtt / 2 + rx).toString() }.ifEmpty { "-" }
        return String.format(
            Locale.US,
            "voice speaking=%s floor=%.1f level=%.1f gain=%.1f muted=%s ptt=%s route=%s mic=%s jitter=%d mixUs=%d | links %s | talking [%s] | rx %s | enc %s | delay ms (excl. Bluetooth) send=%d each=[%s] | phone %s",
            speech.speaking, speech.noiseFloorDb, speech.levelDb, engine.voiceLevel.gainDb, t.isMuted, t.isPttTransmitting,
            r.routeType, r.mic?.name ?: "?", engine.jitterBuffer.currentDepthFrames,
            if (s.role == RideRole.HOST) engine.lastMixTickMicros else 0L,
            stats.ifEmpty { "-" }, speaking, engine.receiveSummary(), engine.encodeSummary(), sendMs, delays, phone()
        )
    }

    private val power = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private fun phone(): String {
        val battery = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.let { b ->
            val l = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (l >= 0 && scale > 0) l * 100 / scale else -1
        } ?: -1
        val tempC = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -10_000) ?: -10_000) / 10.0
        val thermal = runCatching { power.currentThermalStatus }.getOrDefault(-1)
        @Suppress("DEPRECATION")
        val rssi = runCatching { wifi.connectionInfo?.rssi }.getOrNull()
        return String.format(Locale.US, "battery=%d%% batteryTemp=%.1fC thermal=%d wifiRssi=%s", level, tempC, thermal, rssi ?: "?")
    }

    private fun describe(r: AudioRouteState): String =
        "${r.routeType} \"${r.deviceName}\" mic=${r.mic?.name ?: "?"}" +
            (if (r.headsetHasNoMic) " no-headset-mic" else "") + (if (r.micPending) " mic-pending" else "") +
            (if (r.usingPhoneMicWithHeadset) " phone-mic-with-headset" else "")

    private fun describe(t: TalkControlState): String =
        "mode=${t.mode} muted=${t.isMuted} sensitivity=${t.micSensitivity} callPaused=${t.isLocalCallPaused} peerOnCall=${t.isPeerOnCall}"
}
