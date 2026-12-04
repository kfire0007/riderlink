package com.riderlink.intercom.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.riderlink.intercom.databinding.ItemRiderBinding
import java.util.Locale
import kotlinx.coroutines.delay
import androidx.appcompat.app.AlertDialog
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.riderlink.intercom.R
import com.riderlink.intercom.RiderLinkApp
import com.riderlink.intercom.databinding.ActivityRideBinding
import com.riderlink.intercom.music.MusicProgress
import com.riderlink.intercom.protocol.MusicCommand
import com.riderlink.intercom.music.MusicState
import com.riderlink.intercom.music.RepeatMode
import com.riderlink.intercom.oem.BatteryOptimizationHelper
import com.riderlink.intercom.ride.LinkKind
import com.riderlink.intercom.ride.LinkStatus
import com.riderlink.intercom.ride.RideKind
import com.riderlink.intercom.ride.RideOutcome
import com.riderlink.intercom.ride.RidePhase
import com.riderlink.intercom.ride.RideRole
import com.riderlink.intercom.ride.RideState
import com.riderlink.intercom.ride.RideStats
import com.riderlink.intercom.ride.RosterRider
import com.riderlink.intercom.service.AudioRouteState
import com.riderlink.intercom.service.AudioRouteType
import com.riderlink.intercom.service.TalkControlState
import com.riderlink.intercom.service.TalkMode
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class RideActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRideBinding
    private lateinit var diagnosticsDrawer: LiveDiagnosticsDrawer
    private val app by lazy { RiderLinkApp.from(this) }
    private var leaving = false
    private var shownRoster: List<RosterRider>? = null

    /** Group host: the Invite sheet (spec 8.4), made on first use. */
    private var inviteSheet: InviteSheet? = null

    /** Talk mode, mic sensitivity, Sun mode, Diagnostics. */
    private lateinit var settingsSheet: RideSettingsSheet
    private var addMusicDialog: AlertDialog? = null
    private var hostActionDialog: AlertDialog? = null
    private var pocketMode = false
    private var renderingMusicVolume = false

    /** Two-way host: when to stop showing "another phone tried to join" (ADR 0006). */
    private var refusedSeen = 0
    private var refusedAlertUntil = 0L

    /**
     * The Host picks songs, or a whole folder, with the system picker. Android's grant lasts until
     * the phone restarts, longer than the in-memory queue, so nothing is kept beyond that.
     */
    private val pickMusic = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) app.music.add(uris)
    }
    private val pickMusicFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) app.music.addFolder(tree)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRideBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets()

        diagnosticsDrawer = LiveDiagnosticsDrawer(this, binding.diagnosticsDrawer)
        val voice = app.voice
        // RiderLink plays voice and group music through the call volume, not the media volume:
        // make the volume keys move that one on this screen, even between sounds.
        volumeControlStream = AudioManager.STREAM_VOICE_CALL

        binding.btnCockpitCenter.setOnClickListener {
            if (voice.talkControlState.value.mode == TalkMode.HANDS_FREE) {
                val feedback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    HapticFeedbackConstants.CONFIRM
                } else {
                    HapticFeedbackConstants.VIRTUAL_KEY
                }
                it.performHapticFeedback(feedback)
                voice.toggleMute()
            }
        }

        binding.btnCockpitCenter.setOnTouchListener { view, event ->
            if (voice.talkControlState.value.mode != TalkMode.PUSH_TO_TALK) {
                return@setOnTouchListener false
            }
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    voice.setPttPressed(true)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY_RELEASE)
                    voice.setPttPressed(false)
                    true
                }
                else -> false
            }
        }

        settingsSheet = RideSettingsSheet(
            this,
            onMusicControl = { allowed -> app.ride.setMusicControlAllowed(allowed) },
            onTalkMode = { mode -> if (voice.talkControlState.value.mode != mode) voice.setTalkMode(mode) },
            onMicSensitivity = { s -> if (voice.talkControlState.value.micSensitivity != s) voice.setMicSensitivity(s) },
            onToggleDiagnostics = {
                val root = binding.diagnosticsDrawer.root
                root.visibility = if (root.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                if (root.visibility == View.VISIBLE) binding.rideScroll.post { binding.rideScroll.smoothScrollTo(0, root.top) }
            }
        )
        binding.btnRideSettings.setOnClickListener { settingsSheet.show(voice.talkControlState.value, app.ride.state.value) }

        binding.btnSunMode.setIconResource(if (SunMode.isOn(this)) R.drawable.ic_moon else R.drawable.ic_sun)
        binding.btnSunMode.setOnClickListener { SunMode.set(this, !SunMode.isOn(this)) }

        binding.btnPocketMode.setOnClickListener { setPocketMode(true) }
        binding.pocketOverlay.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            setPocketMode(false)
            true
        }
        if (savedInstanceState?.getBoolean(STATE_POCKET) == true) setPocketMode(true)

        binding.alertCard.setOnClickListener { onAlertAction() }
        binding.btnAlertAction.setOnClickListener { onAlertAction() }

        setUpMusicCard()
        setUpRideLogger()
        binding.btnInvite.setOnClickListener {
            val sheet = inviteSheet ?: InviteSheet(this).also { inviteSheet = it }
            sheet.show(app.ride.state.value)
        }

        // A tap only explains; holding ends the ride, so a pocket tap can't.
        binding.btnEndRide.setOnClickListener {
            val feedback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.REJECT
            } else {
                HapticFeedbackConstants.LONG_PRESS
            }
            it.performHapticFeedback(feedback)
            Toast.makeText(this, R.string.end_ride_hold_hint, Toast.LENGTH_SHORT).show()
        }
        binding.btnEndRide.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            app.ride.end()
            goHome()
            true
        }

        observeRide()
        observeMicLevelAndClock()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_POCKET, pocketMode)
    }

    override fun onStop() {
        pulses.forEach { it.cancel() }
        pulses.clear()
        shownRoster = null
        super.onStop()
    }

    override fun onDestroy() {
        addMusicDialog?.dismiss()
        addMusicDialog = null
        hostActionDialog?.dismiss()
        hostActionDialog = null
        if (::settingsSheet.isInitialized) settingsSheet.dismiss()
        inviteSheet?.dismiss()
        queueSheetOrNull?.dismiss()
        librarySheetOrNull?.dismiss()
        super.onDestroy()
    }

    /**
     * Pocket mode: a black, dimmed screen that ignores every touch until held, so a phone in a pocket
     * or on a mount can't mute or end the ride by accident. The screen stays on, so the volume keys
     * still work for push-to-talk.
     */
    private fun setPocketMode(on: Boolean) {
        pocketMode = on
        binding.pocketOverlay.visibility = if (on) View.VISIBLE else View.GONE
        val attrs = window.attributes
        attrs.screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = attrs
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            settingsSheet.dismiss()
            inviteSheet?.dismiss()
            queueSheetOrNull?.takeIf { it.isShowing }?.dismiss()
            librarySheetOrNull?.dismiss()
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** The alert's action: Retry when the link is gone, the call-volume slider when it is low. */
    private fun onAlertAction() {
        val ride = app.ride.state.value
        if (ride.role == RideRole.PEER && ride.rejoinAttempts >= RESCAN_AFTER_ATTEMPTS &&
            (ride.phase is RidePhase.NetworkLost || ride.phase is RidePhase.Failed)
        ) {
            // Scan the Host's new code: joining it starts the new ride and stops the old retries. The
            // retries go on meanwhile; if the old link comes back, the pairing screen opens the ride again.
            if (leaving) return
            leaving = true
            rideStartedAt = 0L
            startActivity(Intent(this, PairActivity::class.java).apply { putExtra(PairActivity.EXTRA_ROLE, RideRole.PEER.name) })
            finish()
            return
        }
        if (callVolumeIsLow()) {
            // Show Android's own call-volume slider so the rider can turn it up.
            audioManager.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
        }
        if (ride.phase is RidePhase.NetworkLost || ride.phase is RidePhase.Failed) {
            if (ride.role == RideRole.HOST) {
                // A Host retry issues a new invitation, which only the pairing screen can show.
                goToHostPairing()
            } else {
                app.ride.retry()
            }
        }
    }

    /** About 12 times a second: the ring around the talk switch; once a second, the ride clock. */
    private fun observeMicLevelAndClock() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var ticks = 0
                while (true) {
                    val talk = app.voice.talkControlState.value
                    val reading = app.voice.micReading
                    val sending = if (talk.mode == TalkMode.HANDS_FREE) !talk.isMuted else talk.isPttTransmitting
                    val level = if (sending) ((reading.levelDb - MIC_RING_FLOOR_DB) / (MIC_RING_TOP_DB - MIC_RING_FLOOR_DB)) else 0f
                    val color = when {
                        talk.mode == TalkMode.PUSH_TO_TALK -> R.color.signal_amber
                        else -> R.color.live_emerald
                    }
                    binding.micLevelRing.show(level, reading.speaking, ContextCompat.getColor(this@RideActivity, color))
                    if (pocketMode) renderPocket(talk)
                    if (ticks++ % 12 == 0) renderClock()
                    delay(80)
                }
            }
        }
    }

    private fun renderClock() {
        val ride = app.ride.state.value
        if (ride.isIdle) return
        val now = SystemClock.elapsedRealtime()
        if (rideStartedAt == 0L) rideStartedAt = now
        val s = (now - rideStartedAt) / 1000
        binding.txtRideClock.text = if (s >= 3600) {
            String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
        } else {
            String.format(Locale.US, "%d:%02d", s / 60, s % 60)
        }
    }

    private fun renderPocket(talk: TalkControlState) {
        val (text, color) = when {
            talk.mode == TalkMode.PUSH_TO_TALK && talk.isPttTransmitting -> R.string.ptt_active to POCKET_AMBER
            talk.mode == TalkMode.PUSH_TO_TALK -> R.string.ptt_idle to POCKET_GREY
            talk.isMuted -> R.string.mic_muted to POCKET_RED
            else -> R.string.mic_live to POCKET_GREEN
        }
        binding.txtPocketState.setText(text)
        binding.pocketDot.backgroundTintList = ColorStateList.valueOf(color)
    }

    /** The ride logger (ticket 21): the badge and Mark button, and the Diagnostics switch and share. */
    private fun setUpRideLogger() {
        val recording = app.voice.recording
        binding.btnMarkRide.setOnClickListener {
            app.voice.markRide("screen")
            Toast.makeText(this, R.string.mark_ride_done, Toast.LENGTH_SHORT).show()
        }
        val switch = binding.diagnosticsDrawer.switchRideRecorder
        if (recording.debugBuild) {
            switch.isChecked = true
            switch.isEnabled = false
            switch.setText(R.string.ride_recorder_debug_on)
        } else {
            switch.isChecked = recording.enabled
            // Takes effect from the next ride.
            switch.setOnCheckedChangeListener { _, on -> recording.enabled = on }
        }
        binding.diagnosticsDrawer.btnShareRideLog.setOnClickListener { RideLogShare.share(this, recording) }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                recording.recording.collect { on -> binding.rowRecording.visibility = if (on) View.VISIBLE else View.GONE }
            }
        }
    }

    /** The Host's queue: every song, tap to play, remove, reorder (made on first use). */
    private var queueSheetOrNull: MusicQueueSheet? = null
    private val queueSheet: MusicQueueSheet
        get() = queueSheetOrNull ?: MusicQueueSheet(this, app.music) { showAddMusic() }.also { queueSheetOrNull = it }

    /** Android's music library: albums, artists, playlists, songs. */
    private var librarySheetOrNull: MusicLibrarySheet? = null
    private val librarySheet: MusicLibrarySheet
        get() = librarySheetOrNull ?: MusicLibrarySheet(this) { uris, _ -> app.music.add(uris) }.also { librarySheetOrNull = it }

    private fun showAddMusic() {
        addMusicDialog?.dismiss()
        addMusicDialog = AlertDialog.Builder(this)
            .setTitle(R.string.music_add)
            .setItems(
                arrayOf(getString(R.string.music_add_library), getString(R.string.music_add_songs), getString(R.string.music_add_folder))
            ) { _, which ->
                when (which) {
                    0 -> librarySheet.show()
                    else -> runCatching { if (which == 1) pickMusic.launch(arrayOf("audio/*")) else pickMusicFolder.launch(null) }
                        .onFailure { Toast.makeText(this, R.string.music_pick_failed, Toast.LENGTH_LONG).show() }
                }
            }
            .show()
    }

    private fun setUpMusicCard() {
        binding.btnMusicAdd.setOnClickListener { showAddMusic() }
        binding.btnMusicQueue.setOnClickListener { queueSheet.show() }
        binding.txtNowPlaying.setOnClickListener {
            if (app.ride.state.value.role == RideRole.HOST && app.music.state.value.queue.isNotEmpty()) queueSheet.show()
        }
        // The Host plays its own player; another rider asks the Host, when the Host allows it.
        fun transport(command: MusicCommand, onHost: () -> Unit) {
            if (app.ride.state.value.role == RideRole.HOST) onHost() else app.ride.sendMusicCommand(command)
        }
        binding.btnMusicPlay.setOnClickListener { transport(MusicCommand.PLAY_PAUSE) { app.music.togglePlay() } }
        binding.btnMusicNext.setOnClickListener { transport(MusicCommand.NEXT) { app.music.next() } }
        binding.btnMusicPrevious.setOnClickListener { transport(MusicCommand.PREVIOUS) { app.music.previous() } }
        binding.btnMusicShuffle.setOnClickListener { app.music.toggleShuffle() }
        binding.btnMusicRepeat.setOnClickListener { app.music.cycleRepeat() }
        binding.sliderMusicVolume.addOnChangeListener { _, value, fromUser ->
            val vol = value.toInt().coerceIn(0, 100)
            binding.txtMusicVolumeValue.text = if (vol == 0) getString(R.string.music_level_off) else "$vol%"
            if (fromUser && !renderingMusicVolume) {
                app.profile.musicVolume = vol
                if (app.ride.musicVolume.value != vol) app.ride.setMusicVolume(vol)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (app.voice.handleHardwareKeyDown(keyCode, event?.repeatCount ?: 0)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (app.voice.handleHardwareKeyUp(keyCode)) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun observeRide() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(app.ride.state, app.music.state, app.ride.musicVolume, app.music.progress) { ride, player, volume, progress ->
                        { renderMusic(ride, player, volume, progress) }
                    }.collect { it() }
                }
                combine(
                    app.ride.state,
                    app.ride.stats,
                    app.voice.audioRouteState,
                    app.voice.talkControlState
                ) { ride, stats, route, talk -> Snapshot(ride, stats, route, talk) }
                    .collect { s ->
                        if (s.ride.isIdle) {
                            when (s.ride.lastOutcome) {
                                RideOutcome.EndedByHost ->
                                    Toast.makeText(this@RideActivity, "The Host ended the ride.", Toast.LENGTH_LONG).show()
                                RideOutcome.RemovedByHost ->
                                    Toast.makeText(this@RideActivity, R.string.toast_removed_by_host, Toast.LENGTH_LONG).show()
                                RideOutcome.GaveUpAfterLinkLost ->
                                    Toast.makeText(this@RideActivity, R.string.toast_gave_up_after_link_lost, Toast.LENGTH_LONG).show()
                                else -> Unit
                            }
                            goHome()
                            return@collect
                        }
                        if (s.ride.role == RideRole.HOST && s.ride.phase == RidePhase.WaitingForPeers) {
                            // Every Peer left: show the invitation again so they can rejoin.
                            goToHostPairing()
                            return@collect
                        }
                        renderCockpit(s.ride, s.stats, s.route, s.talk)
                        renderRoster(s.ride)
                        renderInvite(s.ride)
                        diagnosticsDrawer.render(
                            s.ride,
                            s.stats,
                            s.route,
                            LiveDiagnosticsDrawer.DeviceStatus(
                                wakeLockHeld = app.locks.isWakeLockHeld,
                                wifiLockHeld = app.locks.isWifiLockHeld,
                                batteryExempt = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(this@RideActivity),
                                jitterDepthFrames = app.voice.jitterDepthFrames,
                                mixTickMicros = if (s.ride.role == RideRole.HOST) app.voice.mixTickMicros else 0L,
                                mic = app.voice.micReading
                            )
                        )
                    }
            }
        }
    }

    private fun goHome() {
        if (leaving) return
        leaving = true
        rideStartedAt = 0L
        startActivity(Intent(this, HomeActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        })
        finish()
    }

    /** The pairing screen picks up the running ride's network and retries it if it failed. */
    private fun goToHostPairing() {
        if (leaving) return
        leaving = true
        rideStartedAt = 0L
        startActivity(Intent(this, PairActivity::class.java).apply {
            putExtra(PairActivity.EXTRA_ROLE, RideRole.HOST.name)
        })
        finish()
    }

    private fun renderCockpit(ride: RideState, stats: RideStats, route: AudioRouteState, talk: TalkControlState) {
        // Header: which ride
        binding.txtRideTitle.setText(if (ride.kind == RideKind.TWO_WAY) R.string.ride_title_two_way else R.string.ride_title_group)

        // Link: signal bars from the worst link's round trip and loss
        val phase = ride.phase
        val (linkText, linkColor, bars) = when {
            ride.anyLinked -> {
                val worst = stats.links.maxByOrNull { it.stats.rttMs }?.stats
                val rtt = worst?.rttMs ?: 0L
                val loss = worst?.packetLossPercent?.toDouble() ?: 0.0
                val level = when {
                    rtt < 60 && loss < 2 -> 4
                    rtt < 120 && loss < 5 -> 3
                    rtt < 250 && loss < 15 -> 2
                    else -> 1
                }
                Triple(getString(R.string.link_connected, rtt.toInt()), if (level >= 3) R.color.live_emerald else R.color.signal_amber, level)
            }
            ride.links.any { it.status == LinkStatus.RECONNECTING } ->
                Triple(getString(R.string.link_reconnecting), R.color.signal_amber, 1)
            phase == RidePhase.WaitingForPeers || phase == RidePhase.Linking ->
                Triple(getString(R.string.link_waiting), R.color.ink_slate, 0)
            else -> Triple(getString(R.string.link_offline), R.color.cutoff_crimson, 0)
        }
        binding.txtPillLink.text = linkText
        binding.txtPillLink.setTextColor(ContextCompat.getColor(this, linkColor))
        binding.imgLinkBars.setImageResource(SIGNAL_BARS[bars])
        binding.imgLinkBars.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, linkColor))

        // Audio: where it goes; amber when it isn't the headset
        val audioWarn = route.isSpeakerFallback || route.usingPhoneMicWithHeadset
        binding.txtPillAudio.setText(
            when (route.routeType) {
                AudioRouteType.BLUETOOTH_HEADSET -> R.string.audio_bluetooth
                AudioRouteType.WIRED_HEADSET -> R.string.audio_wired
                AudioRouteType.PHONE_SPEAKER -> R.string.audio_speaker
            }
        )
        binding.imgAudioRoute.setImageResource(
            if (route.routeType == AudioRouteType.PHONE_SPEAKER) R.drawable.ic_speaker else R.drawable.ic_headset
        )
        val audioColor = ContextCompat.getColor(this, if (audioWarn) R.color.signal_amber else R.color.ink_white)
        binding.txtPillAudio.setTextColor(audioColor)
        binding.imgAudioRoute.imageTintList = ColorStateList.valueOf(audioColor)

        settingsSheet.render(talk)

        // Two-way host: a phone was turned away just now.
        if (ride.refusedRiders > refusedSeen) {
            refusedSeen = ride.refusedRiders
            refusedAlertUntil = android.os.SystemClock.elapsedRealtime() + REFUSED_ALERT_MS
        }
        val refusedNow = android.os.SystemClock.elapsedRealtime() < refusedAlertUntil
        // One alert at a time, by priority: red when the link is gone, amber for the rest; an action
        // button when there is something to do about it.
        val alert: Alert? = when {
            refusedNow && ride.role == RideRole.HOST -> Alert(getString(R.string.warn_two_way_refused))
            talk.isLocalCallPaused -> Alert(getString(R.string.warn_local_on_call))
            talk.isPeerOnCall -> Alert(getString(R.string.warn_peer_on_call))
            ride.youAreHostMuted -> Alert(getString(R.string.warn_you_are_host_muted), error = true)
            // A Peer that keeps failing to get back: the Host has probably restarted its hotspot with a new name.
            ride.role == RideRole.PEER && ride.rejoinAttempts >= RESCAN_AFTER_ATTEMPTS &&
                (phase is RidePhase.NetworkLost || phase is RidePhase.Failed) ->
                Alert(getString(R.string.warn_rescan_host), error = true, action = R.string.alert_scan)
            phase is RidePhase.NetworkLost -> Alert(phase.message, error = true, action = R.string.alert_retry)
            phase is RidePhase.Failed -> Alert(phase.message, error = true, action = R.string.alert_retry)
            ride.links.isNotEmpty() && !ride.anyLinked -> Alert(getString(R.string.warn_reconnecting), error = true)
            route.isSpeakerFallback -> Alert(getString(R.string.warn_speaker_fallback))
            route.headsetHasNoMic -> Alert(getString(R.string.warn_headset_has_no_mic))
            route.usingPhoneMicWithHeadset -> Alert(getString(R.string.warn_headset_mic_not_used))
            callVolumeIsLow() -> Alert(
                getString(
                    R.string.warn_call_volume_low,
                    audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL),
                    audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                ),
                action = R.string.alert_volume
            )
            ride.role == RideRole.HOST && app.voice.hostStruggling -> Alert(getString(R.string.warn_host_struggling))
            ride.role == RideRole.HOST && ride.links.count { it.kind == LinkKind.ANDROID } > CROWDED_AFTER_PEERS ->
                Alert(getString(R.string.warn_group_crowded, ride.links.count { it.kind == LinkKind.ANDROID } + 1))
            else -> null
        }
        renderAlert(alert)

        // Center cockpit switch
        if (talk.mode == TalkMode.HANDS_FREE) {
            if (talk.isMuted) {
                binding.btnCockpitCenter.setBackgroundResource(R.drawable.bg_cockpit_ring_muted)
                binding.txtCenterPrimary.setText(R.string.mic_muted)
                binding.txtCenterPrimary.setTextColor(ContextCompat.getColor(this, R.color.ink_white))
                binding.txtCenterSub.setText(R.string.mic_muted_sub)
                binding.txtCenterSub.setTextColor(ContextCompat.getColor(this, R.color.ink_slate))
            } else {
                binding.btnCockpitCenter.setBackgroundResource(R.drawable.bg_cockpit_ring_live)
                binding.txtCenterPrimary.setText(R.string.mic_live)
                binding.txtCenterPrimary.setTextColor(ContextCompat.getColor(this, R.color.ink_white))
                binding.txtCenterSub.setText(R.string.mic_live_sub)
                binding.txtCenterSub.setTextColor(ContextCompat.getColor(this, R.color.ink_slate))
            }
        } else {
            if (talk.isPttTransmitting) {
                binding.btnCockpitCenter.setBackgroundResource(R.drawable.bg_cockpit_ring_ptt_active)
                binding.txtCenterPrimary.setText(R.string.ptt_active)
                binding.txtCenterPrimary.setTextColor(ContextCompat.getColor(this, R.color.on_signal))
                binding.txtCenterSub.setText(R.string.ptt_active_sub)
                binding.txtCenterSub.setTextColor(ContextCompat.getColor(this, R.color.on_signal))
            } else {
                binding.btnCockpitCenter.setBackgroundResource(R.drawable.bg_cockpit_ring_ptt_idle)
                binding.txtCenterPrimary.setText(R.string.ptt_idle)
                binding.txtCenterPrimary.setTextColor(ContextCompat.getColor(this, R.color.ink_white))
                binding.txtCenterSub.setText(R.string.ptt_idle_sub)
                binding.txtCenterSub.setTextColor(ContextCompat.getColor(this, R.color.ink_slate))
            }
        }
    }

    private data class Alert(val text: String, val error: Boolean = false, val action: Int? = null)

    private fun renderAlert(alert: Alert?) {
        if (alert == null) {
            binding.alertCard.visibility = View.GONE
            return
        }
        binding.alertCard.visibility = View.VISIBLE
        binding.alertCard.setBackgroundResource(if (alert.error) R.drawable.bg_error_strip else R.drawable.bg_alert_strip)
        binding.imgAlertIcon.setImageResource(if (alert.error) R.drawable.ic_error else R.drawable.ic_warning)
        binding.imgAlertIcon.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (alert.error) R.color.cutoff_crimson else R.color.signal_amber)
        )
        binding.txtRideAlert.text = alert.text
        binding.txtRideAlert.setTextColor(
            ContextCompat.getColor(this, if (alert.error) R.color.crimson_on_container else R.color.amber_on_container)
        )
        if (alert.action != null) {
            binding.btnAlertAction.visibility = View.VISIBLE
            binding.btnAlertAction.setText(alert.action)
            binding.btnAlertAction.setTextColor(
                ContextCompat.getColor(this, if (alert.error) R.color.cutoff_crimson else R.color.signal_amber)
            )
        } else {
            binding.btnAlertAction.visibility = View.GONE
        }
    }

    /** Group host only: the Invite button, and closing the sheet once a new rider has linked. */
    private fun renderInvite(ride: RideState) {
        val canInvite = ride.role == RideRole.HOST && ride.kind == RideKind.GROUP
        binding.btnInvite.visibility = if (canInvite) View.VISIBLE else View.GONE
        val sheet = inviteSheet ?: return
        if (!canInvite) { sheet.dismiss(); return }
        if (sheet.update(ride)) {
            sheet.dismiss()
            val name = ride.roster.lastOrNull { !it.isHost }?.name ?: getString(R.string.roster_rider_default)
            Toast.makeText(this, getString(R.string.invite_joined, name), Toast.LENGTH_SHORT).show()
        }
    }

    /** The group roster: one row per rider; on the Host, tapping a rider offers Mute and Remove. */
    private fun renderRoster(ride: RideState) {
        val twoWay = ride.kind == RideKind.TWO_WAY
        // A Two-way ride has no group roster: just the other rider, to show when they're speaking.
        val roster = if (twoWay) ride.roster.filter { !it.isYou } else ride.roster
        if (roster == shownRoster) return
        shownRoster = roster
        binding.panelRoster.visibility = if (roster.size > (if (twoWay) 0 else 1)) View.VISIBLE else View.GONE
        binding.txtRosterTitle.text = getString(R.string.roster_title_count, roster.size)
        val list = binding.rosterList
        pulses.forEach { it.cancel() }
        pulses.clear()
        list.removeAllViews()
        for (rider in roster) {
            val row = ItemRiderBinding.inflate(layoutInflater, list, false)
            val status = buildList {
                if (rider.speaking) add(getString(R.string.roster_speaking))
                if (rider.away) add(getString(R.string.roster_away)) else if (rider.reconnecting) add(getString(R.string.roster_reconnecting))
                if (rider.onCall) add(getString(R.string.roster_on_call))
                if (rider.hostMuted) add(getString(R.string.roster_muted))
                if (rider.recording) add(getString(R.string.roster_recording))
            }
            val (fill, ink) = when {
                rider.hostMuted -> R.color.panel_raised to R.color.ink_dim
                rider.away || rider.reconnecting -> R.color.amber_container to R.color.amber_on_container
                rider.speaking -> R.color.live_emerald to R.color.on_signal
                else -> R.color.panel_raised to R.color.ink_white
            }
            row.riderAvatar.text = rider.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            row.riderAvatar.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, fill))
            row.riderAvatar.setTextColor(ContextCompat.getColor(this, ink))
            row.riderName.text = rider.name
            row.riderName.setTextColor(ContextCompat.getColor(this, if (rider.hostMuted) R.color.ink_dim else R.color.ink_white))
            row.riderStatus.visibility = if (status.isEmpty()) View.GONE else View.VISIBLE
            row.riderStatus.text = status.joinToString(" · ")
            row.riderStatus.setTextColor(
                ContextCompat.getColor(
                    this,
                    when {
                        rider.away || rider.reconnecting -> R.color.signal_amber
                        rider.speaking -> R.color.live_emerald
                        else -> R.color.ink_slate
                    }
                )
            )
            val role = when {
                rider.isYou -> R.string.role_you
                rider.isHost -> R.string.role_host
                else -> null
            }
            row.riderRole.visibility = if (role == null) View.GONE else View.VISIBLE
            if (role != null) row.riderRole.setText(role)
            if (rider.speaking) {
                // A soft pulse behind the initial while they talk.
                row.riderHalo.visibility = View.VISIBLE
                pulses += ObjectAnimator.ofPropertyValuesHolder(
                    row.riderHalo,
                    PropertyValuesHolder.ofFloat(View.SCALE_X, 0.85f, 1.1f),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.85f, 1.1f)
                ).apply {
                    duration = 600
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            }
            if (ride.role == RideRole.HOST && !rider.isYou && !twoWay) {
                row.root.setOnClickListener { offerHostActions(rider) }
            } else {
                row.root.isClickable = false
                row.root.background = null
            }
            list.addView(row.root)
        }
    }

    private val pulses = mutableListOf<ObjectAnimator>()

    /**
     * The music card. The Host always sees it (with the player); a Peer sees it once the Host plays
     * something, and picks its local music volume.
     */
    private fun renderMusic(ride: RideState, player: MusicState, volume: Int, progress: MusicProgress) {
        val hosting = ride.role == RideRole.HOST
        // Another rider sees the card while the Host plays, or all ride when the Host lets riders control it.
        val riderControls = !hosting && ride.musicControlAllowed
        val show = !ride.isIdle && (hosting || ride.nowPlaying != null || riderControls)
        binding.panelMusic.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return

        val track = player.current
        val hostControls = if (hosting) View.VISIBLE else View.GONE
        binding.rowMusicTransport.visibility = if (hosting || riderControls) View.VISIBLE else View.GONE
        binding.btnMusicShuffle.visibility = if (hosting) View.VISIBLE else View.GONE
        binding.btnMusicRepeat.visibility = if (hosting) View.VISIBLE else View.GONE
        binding.btnMusicAdd.visibility = hostControls
        binding.btnMusicQueue.visibility = hostControls
        binding.rowMusicProgress.visibility = if (hosting && track != null) View.VISIBLE else View.GONE

        if (!hosting) {
            val playing = ride.nowPlaying != null
            binding.txtNowPlaying.text = ride.nowPlaying ?: getString(R.string.music_peer_paused)
            binding.txtMusicMeta.visibility = View.VISIBLE
            binding.txtMusicMeta.setText(if (riderControls) R.string.music_peer_control_hint else R.string.music_peer_hint)
            binding.btnMusicPlay.setIconResource(if (playing) R.drawable.ic_music_pause else R.drawable.ic_music_play)
            binding.btnMusicPlay.contentDescription = getString(if (playing) R.string.music_pause else R.string.music_play)
            listOf(binding.btnMusicPlay, binding.btnMusicNext, binding.btnMusicPrevious).forEach { it.isEnabled = true }
        } else if (track == null) {
            binding.txtNowPlaying.setText(R.string.music_empty_host)
            binding.txtMusicMeta.visibility = View.GONE
        } else {
            binding.txtNowPlaying.text = track.title
            binding.txtMusicMeta.visibility = View.VISIBLE
            binding.txtMusicMeta.text = getString(
                if (player.playing) R.string.music_meta else R.string.music_meta_paused,
                player.index + 1,
                player.queue.size
            )
            val duration = progress.durationMs
            binding.progressMusic.isIndeterminate = false
            binding.progressMusic.progress =
                if (duration > 0) (progress.positionMs * 1000 / duration).toInt().coerceIn(0, 1000) else 0
            binding.txtMusicElapsed.text = clock(progress.positionMs)
            binding.txtMusicDuration.text = if (duration > 0) clock(duration) else ""
        }
        if (hosting) {
            val hasQueue = player.queue.isNotEmpty()
            binding.btnMusicPlay.isEnabled = hasQueue
            binding.btnMusicNext.isEnabled = hasQueue
            binding.btnMusicPrevious.isEnabled = hasQueue
            binding.btnMusicShuffle.isEnabled = hasQueue
            binding.btnMusicRepeat.isEnabled = hasQueue
            binding.btnMusicPlay.setIconResource(if (player.playing) R.drawable.ic_music_pause else R.drawable.ic_music_play)
            binding.btnMusicPlay.contentDescription = getString(if (player.playing) R.string.music_pause else R.string.music_play)
            binding.btnMusicShuffle.isChecked = player.shuffle
            binding.btnMusicRepeat.isChecked = player.repeat != RepeatMode.OFF
            binding.btnMusicRepeat.setIconResource(if (player.repeat == RepeatMode.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat)
            binding.btnMusicRepeat.contentDescription = getString(
                when (player.repeat) {
                    RepeatMode.OFF -> R.string.music_repeat_off
                    RepeatMode.ALL -> R.string.music_repeat_all
                    RepeatMode.ONE -> R.string.music_repeat_one
                }
            )
        }
        val clampedVol = (volume.coerceIn(0, 100) / 5) * 5
        binding.rowMusicVolumeHeader.visibility = View.VISIBLE
        binding.sliderMusicVolume.visibility = View.VISIBLE
        binding.txtMusicVolumeValue.text = if (volume <= 0) getString(R.string.music_level_off) else "${volume.coerceIn(0, 100)}%"
        if (binding.sliderMusicVolume.value.toInt() != clampedVol) {
            renderingMusicVolume = true
            binding.sliderMusicVolume.value = clampedVol.toFloat()
            renderingMusicVolume = false
        }
    }

    private fun clock(ms: Long): String {
        val s = ms / 1000
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }

    private fun offerHostActions(rider: RosterRider) {
        val muteLabel = getString(
            if (rider.hostMuted) R.string.roster_action_unmute else R.string.roster_action_mute,
            rider.name
        )
        val removeLabel = getString(R.string.roster_action_remove, rider.name)
        hostActionDialog?.dismiss()
        hostActionDialog = AlertDialog.Builder(this)
            .setTitle(rider.name)
            .setItems(arrayOf(muteLabel, removeLabel)) { _, which ->
                when (which) {
                    0 -> app.ride.setHostMuted(rider.riderId, !rider.hostMuted)
                    1 -> app.ride.remove(rider.riderId)
                }
            }
            .setNegativeButton(R.string.close_label, null)
            .show()
    }

    private val audioManager by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }

    /** The call volume (what RiderLink plays at) is in the bottom 40% for the current output. */
    private fun callVolumeIsLow(): Boolean {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
        return max > 0 && audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL) * 10 < max * LOW_CALL_VOLUME_TENTHS
    }

    private data class Snapshot(
        val ride: RideState,
        val stats: RideStats,
        val route: AudioRouteState,
        val talk: TalkControlState
    )

    private companion object {
        /** When this ride's clock started (survives the screen recreating itself, e.g. for Sun mode). */
        var rideStartedAt = 0L

        const val STATE_POCKET = "pocket_mode"

        /** After this many failed tries to get back (about 20 s), offer to scan the Host's new code. */
        const val RESCAN_AFTER_ATTEMPTS = 3

        /** The talk switch ring: silent below the floor, full at the top. */
        const val MIC_RING_FLOOR_DB = -55f
        const val MIC_RING_TOP_DB = -12f

        /** Pocket mode is always black, in either palette. */
        const val POCKET_GREEN = 0xFF22C55E.toInt()
        const val POCKET_RED = 0xFFEF4444.toInt()
        const val POCKET_AMBER = 0xFFF59E0B.toInt()
        const val POCKET_GREY = 0xFF6B7280.toInt()

        /** How long the Two-way host is told another phone was turned away. */
        const val REFUSED_ALERT_MS = 10_000L

        /** Below 40% of the call volume, voice and music are too quiet to hear on a ride. */
        const val LOW_CALL_VOLUME_TENTHS = 4

        val SIGNAL_BARS = intArrayOf(
            R.drawable.ic_signal_0, R.drawable.ic_signal_1, R.drawable.ic_signal_2,
            R.drawable.ic_signal_3, R.drawable.ic_signal_4
        )

        /** Above this many Android Peers the Host suggests the Wi-Fi may get crowded (spec: 6 phones is the sweet spot). */
        const val CROWDED_AFTER_PEERS = 5
    }
}
