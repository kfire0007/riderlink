package com.riderlink.intercom.record

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipFile
import kotlin.math.PI
import kotlin.math.sin

class RideRecorderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `ring keeps order across the wrap and drops what doesn't fit`() {
        val ring = PcmRing(8)
        ring.write(shortArrayOf(1, 2, 3, 4, 5))
        val out = ShortArray(3)
        assertEquals(3, ring.read(out))
        ring.write(shortArrayOf(6, 7, 8, 9, 10)) // wraps: holds 4,5,6..10 = 7
        ring.write(shortArrayOf(11, 12)) // 9 > 8: dropped whole
        val all = ShortArray(16)
        val n = ring.read(all)
        assertEquals(listOf<Short>(4, 5, 6, 7, 8, 9, 10), all.take(n))
        assertEquals(2L, ring.dropped.get())
    }

    @Test
    fun `wav chunks roll over by length and stop at the cap`() {
        val dir = tmp.newFolder()
        val w = WavChunkWriter(dir, "mic", 16_000, chunkSamples = 1000, maxSamples = 2500)
        val pcm = ShortArray(700) { it.toShort() }
        repeat(5) { w.write(pcm, pcm.size) } // 3500 offered, 2500 kept
        w.close()
        val files = dir.listFiles()!!.map { it.name }.sorted()
        assertEquals(listOf("mic-0001.wav", "mic-0002.wav", "mic-0003.wav"), files)
        assertTrue(w.full)
        assertEquals(2500L, w.samplesWritten)
        assertEquals(1000, dataSamples(File(dir, "mic-0001.wav")))
        assertEquals(500, dataSamples(File(dir, "mic-0003.wav")))
        assertEquals(44 + 1000L, File(dir, "mic-0003.wav").length())
    }

    @Test
    fun `only the newest rides are kept`() {
        val root = tmp.newFolder()
        val folders = RideFolders(root, keep = 3)
        val made = (1..5).map { folders.create(1_700_000_000_000L + it * 60_000L) }
        assertEquals(made.takeLast(3).map { it.name }, folders.rides().map { it.name })
    }

    @Test
    fun `two rides in the same second get their own folders`() {
        val folders = RideFolders(tmp.newFolder())
        val a = folders.create(1_700_000_000_000L)
        val b = folders.create(1_700_000_000_000L)
        assertFalse(a == b)
        assertTrue(a.exists() && b.exists())
    }

    @Test
    fun `mic summary tells wideband from telephone band`() {
        fun tone(hz: Double) = ShortArray(16_000) { (8000 * sin(2 * PI * hz * it / 16_000)).toInt().toShort() }
        val wide = MicSecond().apply { add(tone(5000.0), 16_000) }.summary()
        val narrow = MicSecond().apply { add(tone(1000.0), 16_000) }.summary()
        assertTrue(wide, share(wide) > 0.9)
        assertTrue(narrow, share(narrow) < 0.01)
        assertTrue(narrow, narrow.contains("clipped=0"))
    }

    @Test
    fun `mic summary counts clipping and silence`() {
        val pcm = ShortArray(16_000) { i -> if (i < 3200) 0 else if (i % 2 == 0) 32_767 else -32_768 }
        val s = MicSecond().apply { add(pcm, pcm.size) }.summary()
        assertTrue(s, s.contains("silent=10"))
        assertTrue(s, s.contains("clipped=12800"))
    }

    @Test
    fun `triple press marks and the first two still toggle`() {
        val t = TriplePress(windowMs = 1500)
        assertFalse(t.press(0))
        assertFalse(t.press(400))
        assertTrue(t.press(800))
        assertFalse(t.press(900)) // starts a new count
        assertFalse(t.press(5000)) // too late for the old one: new count
        assertFalse(t.press(5300))
        assertTrue(t.press(5600))
    }

    @Test
    fun `a recorded ride has its audio, logs and a zip`() {
        val root = tmp.newFolder()
        val folders = RideFolders(root)
        var now = 1_700_000_000_000L
        val rec = RideRecorder(folders, clock = { now })
        rec.start(listOf("app 0.2.0", "phone test"))
        assertTrue(rec.recording.value)
        val frame = ShortArray(320) { (3000 * sin(2 * PI * 440 * it / 16_000)).toInt().toShort() }
        repeat(60) { rec.onMicFrame(frame); rec.onPlayedFrame(frame) }
        rec.onPacket(riderId = 2, sequence = 41, size = 30)
        rec.telemetry("link rtt=12")
        now += 1_500
        rec.mark("screen")
        rec.stop()
        assertFalse(rec.recording.value)
        val dir = rec.currentRide!!
        val names = dir.listFiles()!!.map { it.name }.toSet()
        assertTrue(names.toString(), names.containsAll(setOf("mic-0001.wav", "played-0001.wav", "events.txt", "telemetry.txt", "arrivals.txt")))
        assertEquals(60 * 320, dataSamples(File(dir, "mic-0001.wav")))
        val events = File(dir, "events.txt").readText()
        assertTrue(events, events.contains("app 0.2.0") && events.contains("+1.5 MARK (screen)"))
        assertTrue(File(dir, "telemetry.txt").readText().contains("mic frames=50"))
        assertTrue(File(dir, "arrivals.txt").readText().contains(" 2 41 30"))
        val zip = folders.zip(dir, tmp.newFolder())
        ZipFile(zip).use { z -> assertTrue(z.getEntry(dir.name + "/events.txt") != null) }
    }

    private fun share(summary: String) = summary.substringAfter("hf4k=").toDouble()

    private fun dataSamples(f: File): Int = RandomAccessFile(f, "r").use { r ->
        r.seek(40)
        val b = ByteArray(4); r.readFully(b)
        ((b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8) or ((b[2].toInt() and 0xFF) shl 16) or ((b[3].toInt() and 0xFF) shl 24)) / 2
    }
}
