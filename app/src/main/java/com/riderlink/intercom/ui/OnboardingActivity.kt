package com.riderlink.intercom.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.riderlink.intercom.R
import com.riderlink.intercom.databinding.ActivityOnboardingBinding
import com.riderlink.intercom.oem.BatteryOptimizationHelper

/**
 * First-run guide: permissions, headset, battery. Shown once before Home on a fresh
 * install (see [shouldShow]); reachable again with [start].
 */
class OnboardingActivity : AppCompatActivity() {

    private lateinit var binding: ActivityOnboardingBinding
    private var step = STEP_PERMISSIONS
    private var askedPermissions = false
    private var headsetDialog: AlertDialog? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        askedPermissions = true
        renderPermissions()
    }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showStep(step - 1)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityOnboardingBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets()
        onBackPressedDispatcher.addCallback(this, backCallback)

        step = savedInstanceState?.getInt(STATE_STEP, STEP_PERMISSIONS) ?: STEP_PERMISSIONS
        askedPermissions = savedInstanceState?.getBoolean(STATE_ASKED, false) ?: false

        binding.btnSkip.setOnClickListener { finishGuide() }
        binding.btnBack.setOnClickListener { showStep(step - 1) }
        binding.btnNext.setOnClickListener {
            if (step == STEP_BATTERY) finishGuide() else showStep(step + 1)
        }
        binding.btnAllowPermissions.setOnClickListener { requestPermissions() }
        binding.btnChoosingHeadset.setOnClickListener {
            headsetDialog?.dismiss()
            headsetDialog = AlertDialog.Builder(this)
                .setTitle(R.string.headset_advice_title)
                .setMessage(R.string.headset_advice)
                .setPositiveButton(R.string.close_label, null)
                .show()
        }
        binding.btnAllowBattery.setOnClickListener {
            runCatching {
                startActivity(BatteryOptimizationHelper.createRequestExemptionIntent(this))
            }.onFailure {
                runCatching { startActivity(BatteryOptimizationHelper.createAppSettingsIntent(this)) }
            }
        }

        showStep(step)
    }

    override fun onResume() {
        super.onResume()
        renderPermissions()
        renderBattery()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_STEP, step)
        outState.putBoolean(STATE_ASKED, askedPermissions)
    }

    override fun onDestroy() {
        headsetDialog?.dismiss()
        headsetDialog = null
        super.onDestroy()
    }

    private fun showStep(target: Int) {
        step = target.coerceIn(STEP_PERMISSIONS, STEP_BATTERY)
        binding.stepPermissions.visibility = if (step == STEP_PERMISSIONS) View.VISIBLE else View.GONE
        binding.stepHeadset.visibility = if (step == STEP_HEADSET) View.VISIBLE else View.GONE
        binding.stepBattery.visibility = if (step == STEP_BATTERY) View.VISIBLE else View.GONE

        listOf(binding.dotStep1, binding.dotStep2, binding.dotStep3).forEachIndexed { index, dot ->
            dot.backgroundTintList = tint(if (index == step) R.color.signal_amber else R.color.bezel_steel)
        }
        binding.txtStepLabel.text = getString(R.string.onboard_step_of, step + 1)

        // Step 1 has no Back button: system Back leaves the guide, so it can never loop.
        binding.btnBack.visibility = if (step == STEP_PERMISSIONS) View.INVISIBLE else View.VISIBLE
        backCallback.isEnabled = step > STEP_PERMISSIONS
        binding.btnNext.setText(if (step == STEP_BATTERY) R.string.onboard_start_riding else R.string.onboard_next)
        binding.scrollSteps.scrollTo(0, 0)
    }

    // ---- Step 1: permissions (the same set PairActivity asks for, minus the QR camera) ----

    private fun requestPermissions() {
        val missing = PermissionHelper.missingPermissions(this, includeCamera = false)
        if (missing.isEmpty()) return
        val blocked = askedPermissions && missing.none {
            ActivityCompat.shouldShowRequestPermissionRationale(this, it)
        }
        if (blocked) {
            // Android stops showing the prompt after repeated denials; the rest is in App info.
            runCatching { startActivity(BatteryOptimizationHelper.createAppSettingsIntent(this)) }
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun renderPermissions() {
        val missing = PermissionHelper.missingPermissions(this, includeCamera = false).toSet()
        val required = PermissionHelper.requiredPermissions(includeCamera = false).toSet()

        fun mark(view: ImageView, vararg group: String) {
            val granted = group.filter { it in required }.none { it in missing }
            view.visibility = if (granted) View.VISIBLE else View.INVISIBLE
        }
        mark(binding.checkMic, Manifest.permission.RECORD_AUDIO)
        mark(
            binding.checkWifi,
            Manifest.permission.NEARBY_WIFI_DEVICES,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        mark(binding.checkNotify, Manifest.permission.POST_NOTIFICATIONS)
        mark(
            binding.checkCalls,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.BLUETOOTH_CONNECT
        )

        val allGranted = missing.isEmpty()
        binding.dotPermStatus.backgroundTintList =
            tint(if (allGranted) R.color.live_emerald else R.color.signal_amber)
        binding.txtPermStatus.setText(
            if (allGranted) R.string.onboard_perm_all_set else R.string.onboard_perm_some_missing
        )
        binding.btnAllowPermissions.visibility = if (allGranted) View.GONE else View.VISIBLE
        val blocked = askedPermissions && missing.none {
            ActivityCompat.shouldShowRequestPermissionRationale(this, it)
        }
        binding.btnAllowPermissions.setText(
            if (blocked) R.string.onboard_perm_open_settings else R.string.onboard_perm_allow
        )
    }

    // ---- Step 3: battery (same checks as Home's battery bar) ----

    private fun renderBattery() {
        val advice = BatteryOptimizationHelper.getAdvice(this)
        val exempt = advice.isExempt
        binding.dotBatteryStatus.backgroundTintList =
            tint(if (exempt) R.color.live_emerald else R.color.signal_amber)
        binding.txtBatteryStatus.setText(
            if (exempt) R.string.onboard_battery_ready else R.string.onboard_battery_needed
        )
        binding.txtBatteryAdvice.text = buildString {
            append(advice.manufacturerLabel)
            append("\n")
            advice.steps.forEachIndexed { index, line -> append("\n${index + 1}. $line") }
        }
        binding.btnAllowBattery.visibility = if (exempt) View.GONE else View.VISIBLE
    }

    private fun finishGuide() {
        markSeen(this)
        // CLEAR_TOP + SINGLE_TOP: reuse Home if it is already below us, otherwise create it.
        startActivity(
            Intent(this, HomeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        finish()
    }

    private fun tint(colorRes: Int) = ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))

    companion object {
        const val PREFS_NAME = "riderlink_onboarding"
        const val KEY_SEEN = "onboarding_seen"

        private const val STEP_PERMISSIONS = 0
        private const val STEP_HEADSET = 1
        private const val STEP_BATTERY = 2
        private const val STATE_STEP = "step"
        private const val STATE_ASKED = "asked_permissions"

        /** Opens the guide (also usable later, e.g. from a settings entry). */
        fun start(context: Context) {
            val intent = Intent(context, OnboardingActivity::class.java)
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }

        /** True until the rider finishes or skips the guide once. */
        fun shouldShow(context: Context): Boolean =
            !prefs(context).getBoolean(KEY_SEEN, false)

        fun markSeen(context: Context) {
            prefs(context).edit().putBoolean(KEY_SEEN, true).apply()
        }

        private fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
