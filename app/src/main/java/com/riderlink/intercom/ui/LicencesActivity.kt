package com.riderlink.intercom.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.widget.TextView
import androidx.annotation.RawRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.riderlink.intercom.R
import com.riderlink.intercom.databinding.ActivityLicencesBinding
import com.riderlink.intercom.databinding.ItemLicenceBinding

/**
 * Open-source licences, listed by hand and bundled so they read offline.
 * Keep this list in step with the dependencies in app/build.gradle.kts.
 */
class LicencesActivity : AppCompatActivity() {

    private data class Entry(
        val library: String,
        val holder: String,
        val licence: String,
        @RawRes val text: Int,
    )

    private val entries = listOf(
        Entry("RiderLink", "© 2026 KENECHIRO", GPL_3, R.raw.licence_gpl_3_0),
        Entry("Concentus (Opus codec)", "Xiph.Org Foundation and contributors", "BSD-3-Clause", R.raw.licence_concentus),
        Entry("libopus (native Opus codec)", "Xiph.Org, Skype Limited and contributors", "BSD-3-Clause", R.raw.licence_libopus),
        Entry("Silero VAD (speech detection model)", "Silero Team", MIT, R.raw.licence_silero_vad),
        Entry("ONNX Runtime", "Microsoft Corporation", MIT, R.raw.licence_onnxruntime),
        Entry("AndroidX Core, AppCompat, ConstraintLayout, Lifecycle, RecyclerView", "The Android Open Source Project", APACHE_2, R.raw.licence_apache_2_0),
        Entry("Material Components for Android", "Google", APACHE_2, R.raw.licence_apache_2_0),
        Entry("Kotlin and kotlinx.coroutines", "JetBrains", APACHE_2, R.raw.licence_apache_2_0),
        Entry("ZXing", "ZXing authors", APACHE_2, R.raw.licence_apache_2_0),
        Entry("ZXing Android Embedded", "JourneyApps", APACHE_2, R.raw.licence_apache_2_0),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivityLicencesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets()

        binding.topBar.txtTitle.setText(R.string.licences_title)
        binding.topBar.btnBack.setOnClickListener { finish() }

        val inflater = LayoutInflater.from(this)
        entries.forEach { entry ->
            val row = ItemLicenceBinding.inflate(inflater, binding.listLicences, true)
            row.txtLibrary.text = entry.library
            row.txtLicence.text = "${entry.licence} · ${entry.holder}"
            row.root.setOnClickListener { showLicence(entry) }
        }
    }

    private fun showLicence(entry: Entry) {
        val text = resources.openRawResource(entry.text).bufferedReader().use { it.readText() }
        val dialog = AlertDialog.Builder(this)
            .setTitle(entry.library)
            .setMessage(reflow(text))
            .setPositiveButton(R.string.close_label, null)
            .show()
        dialog.findViewById<TextView>(android.R.id.message)?.textSize = 14f
    }

    /** Licence files are hard-wrapped at ~80 columns; rejoin each paragraph so it wraps to the screen. */
    private fun reflow(text: String): String =
        text.trim()
            .split(Regex("\\n\\s*\\n"))
            .joinToString("\n\n") { paragraph -> paragraph.trim().replace(Regex("\\s+"), " ") }

    private companion object {
        const val APACHE_2 = "Apache-2.0"
        const val GPL_3 = "GPL-3.0"
        const val MIT = "MIT"
    }
}
