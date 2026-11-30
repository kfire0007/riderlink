package com.riderlink.intercom.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.riderlink.intercom.audio.CaptureSettings
import com.riderlink.intercom.audio.IntercomAudioEngine
import com.riderlink.intercom.service.HeadsetRouteManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Debug builds only: the tools for the capture A/B (ticket 15) and the Telephone band reopen test
 * (ticket 16). Everything is logged under `adb logcat -s RiderLink-Capture` and also written to
 * `files/capture.log` (some phones drop an app's logcat lines). Pull it with
 * `adb exec-out run-as com.riderlink.intercom cat files/capture.log`.
 *
 * - [SET_CAPTURE_ACTION] picks the mic setting and effects; the open mic reopens with them. Extras
 *   (strings, any subset): `source` = voice_communication | voice_recognition | unprocessed,
 *   `aec` / `agc` / `ns` = default | on | off, or `reset` = true for the normal settings.
 * - [REOPEN_CALL_AUDIO_ACTION] releases the Bluetooth headset's call audio and asks for it again
 *   after `gap_ms` (int extra, default [DEFAULT_REOPEN_GAP_MS]).
 *
 * Each time the mic opens it logs what it opened with, then what Android says actually runs for
 * that recording (device, source, effects, whether it is silenced), again whenever that changes.
 */
class CaptureDebugTools(
    context: Context,
    private val engine: IntercomAudioEngine,
    private val headset: HeadsetRouteManager,
    /** Also gets every line (the ride logger's events). */
    private val sink: (String) -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val logFile = File(appContext.filesDir, "capture.log").apply { delete() }
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** The audio session of the recorder now open (main thread). */
    private var sessionId = 0
    private var lastRecordingLine: String? = null

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            logRecording(configs.orEmpty())
        }
    }

    fun install() {
        engine.onCaptureOpened = { session, report ->
            mainHandler.post { onCaptureOpened(session, report) }
        }
        audioManager.registerAudioRecordingCallback(recordingCallback, mainHandler)
        register(SET_CAPTURE_ACTION) { onSetCapture(it) }
        register(REOPEN_CALL_AUDIO_ACTION) { intent ->
            val gap = intent.getIntExtra("gap_ms", DEFAULT_REOPEN_GAP_MS.toInt()).toLong().coerceIn(0L, 10_000L)
            headset.reopenCallAudioForDebug(gap) { line -> mainHandler.post { log(line) } }
        }
        log("capture tools ready; settings ${engine.captureSettings}")
    }

    private fun register(action: String, onReceive: (Intent) -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) = onReceive(intent)
        }
        ContextCompat.registerReceiver(
            appContext,
            receiver,
            IntentFilter(action),
            ContextCompat.RECEIVER_EXPORTED // adb's shell sends it; debug builds only
        )
    }

    private fun onSetCapture(intent: Intent) {
        val next = if (intent.getStringExtra("reset")?.lowercase() == "true") {
            Result.success(CaptureSettings.DEFAULT)
        } else {
            engine.captureSettings.with(
                source = intent.getStringExtra("source"),
                aec = intent.getStringExtra("aec"),
                agc = intent.getStringExtra("agc"),
                ns = intent.getStringExtra("ns")
            )
        }
        next.onSuccess { settings ->
            log("set capture: $settings (the open mic reopens with it)")
            engine.setCaptureSettings(settings)
        }.onFailure { log("set capture refused: ${it.message}; still ${engine.captureSettings}") }
    }

    private fun onCaptureOpened(session: Int, report: String) {
        sessionId = session
        lastRecordingLine = null
        val unprocessed = runCatching {
            audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
        }.getOrNull()
        log("mic opened (session $session, asked ${engine.captureSettings}): $report; unprocessed supported=${unprocessed ?: "no"}")
        // The callback usually reports the new recording; look once more in case it doesn't.
        mainHandler.postDelayed({ logRecording(audioManager.activeRecordingConfigurations) }, RECHECK_MS)
    }

    private fun logRecording(configs: List<AudioRecordingConfiguration>) {
        val ours = configs.firstOrNull { it.clientAudioSessionId == sessionId } ?: return
        val device = ours.audioDevice
        val line = "android runs: device type ${device?.type} ${device?.productName}" +
            " source client=${ours.clientAudioSource} actual=${ours.audioSource}" +
            " effects=${ours.effects.map { it.name }} client effects=${ours.clientEffects.map { it.name }}" +
            " silenced=${ours.isClientSilenced}" +
            " format ${ours.format.sampleRate} Hz"
        if (line == lastRecordingLine) return
        lastRecordingLine = line
        log(line)
    }

    private fun log(line: String) {
        Log.i(TAG, line)
        sink(line)
        runCatching { logFile.appendText(clock.format(Date()) + " " + line + '\n') }
    }

    companion object {
        const val TAG = "RiderLink-Capture"
        const val SET_CAPTURE_ACTION = "com.riderlink.intercom.debug.SET_CAPTURE"
        const val REOPEN_CALL_AUDIO_ACTION = "com.riderlink.intercom.debug.REOPEN_CALL_AUDIO"
        const val DEFAULT_REOPEN_GAP_MS = 1_000L
        private const val RECHECK_MS = 1_000L
    }
}
