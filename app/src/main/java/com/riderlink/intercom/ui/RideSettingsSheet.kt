package com.riderlink.intercom.ui

import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.riderlink.intercom.R
import com.riderlink.intercom.audio.MicSensitivity
import com.riderlink.intercom.databinding.SheetRideSettingsBinding
import com.riderlink.intercom.ride.RideRole
import com.riderlink.intercom.ride.RideState
import android.view.View
import com.riderlink.intercom.service.TalkControlState
import com.riderlink.intercom.service.TalkMode

/**
 * Ride settings, off the ride screen because they are set once, not while riding: talk mode, mic
 * sensitivity, Sun mode and Diagnostics. Main thread only.
 */
class RideSettingsSheet(
    private val activity: AppCompatActivity,
    /** Host only: whether other riders may play, pause and skip the group music. */
    private val onMusicControl: (Boolean) -> Unit,
    private val onTalkMode: (TalkMode) -> Unit,
    private val onMicSensitivity: (MicSensitivity) -> Unit,
    private val onToggleDiagnostics: () -> Unit
) {
    private val binding = SheetRideSettingsBinding.inflate(activity.layoutInflater)
    private val dialog = BottomSheetDialog(activity).apply {
        setContentView(binding.root)
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.skipCollapsed = true
    }
    private var rendering = false

    init {
        binding.toggleTalkMode.addOnButtonCheckedListener { _, id, checked ->
            if (!checked || rendering) return@addOnButtonCheckedListener
            onTalkMode(if (id == R.id.btnModeHandsFree) TalkMode.HANDS_FREE else TalkMode.PUSH_TO_TALK)
        }
        binding.toggleMicSensitivity.addOnButtonCheckedListener { _, id, checked ->
            if (!checked || rendering) return@addOnButtonCheckedListener
            SENSITIVITY_BUTTONS.entries.firstOrNull { it.value == id }?.key?.let(onMicSensitivity)
        }
        binding.switchMusicControl.setOnCheckedChangeListener { _, on -> if (!rendering) onMusicControl(on) }
        binding.switchSunMode.isChecked = SunMode.isOn(activity)
        binding.switchSunMode.setOnCheckedChangeListener { _, on ->
            dialog.dismiss()
            SunMode.set(activity, on)
        }
        binding.btnToggleDiagnostics.setOnClickListener {
            dialog.dismiss()
            onToggleDiagnostics()
        }
    }

    fun show(talk: TalkControlState, ride: RideState) {
        render(talk)
        rendering = true
        val hosting = ride.role == RideRole.HOST
        binding.switchMusicControl.visibility = if (hosting) View.VISIBLE else View.GONE
        binding.switchMusicControl.isChecked = ride.musicControlAllowed
        rendering = false
        dialog.show()
    }

    fun dismiss() = dialog.dismiss()

    /** Keeps the toggles in step with the talk state (the volume keys and headset can change it). */
    fun render(talk: TalkControlState) {
        rendering = true
        val mode = if (talk.mode == TalkMode.HANDS_FREE) R.id.btnModeHandsFree else R.id.btnModePtt
        if (binding.toggleTalkMode.checkedButtonId != mode) binding.toggleTalkMode.check(mode)
        val sensitivity = SENSITIVITY_BUTTONS.getValue(talk.micSensitivity)
        if (binding.toggleMicSensitivity.checkedButtonId != sensitivity) binding.toggleMicSensitivity.check(sensitivity)
        binding.txtMicSensitivityDesc.setText(SENSITIVITY_DESCS.getValue(talk.micSensitivity))
        rendering = false
    }

    private companion object {
        val SENSITIVITY_BUTTONS = mapOf(
            MicSensitivity.LOW to R.id.btnMicLow,
            MicSensitivity.NORMAL to R.id.btnMicNormal,
            MicSensitivity.HIGH to R.id.btnMicHigh,
            MicSensitivity.ALWAYS_OPEN to R.id.btnMicAlwaysOpen
        )

        val SENSITIVITY_DESCS = mapOf(
            MicSensitivity.LOW to R.string.mic_sensitivity_desc_low,
            MicSensitivity.NORMAL to R.string.mic_sensitivity_desc_normal,
            MicSensitivity.HIGH to R.string.mic_sensitivity_desc_high,
            MicSensitivity.ALWAYS_OPEN to R.string.mic_sensitivity_desc_always_open
        )
    }
}
