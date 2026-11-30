package com.riderlink.intercom.ui

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/**
 * Sun mode: a high-contrast light palette for a phone on a handlebar mount in bright daylight.
 * The cockpit (dark) palette is the default; the light one lives in `values/colors.xml` and the dark
 * one in `values-night/colors.xml`, so every `@color` token switches with the night mode.
 */
object SunMode {
    private const val PREFS = "riderlink_ui"
    private const val KEY = "sun_mode"

    fun isOn(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)

    /** Applies the saved choice; call once from the Application. */
    fun apply(context: Context) = applyNightMode(isOn(context))

    /** Switches and remembers; open activities recreate themselves in the new palette. */
    fun set(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        applyNightMode(on)
    }

    private fun applyNightMode(sun: Boolean) {
        val mode = if (sun) AppCompatDelegate.MODE_NIGHT_NO else AppCompatDelegate.MODE_NIGHT_YES
        if (AppCompatDelegate.getDefaultNightMode() != mode) AppCompatDelegate.setDefaultNightMode(mode)
    }
}
