package com.riderlink.intercom.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.riderlink.intercom.R
import com.riderlink.intercom.RiderLinkApp
import com.riderlink.intercom.databinding.ActivityHomeBinding
import com.riderlink.intercom.ride.RideRole
import com.riderlink.intercom.oem.BatteryOptimizationHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HomeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHomeBinding
    private val profile by lazy { RiderLinkApp.from(this).profile }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // First run: show the guide instead; it opens Home again when finished or skipped.
        if (OnboardingActivity.shouldShow(this)) {
            OnboardingActivity.start(this)
            finish()
            return
        }
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets()

        binding.btnHostPlate.setOnClickListener {
            withRiderName { openPairScreen(RideRole.HOST) }
        }
        binding.btnJoinPlate.setOnClickListener {
            withRiderName { openPairScreen(RideRole.PEER) }
        }
        binding.txtRiderName.setOnClickListener { showRiderNameDialog(onSaved = ::renderRiderName) }
        binding.barBatteryReadiness.setOnClickListener {
            showBatteryChecklistDialog()
        }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.btnShareRideLog.setOnClickListener { RideLogShare.share(this, RiderLinkApp.from(this).voice.recording) }
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryBanner()
        renderRiderName()
        // The ride logger's last ride, for testers (ticket 21).
        val recording = RiderLinkApp.from(this).voice.recording
        if (!recording.enabled) {
            binding.btnShareRideLog.visibility = android.view.View.GONE
        } else {
            lifecycleScope.launch {
                val hasRide = withContext(Dispatchers.IO) { recording.lastFinishedRide() != null }
                binding.btnShareRideLog.visibility = if (hasRide) android.view.View.VISIBLE else android.view.View.GONE
            }
        }
    }

    private fun renderRiderName() {
        binding.txtRiderName.text = getString(R.string.rider_name_label, profile.displayName)
    }

    /** Asks for a Rider name once, the first time a rider picks a role; then carries on. */
    private fun withRiderName(then: () -> Unit) {
        if (profile.hasChosenName) then() else showRiderNameDialog {
            renderRiderName()
            then()
        }
    }

    private fun openPairScreen(role: RideRole) {
        val intent = Intent(this, PairActivity::class.java).apply {
            putExtra(PairActivity.EXTRA_ROLE, role.name)
        }
        startActivity(intent)
    }

    private fun refreshBatteryBanner() {
        val exempt = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(this)
        if (exempt) {
            binding.dotBatteryStatus.backgroundTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.live_emerald)
            )
            binding.txtBatteryStatus.setText(R.string.battery_ready)
            binding.txtBatteryAction.text = ""
        } else {
            binding.dotBatteryStatus.backgroundTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.signal_amber)
            )
            binding.txtBatteryStatus.setText(R.string.battery_setup_needed)
            binding.txtBatteryAction.setText(R.string.battery_allow_unrestricted)
        }
    }

}
