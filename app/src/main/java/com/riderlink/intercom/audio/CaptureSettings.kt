package com.riderlink.intercom.audio

import android.media.MediaRecorder

/** Which Android mic setting (audio source) the recorder opens. */
enum class MicSource(val androidSource: Int, val key: String) {
    VOICE_COMMUNICATION(MediaRecorder.AudioSource.VOICE_COMMUNICATION, "voice_communication"),
    VOICE_RECOGNITION(MediaRecorder.AudioSource.VOICE_RECOGNITION, "voice_recognition"),

    /** Only truly raw where the phone says it supports it; otherwise Android treats it like the default mic. */
    UNPROCESSED(MediaRecorder.AudioSource.UNPROCESSED, "unprocessed");

    companion object {
        fun parse(text: String?): MicSource? = when (text?.trim()?.lowercase()) {
            null, "" -> null
            "voice_communication", "vc", "voice_call" -> VOICE_COMMUNICATION
            "voice_recognition", "vr" -> VOICE_RECOGNITION
            "unprocessed", "raw" -> UNPROCESSED
            else -> null
        }
    }
}

/** What the app does with one of Android's capture effects. */
enum class EffectChoice(val key: String) {
    /** Don't take control: whatever the phone maker set for this mic setting runs. */
    PHONE_DEFAULT("default"),
    ON("on"),
    OFF("off");

    companion object {
        fun parse(text: String?): EffectChoice? = when (text?.trim()?.lowercase()) {
            null, "" -> null
            "default", "phone", "phone_default" -> PHONE_DEFAULT
            "on", "true", "1" -> ON
            "off", "false", "0" -> OFF
            else -> null
        }
    }
}

/**
 * The mic setting and Android effects the recorder opens with. Every build opens with [DEFAULT]
 * (spec section 2: the voice-call mic, echo cancelling and noise suppression off); debug builds can
 * switch it for tests (ticket 15). RiderLink's own level stage and limiter (VoiceLevel) follow.
 */
data class CaptureSettings(
    val source: MicSource = MicSource.VOICE_COMMUNICATION,
    val echoCancelling: EffectChoice = EffectChoice.ON,
    val automaticGain: EffectChoice = EffectChoice.ON,
    val noiseSuppression: EffectChoice = EffectChoice.ON
) {
    override fun toString(): String =
        "source=${source.key} aec=${echoCancelling.key} agc=${automaticGain.key} ns=${noiseSuppression.key}"

    /**
     * These settings with any of the given texts applied; a null or blank text keeps the current
     * value. Returns null, naming the bad text, if one can't be read.
     */
    fun with(source: String?, aec: String?, agc: String?, ns: String?): Result<CaptureSettings> {
        fun <T> read(name: String, text: String?, parse: (String?) -> T?, current: T): T {
            if (text.isNullOrBlank()) return current
            return parse(text) ?: throw IllegalArgumentException("$name: can't read \"$text\"")
        }
        return runCatching {
            CaptureSettings(
                source = read("source", source, MicSource::parse, this.source),
                echoCancelling = read("aec", aec, EffectChoice::parse, echoCancelling),
                automaticGain = read("agc", agc, EffectChoice::parse, automaticGain),
                noiseSuppression = read("ns", ns, EffectChoice::parse, noiseSuppression)
            )
        }
    }

    companion object {
        /** The old behaviour, kept for A/B tests: the voice-call mic with all three effects forced on. */
        val FORCED_ON = CaptureSettings()

        /**
         * What every ride uses (tickets 11 and 15): the voice-call mic with echo cancelling, gain
         * control and noise suppression switched off. Off is taken, not left to the phone: both test
         * phones run echo cancelling and noise suppression by default, and that made the vivo muffled.
         */
        val DEFAULT = CaptureSettings(
            source = MicSource.VOICE_COMMUNICATION,
            echoCancelling = EffectChoice.OFF,
            automaticGain = EffectChoice.OFF,
            noiseSuppression = EffectChoice.OFF
        )
    }
}
