package com.riderlink.intercom.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AudioRouteType {
    BLUETOOTH_HEADSET,
    WIRED_HEADSET,
    PHONE_SPEAKER
}

/** The mic the intercom is actually recording from, as Android reports it. */
data class RoutedMic(val name: String, val onHeadset: Boolean)

data class AudioRouteState(
    val routeType: AudioRouteType = AudioRouteType.PHONE_SPEAKER,
    val deviceName: String = "Phone Speaker",
    val isSpeakerFallback: Boolean = true,
    /** Null until the recorder reports which mic it opened (some phones never do). */
    val mic: RoutedMic? = null,
    /** The headset is plain headphones, so the phone's mic is the only one. */
    val headsetHasNoMic: Boolean = false,
    /** Still waiting for the headset's mic to show up (Bluetooth connects in steps). */
    val micPending: Boolean = false
) {
    /** A headset with a mic is in use but the voice still comes from the phone's own mic. */
    val usingPhoneMicWithHeadset: Boolean
        get() = !isSpeakerFallback && !headsetHasNoMic && !micPending && mic != null && !mic.onHeadset
}

/**
 * Automatically routes intercom voice to Bluetooth HFP/SCO or wired/USB-C earphones
 * with live mid-ride hot-swap, falling back to phone speaker only when no headset exists.
 *
 * The mic follows the headset: [preferredMic] is the headset's own mic (the audio engine points
 * its recorder at it and reopens the mic when it changes), and [onMicRouted] reports the mic
 * Android actually used, so the ride screen can say when the phone's mic is still live.
 *
 * Threads: everything runs on its own "RiderLink-Route" thread. Asking Android for a Bluetooth
 * route can block for most of a second while the headset connects, which froze the ride screen
 * when it ran on the main thread. The public methods only post; [routeState] and [preferredMic]
 * are flows anyone can read.
 */
class HeadsetRouteManager(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _routeState = MutableStateFlow(AudioRouteState())
    val routeState: StateFlow<AudioRouteState> = _routeState.asStateFlow()

    private val _preferredMic = MutableStateFlow<AudioDeviceInfo?>(null)

    /** The headset mic the recorder should use; null lets Android pick (the phone's mic). */
    val preferredMic: StateFlow<AudioDeviceInfo?> = _preferredMic.asStateFlow()

    private val routeThread = HandlerThread("RiderLink-Route").apply { start() }
    private val routeHandler = Handler(routeThread.looper)
    private var started = false
    private var suspendedForCall = false

    /** Android may refuse a route while Bluetooth is still connecting; we try again a few times. */
    private var routeRetries = 0
    private var retryScheduledThisPass = false
    private val retryRoute = Runnable { if (started && !suspendedForCall) updateBestRoute(isRetry = true) }

    /** Android 10–11: we asked for SCO, and whether its audio link is actually up. */
    private var legacyScoRequested = false
    private var legacyScoConnected = false
    private var scoReceiverRegistered = false
    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val state = intent?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)
            val connected = state == AudioManager.SCO_AUDIO_STATE_CONNECTED
            if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED && legacyScoRequested) {
                legacyScoRequested = false
                legacyScoConnected = false
                if (started && !suspendedForCall) updateBestRoute(isRetry = true)
                return
            }
            if (connected == legacyScoConnected) return
            legacyScoConnected = connected
            if (connected) reopenWatch?.back("SCO audio connected")
            // The SCO mic is listed once the link is up; pick it now instead of waiting for a retry.
            if (started && !suspendedForCall) updateBestRoute(isRetry = !connected)
        }
    }

    private var commDeviceListener: Any? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (started && !suspendedForCall) updateBestRoute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (started && !suspendedForCall) updateBestRoute()
        }
    }

    fun start() {
        routeHandler.post { startOnRouteThread() }
    }

    fun suspendForCellularCall() {
        routeHandler.post { suspendOnRouteThread() }
    }

    fun resumeAfterCellularCall() {
        routeHandler.post { resumeOnRouteThread() }
    }

    fun stop() {
        routeHandler.post { stopOnRouteThread() }
    }

    private fun startOnRouteThread() {
        if (started) return
        started = true
        suspendedForCall = false
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.registerAudioDeviceCallback(deviceCallback, routeHandler)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerCommDeviceListener()
        } else {
            registerScoReceiver()
        }
        updateBestRoute()
    }

    private fun suspendOnRouteThread() {
        if (!started || suspendedForCall) return
        suspendedForCall = true
        routeHandler.removeCallbacks(retryRoute)
        clearActiveCommunicationRoute()
        audioManager.mode = AudioManager.MODE_NORMAL
    }

    private fun resumeOnRouteThread() {
        if (!started || !suspendedForCall) return
        suspendedForCall = false
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        updateBestRoute()
    }

    private fun stopOnRouteThread() {
        if (!started) return
        started = false
        suspendedForCall = false
        routeHandler.removeCallbacks(retryRoute)
        holdRouteForReopen = false
        reopenWatch?.stopListening()
        reopenWatch = null
        try {
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: Exception) {
        }
        unregisterCommDeviceListener()
        unregisterScoReceiver()
        clearActiveCommunicationRoute()
        audioManager.mode = AudioManager.MODE_NORMAL
        _preferredMic.value = null
        _routeState.value = AudioRouteState()
    }

    /**
     * From the audio engine (any thread): the mic its recorder ended up on. A null (not routed
     * yet, or a phone that doesn't say) is ignored, so the ride screen never guesses.
     */
    fun onMicRouted(mic: AudioDeviceInfo?) {
        if (mic == null) return
        val routed = RoutedMic(
            name = if (HeadsetMic.isHeadsetMic(mic.type)) {
                mic.displayName()?.let { "$it mic" } ?: "Headset mic"
            } else {
                "Phone mic"
            },
            onHeadset = HeadsetMic.isHeadsetMic(mic.type)
        )
        routeHandler.post {
            if (started) _routeState.value = _routeState.value.copy(mic = routed)
        }
    }

    // --- Debug builds: reopen the headset's call audio (Telephone band test, ticket 16) ------------

    /** While a debug reopen waits out its gap, nothing may set the route again. */
    private var holdRouteForReopen = false

    /** The reopen in progress, waiting for the headset's call audio to come back. */
    private var reopenWatch: ReopenWatch? = null

    private inner class ReopenWatch(val startedAt: Long, val log: (String) -> Unit) {
        private var listener: Any? = null

        fun listenForDevice() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
            val l = AudioManager.OnCommunicationDeviceChangedListener { device ->
                if (device != null && HeadsetMic.isBluetoothHeadset(device.type)) {
                    back("call device is ${device.displayName() ?: "the headset"} again")
                }
            }
            listener = l
            runCatching { audioManager.addOnCommunicationDeviceChangedListener({ routeHandler.post(it) }, l) }
        }

        fun back(what: String) {
            if (reopenWatch !== this) return
            reopenWatch = null
            log("reopen: $what after ${SystemClock.elapsedRealtime() - startedAt} ms")
            stopListening()
        }

        fun stopListening() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
            val l = listener as? AudioManager.OnCommunicationDeviceChangedListener ?: return
            listener = null
            runCatching { audioManager.removeOnCommunicationDeviceChangedListener(l) }
        }
    }

    /**
     * Debug builds only: releases the Bluetooth headset's call audio, waits [gapMs], and asks for it
     * again, so the phone negotiates the codec afresh (ticket 16). Logs each step and how long the
     * call audio took to come back. Does nothing without a Bluetooth headset on the call route.
     */
    fun reopenCallAudioForDebug(gapMs: Long, log: (String) -> Unit) {
        routeHandler.post {
            if (!started || suspendedForCall) {
                log("reopen: no ride audio running")
                return@post
            }
            if (holdRouteForReopen) {
                log("reopen: already reopening")
                return@post
            }
            val onBluetooth = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.communicationDevice?.let { HeadsetMic.isBluetoothHeadset(it.type) } == true
            } else {
                legacyScoRequested
            }
            if (!onBluetooth) {
                log("reopen: the call audio isn't on a Bluetooth headset")
                return@post
            }
            reopenWatch?.stopListening()
            val watch = ReopenWatch(SystemClock.elapsedRealtime(), log)
            reopenWatch = watch
            holdRouteForReopen = true
            routeHandler.removeCallbacks(retryRoute)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { audioManager.clearCommunicationDevice() }
            } else {
                stopLegacySco()
            }
            log("reopen: released the headset's call audio; asking again in $gapMs ms")
            routeHandler.postDelayed({
                if (reopenWatch !== watch) return@postDelayed
                holdRouteForReopen = false
                if (!started || suspendedForCall) {
                    reopenWatch = null
                    return@postDelayed
                }
                watch.listenForDevice()
                updateBestRoute()
                log("reopen: asked for the headset's call audio again")
                // Give up on the stopwatch after a while; the mic routed lines still tell the story.
                routeHandler.postDelayed({
                    if (reopenWatch === watch) {
                        reopenWatch = null
                        watch.stopListening()
                        log("reopen: call audio not confirmed back within $REOPEN_WATCH_MS ms")
                    }
                }, REOPEN_WATCH_MS)
            }, gapMs)
        }
    }

    private fun updateBestRoute(isRetry: Boolean = false) {
        if (holdRouteForReopen) return
        routeHandler.removeCallbacks(retryRoute)
        retryScheduledThisPass = false
        if (!isRetry) routeRetries = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            updateRouteApi31()
        } else {
            updateRouteLegacy()
        }
    }

    /** Looks at the route again shortly; at most once per pass and [MAX_ROUTE_RETRIES] in all. */
    private fun scheduleRetry(): Boolean {
        if (retryScheduledThisPass) return true
        if (routeRetries >= MAX_ROUTE_RETRIES) return false
        routeRetries++
        retryScheduledThisPass = true
        routeHandler.postDelayed(retryRoute, ROUTE_RETRY_MS)
        return true
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerCommDeviceListener() {
        if (commDeviceListener != null) return
        val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            if (!started || suspendedForCall || holdRouteForReopen) return@OnCommunicationDeviceChangedListener
            val expected = _routeState.value.routeType
            val onBt = device != null && HeadsetMic.isBluetoothHeadset(device.type)
            val onWired = device != null && HeadsetMic.isWiredHeadset(device.type)
            val diverged = (expected == AudioRouteType.BLUETOOTH_HEADSET && !onBt) ||
                (expected == AudioRouteType.WIRED_HEADSET && !onWired)
            if (diverged) updateBestRoute(isRetry = true)
        }
        commDeviceListener = listener
        runCatching { audioManager.addOnCommunicationDeviceChangedListener({ routeHandler.post(it) }, listener) }
    }

    private fun unregisterCommDeviceListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val listener = commDeviceListener as? AudioManager.OnCommunicationDeviceChangedListener ?: return
        commDeviceListener = null
        runCatching { audioManager.removeOnCommunicationDeviceChangedListener(listener) }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun updateRouteApi31() {
        val devices = audioManager.availableCommunicationDevices
        val btDevice = devices.firstOrNull { HeadsetMic.isBluetoothHeadset(it.type) }
        val wiredDevice = devices.firstOrNull { HeadsetMic.isWiredHeadset(it.type) }
        val speakerDevice = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

        val chosen = btDevice ?: wiredDevice ?: speakerDevice
        var pendingRetry = false
        if (chosen != null) {
            val accepted = try {
                audioManager.setCommunicationDevice(chosen)
            } catch (_: Exception) {
                false
            }
            // Android can say yes and still not switch (Bluetooth not ready yet): check, and retry.
            if (!accepted || audioManager.communicationDevice?.id != chosen.id) {
                pendingRetry = scheduleRetry()
            }
        }

        val targetHeadset = btDevice ?: wiredDevice
        val published = if (targetHeadset != null && !pendingRetry && audioManager.communicationDevice?.id != targetHeadset.id) {
            val active = audioManager.communicationDevice
            if (active != null && (HeadsetMic.isBluetoothHeadset(active.type) || HeadsetMic.isWiredHeadset(active.type))) {
                active
            } else {
                null
            }
        } else {
            targetHeadset
        }
        publishRoute(published)
    }

    @Suppress("DEPRECATION")
    private fun updateRouteLegacy() {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val btDevice = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val wiredDevice = outputs.firstOrNull { HeadsetMic.isWiredHeadset(it.type) }

        when {
            btDevice != null -> {
                audioManager.isSpeakerphoneOn = false
                if (!legacyScoRequested) {
                    // Once per headset: SCO counts its clients on some versions, so no repeats.
                    try {
                        audioManager.startBluetoothSco()
                        audioManager.isBluetoothScoOn = true
                        legacyScoRequested = true
                    } catch (_: Exception) {
                    }
                }
                // SCO connects asynchronously; the receiver re-runs this once the link is up.
                if (!legacyScoConnected) scheduleRetry()
            }
            wiredDevice != null -> {
                stopLegacySco()
                audioManager.isSpeakerphoneOn = false
            }
            else -> {
                stopLegacySco()
                audioManager.isSpeakerphoneOn = true
            }
        }
        publishRoute(btDevice ?: wiredDevice)
    }

    /** Publishes the route for [headset] (null: speaker) and picks the mic that goes with it. */
    private fun publishRoute(headset: AudioDeviceInfo?) {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val pick = if (headset == null) {
            HeadsetMic.Pick.PhoneDefault
        } else {
            HeadsetMic.pick(
                headset.type,
                headset.address.orEmpty(),
                inputs.map { MicCandidate(it.id, it.type, it.address.orEmpty()) }
            )
        }
        val mic = (pick as? HeadsetMic.Pick.Use)?.let { use -> inputs.firstOrNull { it.id == use.mic.id } }
        val micChanged = _preferredMic.value?.id != mic?.id
        if (micChanged) _preferredMic.value = mic
        // A Bluetooth headset's mic is often listed a moment after its speaker.
        val waitingForMic = headset != null && pick == HeadsetMic.Pick.PhoneDefault && scheduleRetry()

        val previous = _routeState.value
        // The engine reopens the mic for a new preferred mic; until it reports, we don't know.
        val routedMic = if (micChanged) null else previous.mic
        _routeState.value = when (headset) {
            null -> AudioRouteState(mic = routedMic)
            else -> {
                val isBt = HeadsetMic.isBluetoothHeadset(headset.type)
                AudioRouteState(
                    routeType = if (isBt) AudioRouteType.BLUETOOTH_HEADSET else AudioRouteType.WIRED_HEADSET,
                    deviceName = headset.displayName() ?: if (isBt) "Bluetooth Headset" else "Wired Headset",
                    isSpeakerFallback = false,
                    mic = routedMic,
                    headsetHasNoMic = pick == HeadsetMic.Pick.HeadsetHasNoMic,
                    micPending = waitingForMic
                )
            }
        }
    }

    private fun clearActiveCommunicationRoute() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                audioManager.clearCommunicationDevice()
            } catch (_: Exception) {
            }
        } else {
            stopLegacySco()
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
        }
    }

    @Suppress("DEPRECATION")
    private fun stopLegacySco() {
        if (!legacyScoRequested) return
        legacyScoRequested = false
        legacyScoConnected = false
        try {
            audioManager.isBluetoothScoOn = false
            audioManager.stopBluetoothSco()
        } catch (_: Exception) {
        }
    }

    private fun registerScoReceiver() {
        if (scoReceiverRegistered) return
        ContextCompat.registerReceiver(
            appContext,
            scoReceiver,
            IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
            null,
            routeHandler,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        scoReceiverRegistered = true
    }

    private fun unregisterScoReceiver() {
        if (!scoReceiverRegistered) return
        scoReceiverRegistered = false
        try {
            appContext.unregisterReceiver(scoReceiver)
        } catch (_: Exception) {
        }
    }

    private fun AudioDeviceInfo.displayName(): String? = productName?.toString()?.takeIf { it.isNotBlank() }

    private companion object {
        const val MAX_ROUTE_RETRIES = 5
        const val ROUTE_RETRY_MS = 600L
        const val REOPEN_WATCH_MS = 5_000L
    }
}
