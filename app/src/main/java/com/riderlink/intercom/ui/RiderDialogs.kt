package com.riderlink.intercom.ui

import android.app.Activity
import android.text.InputFilter
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import com.riderlink.intercom.R
import com.riderlink.intercom.RiderLinkApp
import com.riderlink.intercom.oem.BatteryOptimizationHelper

/** Dialogs shared by Home and Settings, so both edit the same rider name and battery setup. */

private const val MAX_NAME_CHARS = 24

/** Asks for the rider name; saves it and calls [onSaved] if the rider taps Save. */
fun Activity.showRiderNameDialog(onSaved: () -> Unit) {
    val profile = RiderLinkApp.from(this).profile
    val input = EditText(this).apply {
        setText(profile.displayName)
        setSelection(text.length)
        isSingleLine = true
        filters = arrayOf(InputFilter.LengthFilter(MAX_NAME_CHARS))
    }
    val padding = (20 * resources.displayMetrics.density).toInt()
    val container = FrameLayout(this).apply {
        setPadding(padding, padding / 2, padding, 0)
        addView(input)
    }
    AlertDialog.Builder(this)
        .setTitle(R.string.rider_name_dialog_title)
        .setMessage(R.string.rider_name_dialog_message)
        .setView(container)
        .setPositiveButton(R.string.rider_name_save) { _, _ ->
            profile.displayName = input.text.toString().trim().ifBlank { profile.displayName }
            onSaved()
        }
        .setNegativeButton(R.string.close_label, null)
        .show()
}

/** Walks the rider through letting RiderLink run with the screen off on this phone. */
fun Activity.showBatteryChecklistDialog() {
    val advice = BatteryOptimizationHelper.getAdvice(this)
    val message = buildString {
        append(advice.manufacturerLabel)
        append("\n\n")
        advice.steps.forEachIndexed { index, step ->
            append("${index + 1}. $step\n")
        }
    }.trim()

    AlertDialog.Builder(this)
        .setTitle(R.string.battery_dialog_title)
        .setMessage(message)
        .setPositiveButton(R.string.battery_allow_unrestricted) { _, _ ->
            runCatching {
                startActivity(BatteryOptimizationHelper.createRequestExemptionIntent(this))
            }.onFailure {
                startActivity(BatteryOptimizationHelper.createAppSettingsIntent(this))
            }
        }
        .setNeutralButton(R.string.battery_open_app_info) { _, _ ->
            startActivity(BatteryOptimizationHelper.createAppSettingsIntent(this))
        }
        .setNegativeButton(R.string.close_label, null)
        .show()
}
