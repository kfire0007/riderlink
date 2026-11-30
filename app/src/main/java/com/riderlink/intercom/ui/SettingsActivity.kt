package com.riderlink.intercom.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.riderlink.intercom.BuildConfig
import com.riderlink.intercom.R
import com.riderlink.intercom.RiderLinkApp
import com.riderlink.intercom.databinding.ActivitySettingsBinding
import com.riderlink.intercom.oem.BatteryOptimizationHelper

/** Rider name, battery setup, and About: version, source, licences, privacy and credit. */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val profile by lazy { RiderLinkApp.from(this).profile }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets()

        binding.topBar.txtTitle.setText(R.string.settings_title)
        binding.topBar.btnBack.setOnClickListener { finish() }

        binding.rowRiderName.setOnClickListener { showRiderNameDialog(onSaved = ::renderRiderName) }
        binding.rowBattery.setOnClickListener { showBatteryChecklistDialog() }
        binding.txtVersionValue.text = BuildConfig.VERSION_NAME
        binding.rowSource.setOnClickListener { openSourceCode() }
        binding.rowLicences.setOnClickListener {
            startActivity(Intent(this, LicencesActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        renderRiderName()
        renderBattery()
    }

    private fun renderRiderName() {
        binding.txtRiderNameValue.text = profile.displayName
    }

    /** Re-read on resume: the rider may have just changed it in system settings. */
    private fun renderBattery() {
        val ready = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(this)
        binding.txtBatteryValue.setText(
            if (ready) R.string.settings_battery_ready else R.string.settings_battery_setup
        )
    }

    private fun openSourceCode() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.source_code_url)))
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_browser, Toast.LENGTH_SHORT).show()
        }
    }
}
