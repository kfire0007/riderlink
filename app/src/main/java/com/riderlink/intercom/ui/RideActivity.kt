package com.riderlink.intercom.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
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
import com.riderlink.intercom.audio.MicSensitivity
import com.riderlink.intercom.databinding.ActivityRideBinding
import com.riderlink.intercom.music.MusicLevel
import com.riderlink.intercom.music.MusicState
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
                voice.toggleMute()
            }
        }

        binding.btnCockpitCenter.setOnTouchListener { _, event ->
            if (voice.talkControlState.value.mode != TalkMode.PUSH_TO_TALK) {
                return@setOnTouchListener false
            }
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    voice.setPttPressed(true)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    voice.setPttPressed(false)
                    true
                }
                else -> false
            }
        }

        binding.toggleTalkMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = if (checkedId == R.id.btnModeHandsFree) TalkMode.HANDS_FREE else TalkMode.PUSH_TO_TALK
            if (voice.talkControlState.value.mode != mode) {
                voice.setTalkMode(mode)
            }
        }

        binding.toggleMicSensitivity.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val sensitivity = MIC_SENSITIVITY_BUTTONS.entries.firstOrNull { it.value == checkedId }?.key
                ?: return@addOnButtonCheckedListener
            if (voice.talkControlState.value.micSensitivity != sensitivity) voice.setMicSensitivity(sensitivity)
        }

        binding.btnToggleDiagnostics.setOnClickListener {
            val root = binding.diagnosticsDrawer.root
            root.visibility = if (root.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        binding.txtRideAlert.setOnClickListener {
            val ride = app.ride.state.value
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

        setUpMusicCard()
        setUpRideLogger()
        binding.btnInvite.setOnClickListener {
            val sheet = inviteSheet ?: InviteSheet(this).also { inviteSheet = it }
            sheet.show(app.ride.state.value)
        }

        binding.btnEndRide.setOnClickListener {
            app.ride.end()
            goHome()
        }

        observeRide()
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

    private fun setUpMusicCard() {
        binding.btnMusicAdd.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.music_add)
                .setItems(arrayOf(getString(R.string.music_add_songs), getString(R.string.music_add_folder))) { _, which ->
                    runCatching { if (which == 0) pickMusic.launch(arrayOf("audio/*")) else pickMusicFolder.launch(null) }
                        .onFailure { Toast.makeText(this, R.string.music_pick_failed, Toast.LENGTH_LONG).show() }
                }
                .show()
        }
        binding.btnMusicPlay.setOnClickListener { app.music.togglePlay() }
        binding.btnMusicNext.setOnClickListener { app.music.next() }
        binding.btnMusicPrevious.setOnClickListener { app.music.previous() }
        binding.toggleMusicLevel.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val level = LEVEL_BUTTONS.entries.firstOrNull { it.value == checkedId }?.key ?: return@addOnButtonCheckedListener
            if (app.ride.musicLevel.value != level) app.ride.setMusicLevel(level)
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
                    combine(app.ride.state, app.music.state, app.ride.musicLevel, ::Triple)
                        .collect { (ride, player, level) -> renderMusic(ride, player, level) }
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
        startActivity(Intent(this, HomeActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        })
        finish()
    }

    /** The pairing screen picks up the running ride's network and retries it if it failed. */
    private fun goToHostPairing() {
        if (leaving) return
        leaving = true
        startActivity(Intent(this, PairActivity::class.java).apply {
            putExtra(PairActivity.EXTRA_ROLE, RideRole.HOST.name)
        })
        finish()
    }

    private fun renderCockpit(ride: RideState, stats: RideStats, route: AudioRouteState, talk: TalkControlState) {
        // Link pill
        val phase = ride.phase
        when {
            ride.anyLinked -> {
                val rtt = stats.links.firstOrNull()?.stats?.rttMs ?: 0L
                binding.txtPillLink.text = "Connected $rtt ms"
                binding.txtPillLink.setTextColor(ContextCompat.getColor(this, R.color.live_emerald))
            }
            ride.links.any { it.status == LinkStatus.RECONNECTING } -> {
                binding.txtPillLink.text = "Reconnecting"
                binding.txtPillLink.setTextColor(ContextCompat.getColor(this, R.color.signal_amber))
            }
            phase == RidePhase.WaitingForPeers || phase == RidePhase.Linking -> {
                binding.txtPillLink.text = "Waiting"
                binding.txtPillLink.setTextColor(ContextCompat.getColor(this, R.color.ink_slate))
            }
            else -> {
                binding.txtPillLink.text = "Offline"
                binding.txtPillLink.setTextColor(ContextCompat.getColor(this, R.color.cutoff_crimson))
            }
        }

        // Audio pill
        binding.txtPillAudio.text = when (route.routeType) {
            AudioRouteType.BLUETOOTH_HEADSET -> "Bluetooth"
            AudioRouteType.WIRED_HEADSET -> "Wired"
            AudioRouteType.PHONE_SPEAKER -> "Speaker"
        }
        binding.txtPillAudio.setTextColor(
            ContextCompat.getColor(
                this,
                if (route.isSpeakerFallback || route.usingPhoneMicWithHeadset) R.color.signal_amber else R.color.ink_white
            )
        )

        // Mode pill & toggle sync
        binding.txtPillMode.setText(
            if (talk.mode == TalkMode.HANDS_FREE) R.string.mode_hands_free else R.string.mode_ptt
        )
        val desiredToggleId = if (talk.mode == TalkMode.HANDS_FREE) R.id.btnModeHandsFree else R.id.btnModePtt
        if (binding.toggleTalkMode.checkedButtonId != desiredToggleId) {
            binding.toggleTalkMode.check(desiredToggleId)
        }
        val sensitivityButton = MIC_SENSITIVITY_BUTTONS.getValue(talk.micSensitivity)
        if (binding.toggleMicSensitivity.checkedButtonId != sensitivityButton) binding.toggleMicSensitivity.check(sensitivityButton)

        // Two-way host: a phone was turned away just now.
        if (ride.refusedRiders > refusedSeen) {
            refusedSeen = ride.refusedRiders
            refusedAlertUntil = android.os.SystemClock.elapsedRealtime() + REFUSED_ALERT_MS
        }
        val refusedNow = android.os.SystemClock.elapsedRealtime() < refusedAlertUntil
        // Alert strip priority: local call > peer call > network gone > reconnecting > speaker fallback
        val alertText = when {
            refusedNow && ride.role == RideRole.HOST -> getString(R.string.warn_two_way_refused)
            talk.isLocalCallPaused -> getString(R.string.warn_local_on_call)
            talk.isPeerOnCall -> getString(R.string.warn_peer_on_call)
            ride.youAreHostMuted -> getString(R.string.warn_you_are_host_muted)
            phase is RidePhase.NetworkLost -> "${phase.message} Tap here to try again."
            phase is RidePhase.Failed -> "${phase.message} Tap here to try again."
            ride.links.isNotEmpty() && !ride.anyLinked -> getString(R.string.warn_reconnecting)
            route.isSpeakerFallback -> getString(R.string.warn_speaker_fallback)
            route.headsetHasNoMic -> getString(R.string.warn_headset_has_no_mic)
            route.usingPhoneMicWithHeadset -> getString(R.string.warn_headset_mic_not_used)
            callVolumeIsLow() -> getString(
                R.string.warn_call_volume_low,
                audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL),
                audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            )
            ride.role == RideRole.HOST && app.voice.hostStruggling -> getString(R.string.warn_host_struggling)
            ride.role == RideRole.HOST && ride.links.count { it.kind == LinkKind.ANDROID } > CROWDED_AFTER_PEERS ->
                getString(R.string.warn_group_crowded, ride.links.count { it.kind == LinkKind.ANDROID } + 1)
            else -> null
        }
        if (alertText != null) {
            binding.txtRideAlert.visibility = View.VISIBLE
            binding.txtRideAlert.text = alertText
        } else {
            binding.txtRideAlert.visibility = View.GONE
        }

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
                binding.txtCenterPrimary.setTextColor(ContextCompat.getColor(this, R.color.cockpit_black))
                binding.txtCenterSub.setText(R.string.ptt_active_sub)
                binding.txtCenterSub.setTextColor(ContextCompat.getColor(this, R.color.cockpit_black))
            } else {
                binding.btnCockpitCenter.setBackgroundResource(R.drawable.bg_cockpit_ring_ptt_idle)
                binding.txtCenterPrimary.setText(R.string.ptt_idle)
                binding.txtCenterPrimary.setTextColor(ContextCompat.getColor(this, R.color.ink_white))
                binding.txtCenterSub.setText(R.string.ptt_idle_sub)
                binding.txtCenterSub.setTextColor(ContextCompat.getColor(this, R.color.ink_slate))
            }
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
        val list = binding.rosterList
        list.removeAllViews()
        for (rider in roster) {
            val badges = buildList {
                if (rider.speaking) add(getString(R.string.roster_speaking))
                if (rider.away) add(getString(R.string.roster_away)) else if (rider.reconnecting) add(getString(R.string.roster_reconnecting))
                if (rider.onCall) add(getString(R.string.roster_on_call))
                if (rider.hostMuted) add(getString(R.string.roster_muted))
                if (rider.recording) add(getString(R.string.roster_recording))
            }
            val name = when {
                rider.isYou -> getString(R.string.roster_you, rider.name)
                rider.isHost -> getString(R.string.roster_host, rider.name)
                else -> rider.name
            }
            val color = when {
                rider.hostMuted -> R.color.ink_slate
                rider.away || rider.reconnecting -> R.color.signal_amber
                rider.speaking -> R.color.live_emerald
                else -> R.color.ink_white
            }
            val row = TextView(this).apply {
                text = if (badges.isEmpty()) "● $name" else "● $name · ${badges.joinToString(" · ")}"
                setTextColor(ContextCompat.getColor(context, color))
                textSize = 16f
                minHeight = (40 * resources.displayMetrics.density).toInt()
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            if (ride.role == RideRole.HOST && !rider.isYou && !twoWay) {
                row.setOnClickListener { offerHostActions(rider) }
            }
            list.addView(row)
        }
    }

    /**
     * The music card. The Host always sees it (with the player); a Peer sees it once the Host plays
     * something, and only picks how loud it hears the music.
     */
    private fun renderMusic(ride: RideState, player: MusicState, level: MusicLevel) {
        val hosting = ride.role == RideRole.HOST
        val show = !ride.isIdle && (hosting || ride.nowPlaying != null)
        binding.panelMusic.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return

        binding.rowMusicTransport.visibility = if (hosting) View.VISIBLE else View.GONE
        val track = player.current
        binding.txtNowPlaying.text = when {
            !hosting -> ride.nowPlaying
            track == null -> getString(R.string.music_empty_host)
            else -> {
                val title = if (player.queue.size > 1) {
                    getString(R.string.music_track_of, track.title, player.index + 1, player.queue.size)
                } else {
                    track.title
                }
                if (player.playing) title else getString(R.string.music_paused, title)
            }
        }
        if (hosting) {
            val hasQueue = player.queue.isNotEmpty()
            binding.btnMusicPlay.isEnabled = hasQueue
            binding.btnMusicNext.isEnabled = hasQueue
            binding.btnMusicPrevious.isEnabled = hasQueue
            binding.btnMusicPlay.setIconResource(if (player.playing) R.drawable.ic_music_pause else R.drawable.ic_music_play)
            binding.btnMusicPlay.contentDescription = getString(if (player.playing) R.string.music_pause else R.string.music_play)
        }
        // A Two-way ride has no music level per rider (ADR 0006).
        val levels = if (ride.kind == RideKind.TWO_WAY) View.GONE else View.VISIBLE
        binding.toggleMusicLevel.visibility = levels
        binding.txtMusicLevelLabel.visibility = levels
        val wanted = LEVEL_BUTTONS.getValue(level)
        if (binding.toggleMusicLevel.checkedButtonId != wanted) binding.toggleMusicLevel.check(wanted)
    }

    private fun offerHostActions(rider: RosterRider) {
        val muteLabel = getString(
            if (rider.hostMuted) R.string.roster_action_unmute else R.string.roster_action_mute,
            rider.name
        )
        val removeLabel = getString(R.string.roster_action_remove, rider.name)
        AlertDialog.Builder(this)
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
        /** How long the Two-way host is told another phone was turned away. */
        const val REFUSED_ALERT_MS = 10_000L

        /** Below 40% of the call volume, voice and music are too quiet to hear on a ride. */
        const val LOW_CALL_VOLUME_TENTHS = 4

        val MIC_SENSITIVITY_BUTTONS = mapOf(
            MicSensitivity.LOW to R.id.btnMicLow,
            MicSensitivity.NORMAL to R.id.btnMicNormal,
            MicSensitivity.HIGH to R.id.btnMicHigh
        )

        /** Above this many Android Peers the Host suggests the Wi-Fi may get crowded (spec: 6 phones is the sweet spot). */
        const val CROWDED_AFTER_PEERS = 5

        val LEVEL_BUTTONS = mapOf(
            MusicLevel.OFF to R.id.btnMusicOff,
            MusicLevel.LOW to R.id.btnMusicLow,
            MusicLevel.MEDIUM to R.id.btnMusicMedium,
            MusicLevel.FULL to R.id.btnMusicFull
        )
    }
}
