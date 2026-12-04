package com.riderlink.intercom

import android.content.Context
import android.os.Build
import com.riderlink.intercom.audio.MicSensitivity
import com.riderlink.intercom.protocol.JoinRequest
import java.security.SecureRandom

/**
 * Who this phone's rider is to a group: a display name (editable later, M1 roster slice) and a random
 * per-install rider key, so a Host recognises the same rider rejoining from a new address.
 */
class RiderProfile(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var displayName: String
        get() = prefs.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() } ?: defaultName()
        set(value) = prefs.edit().putString(KEY_NAME, value.trim()).apply()

    /** False until the rider has saved a name of their own (the first-run prompt uses it). */
    val hasChosenName: Boolean
        get() = prefs.contains(KEY_NAME)

    val riderKey: Int
        get() {
            val existing = prefs.getInt(KEY_RIDER_KEY, 0)
            if (existing != 0) return existing
            var key = 0
            while (key == 0) key = SecureRandom().nextInt()
            prefs.edit().putInt(KEY_RIDER_KEY, key).apply()
            return key
        }

    /** How easily this rider's voice counts as speaking (docs/adr/0004); kept on this phone. */
    var micSensitivity: MicSensitivity
        get() = prefs.getString(KEY_MIC_SENSITIVITY, null)
            ?.let { saved -> MicSensitivity.entries.firstOrNull { it.name == saved } }
            ?: MicSensitivity.DEFAULT
        set(value) = prefs.edit().putString(KEY_MIC_SENSITIVITY, value.name).apply()

    /**
     * A Two-way ride keeps its own Mic sensitivity, starting at Normal: on the second road test both
     * Two-way rides ran on Low (set for a group), which lets soft word starts go missing.
     */
    var micSensitivityTwoWay: MicSensitivity
        get() = prefs.getString(KEY_MIC_SENSITIVITY_TWO_WAY, null)
            ?.let { saved -> MicSensitivity.entries.firstOrNull { it.name == saved } }
            ?: MicSensitivity.NORMAL
        set(value) = prefs.edit().putString(KEY_MIC_SENSITIVITY_TWO_WAY, value.name).apply()

    /** Release builds: the hidden "Ride recorder" switch in Diagnostics (debug builds always record). */
    var rideRecorderOn: Boolean
        get() = prefs.getBoolean(KEY_RIDE_RECORDER, false)
        set(value) = prefs.edit().putBoolean(KEY_RIDE_RECORDER, value).apply()

    /** Host: other riders may play/pause and skip the group music from their phones (off by default). */
    var musicControlAllowed: Boolean
        get() = prefs.getBoolean(KEY_MUSIC_CONTROL_ALLOWED, false)
        set(value) = prefs.edit().putBoolean(KEY_MUSIC_CONTROL_ALLOWED, value).apply()

    /** Local music volume (0..100), kept on this phone across rides. */
    var musicVolume: Int
        get() = prefs.getInt(KEY_MUSIC_VOLUME, DEFAULT_MUSIC_VOLUME).coerceIn(0, 100)
        set(value) = prefs.edit().putInt(KEY_MUSIC_VOLUME, value.coerceIn(0, 100)).apply()

    fun joinRequest(): JoinRequest =
        JoinRequest(displayName, JoinRequest.FLAG_ANDROID or JoinRequest.FLAG_OPUS, riderKey)

    private fun defaultName(): String = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Rider"

    private companion object {
        const val PREFS = "riderlink_profile"
        const val KEY_NAME = "display_name"
        const val KEY_RIDER_KEY = "rider_key"
        const val KEY_MIC_SENSITIVITY = "mic_sensitivity"
        const val KEY_MIC_SENSITIVITY_TWO_WAY = "mic_sensitivity_two_way"
        const val KEY_RIDE_RECORDER = "ride_recorder"
        const val KEY_MUSIC_CONTROL_ALLOWED = "music_control_allowed"
        const val KEY_MUSIC_VOLUME = "music_volume"
        const val DEFAULT_MUSIC_VOLUME = 60
    }
}
