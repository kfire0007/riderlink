package com.riderlink.intercom.audio

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

/** The Host's per-rider encoders on worker threads (spec 8.2, ADR 0005). */
class MixEncodersTest {
    private val n = AudioConfig.SAMPLES_PER_FRAME
    private val sent = Collections.synchronizedList(mutableListOf<Pair<Any, Int>>())
    private val made = AtomicInteger()
    @Volatile private var sendDelayMs = 0L
    private val encoders = MixEncoders(
        workers = 2,
        newEncoder = { made.incrementAndGet(); OpusCodec() },
        send = { rider, _, len -> if (sendDelayMs > 0) Thread.sleep(sendDelayMs); sent += rider to len }
    )

    @After fun tearDown() = encoders.close()

    private fun tone(hz: Double) = ShortArray(n) { (5000 * sin(2 * PI * hz * it / 16_000)).toInt().toShort() }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!cond()) {
            check(System.currentTimeMillis() < until) { "timed out waiting for $what" }
            Thread.sleep(2)
        }
    }

    @Test
    fun inline_forATwoWayRide_encodesAndSendsRightAway_withOneEncoderAllRide() {
        val inline = MixEncoders(
            workers = 0,
            newEncoder = { made.incrementAndGet(); OpusCodec() },
            send = { rider, _, len -> sent += rider to len }
        )
        try {
            inline.ensure(listOf("pillion"))
            assertEquals("encoder made when the rider joins", 1, made.get())
            repeat(50) {
                inline.submit("pillion", tone(300.0))
                assertEquals("sent before submit returns", it + 1, sent.size)
                inline.tick()
            }
            assertEquals(1, made.get())
            assertEquals(0L, inline.skipped)
            assertEquals(50L, inline.encoded)
            inline.ensure(emptyList())
            inline.submit("pillion", tone(300.0))
            assertEquals("nothing for a rider who left", 50, sent.size)
        } finally {
            inline.close()
        }
    }

    @Test
    fun eachRiderGetsOneEncoder_madeWhenTheyJoin_beforeTheirFirstFrame() {
        encoders.ensure(listOf("ana", "ben", "cy"))
        waitFor("3 encoders") { made.get() == 3 }
        encoders.ensure(listOf("ana", "ben", "cy"))
        Thread.sleep(20)
        assertEquals("no new encoders for the same riders", 3, made.get())
    }

    @Test
    fun everyFrameIsEncodedAndSent_whenTheWorkersKeepUp() {
        val riders = listOf("ana", "ben", "cy", "dee")
        encoders.ensure(riders)
        repeat(50) { round ->
            riders.forEach { r -> encoders.submit(r, tone(300.0)) }
            encoders.tick()
            // Give the workers the time a mix tick gives them (on a phone a libopus encode is ~0.1 ms).
            waitFor("round $round") { sent.size == 4 * (round + 1) }
        }
        for (r in riders) assertEquals(50, sent.count { it.first == r })
        assertEquals(0L, encoders.skipped)
        assertTrue(sent.all { it.second > 0 })
    }

    @Test
    fun aFrameNotEncodedBeforeTheNextOne_isSkipped_andTheNewerOneSent() {
        encoders.ensure(listOf("ana"))
        waitFor("encoder") { made.get() == 1 }
        sendDelayMs = 50 // the worker is stuck sending
        encoders.submit("ana", tone(300.0))
        Thread.sleep(10) // the worker has taken frame 1 and is busy
        encoders.submit("ana", tone(310.0)) // waits in the slot
        encoders.submit("ana", tone(320.0)) // replaces it: one skip
        waitFor("2 packets") { sent.size == 2 }
        assertEquals(1L, encoders.skipped)
    }

    @Test
    fun manySkipsOverSeveralSeconds_meanTheHostIsStruggling() {
        encoders.ensure(listOf("ana"))
        waitFor("encoder") { made.get() == 1 }
        sendDelayMs = 200
        repeat(5 * 50) { t ->
            encoders.submit("ana", tone(300.0)) // the worker can't keep up: most frames skip
            encoders.tick()
            if (t % 25 == 0) Thread.sleep(1)
        }
        assertTrue("struggling after ${encoders.skipped} skips", encoders.struggling)
    }

    @Test
    fun aRiderWhoLeftLosesTheirEncoder() {
        encoders.ensure(listOf("ana", "ben"))
        waitFor("2 encoders") { made.get() == 2 }
        encoders.ensure(listOf("ana"))
        assertTrue(encoders.summary(), encoders.summary().contains("encoders=1"))
        encoders.submit("ben", tone(300.0)) // ignored: ben left
        Thread.sleep(20)
        assertFalse(sent.any { it.first == "ben" })
    }

    @Test
    fun theBitrateChangeReachesEveryEncoder() {
        encoders.ensure(listOf("ana"))
        repeat(20) { i -> encoders.submit("ana", tone(300.0)); waitFor("packet $i") { sent.size == i + 1 } }
        val voice = sent.map { it.second }.average()
        sent.clear()
        encoders.setBitrate(OpusCodec.MUSIC_BITRATE_BPS)
        repeat(20) { i -> encoders.submit("ana", tone(300.0)); waitFor("packet $i") { sent.size == i + 1 } }
        val music = sent.map { it.second }.average()
        assertTrue("40 kbps packets ($music B) are bigger than 24 kbps ones ($voice B)", music > voice)
    }
}
