package com.riderlink.intercom.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureSettingsTest {

    @Test
    fun `release default is the voice-call mic with every effect forced on`() {
        val s = CaptureSettings.FORCED_ON
        assertEquals(MicSource.VOICE_COMMUNICATION, s.source)
        assertEquals(EffectChoice.ON, s.echoCancelling)
        assertEquals(EffectChoice.ON, s.automaticGain)
        assertEquals(EffectChoice.ON, s.noiseSuppression)
    }

    @Test
    fun `only the given parts change`() {
        val s = CaptureSettings.FORCED_ON.with(source = "voice_recognition", aec = null, agc = "off", ns = "").getOrThrow()
        assertEquals(CaptureSettings(MicSource.VOICE_RECOGNITION, EffectChoice.ON, EffectChoice.OFF, EffectChoice.ON), s)
    }

    @Test
    fun `short names and case are accepted`() {
        val s = CaptureSettings.FORCED_ON.with(source = "RAW", aec = "Default", agc = "0", ns = "phone").getOrThrow()
        assertEquals(
            CaptureSettings(MicSource.UNPROCESSED, EffectChoice.PHONE_DEFAULT, EffectChoice.OFF, EffectChoice.PHONE_DEFAULT),
            s
        )
        assertEquals(MicSource.VOICE_COMMUNICATION, MicSource.parse("vc"))
        assertEquals(MicSource.VOICE_RECOGNITION, MicSource.parse(" vr "))
    }

    @Test
    fun `a bad value is refused and names the part`() {
        val result = CaptureSettings.FORCED_ON.with(source = null, aec = null, agc = "loud", ns = null)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.startsWith("agc"))
    }

    @Test
    fun `the log line names every part`() {
        val s = CaptureSettings(MicSource.UNPROCESSED, EffectChoice.PHONE_DEFAULT, EffectChoice.OFF, EffectChoice.ON)
        assertEquals("source=unprocessed aec=default agc=off ns=on", s.toString())
    }
}
