package com.riderlink.intercom.audio

import com.riderlink.intercom.protocol.CodecId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/** The receive buffer's rules (spec section 4, ticket 09), with a fake clock. */
class JitterBufferTest {
    private val n = AudioConfig.SAMPLES_PER_FRAME
    private var now = 1_000_000L
    private val out = ShortArray(n)

    private fun buffer() = JitterBuffer(clockMs = { now })

    /** A PCM frame whose samples all equal [v]: easy to tell apart in the output. */
    private fun JitterBuffer.pcm(seq: Long, v: Int, senderMs: Long = seq * 20) {
        val b = ByteArray(n * 2)
        for (k in 0 until n) { b[2 * k] = v.toByte(); b[2 * k + 1] = (v shr 8).toByte() }
        push(seq, senderMs, CodecId.PCM16_16K, b, 0, b.size)
    }

    /** Pops one frame, 20 ms later; returns its first sample (0 for silence). */
    private fun JitterBuffer.tick(): Int { now += 20; pop(out); return out[0].toInt() }

    @Test
    fun framesPlayInOrderAfterTheBufferFillsToItsTarget() {
        val jb = buffer()
        jb.pcm(1, 100)
        assertFalse("still filling (1 of 2 frames)", jb.pop(out))
        jb.pcm(3, 300)
        jb.pcm(2, 200)
        assertEquals(listOf(100, 200, 300), List(3) { jb.tick() })
        assertEquals(3L, jb.framesDecoded)
        assertEquals(1L, jb.talkspurts)
    }

    @Test
    fun aLatePacketIsHeldFor_andStillPlays_soTheDelayGrowsInsteadOfLosingIt() {
        val jb = buffer()
        jb.pcm(1, 100); jb.pcm(2, 200)
        assertEquals(100, jb.tick())
        assertEquals(200, jb.tick())
        assertEquals("3 hasn't come: conceal (PCM: silence) and hold", 0, jb.tick())
        jb.pcm(3, 300)
        assertEquals("the late packet still plays", 300, jb.tick())
        assertEquals(0L, jb.packetsDroppedLate)
        assertEquals("the held frame counts as concealed inside the talkspurt", 1L, jb.framesConcealedInTalkspurt)
    }

    @Test
    fun aLostPacketIsSkippedOnceLaterOnesAreHere() {
        val jb = buffer()
        jb.pcm(1, 100); jb.pcm(2, 200)
        jb.pcm(4, 400) // 3 is lost
        assertEquals(listOf(100, 200, 0, 400), List(4) { jb.tick() })
        assertEquals(1L, jb.framesConcealedInTalkspurt)
        jb.pcm(3, 300)
        assertEquals("3 is now too late", 1L, jb.packetsDroppedLate)
    }

    @Test
    fun theTalkspurtEndsAfterFiveConcealedFrames_andTheyCountAsTail() {
        val jb = buffer()
        jb.pcm(1, 100); jb.pcm(2, 200)
        jb.tick(); jb.tick()
        repeat(JitterBuffer.MAX_CONCEAL_FRAMES) { jb.tick() }
        assertFalse("then silence: the talkspurt is over", jb.pop(out))
        assertEquals(JitterBuffer.MAX_CONCEAL_FRAMES.toLong(), jb.framesConcealedTail)
        assertEquals(0L, jb.framesConcealedInTalkspurt)
    }

    @Test
    fun theNextTalkspurtStartsAfterAPause_byItsSenderTime_withNothingDroppedAsLate() {
        val jb = buffer()
        jb.pcm(1, 100, senderMs = 20); jb.pcm(2, 200, senderMs = 40)
        jb.tick(); jb.tick()
        repeat(10) { jb.tick() } // silence between sentences
        now += 1_760 // 2 s after the first talkspurt, on both phones' clocks
        // The sequence runs on, but the sender's clock jumped 2 s: a new talkspurt.
        jb.pcm(3, 300, senderMs = 2_040); now += 20; jb.pcm(4, 400, senderMs = 2_060)
        assertEquals(listOf(300, 400), List(2) { jb.tick() })
        assertEquals(0L, jb.packetsDroppedLate)
        assertEquals(2L, jb.talkspurts)
    }

    @Test
    fun aNewTalkspurtArrivingWhileTheLastOneIsStillConcealed_isBufferedAgainFirst() {
        val jb = buffer()
        jb.pcm(1, 100, senderMs = 20); jb.pcm(2, 200, senderMs = 40)
        jb.tick(); jb.tick()
        jb.tick() // holding for 3
        now += 900 // the rider paused nearly a second
        jb.pcm(3, 300, senderMs = 1_000) // seq 3 is next, but 960 ms later by the sender's clock
        assertEquals("ends the old talkspurt and waits to fill", 0, jb.tick())
        jb.pcm(4, 400, senderMs = 1_020)
        assertEquals(listOf(300, 400), List(2) { jb.tick() })
    }

    @Test
    fun burstyArrivalRaisesTheTargetForTheNextTalkspurt_withinTheMaximum() {
        val jb = buffer()
        // A Wi-Fi burst: 8 frames sent 20 ms apart arrive together.
        for (s in 1L..8L) { jb.pcm(s, s.toInt(), senderMs = s * 20) }
        repeat(8) { jb.tick() }
        repeat(6) { jb.tick() } // talkspurt over
        now += 2_000
        jb.pcm(9, 9, senderMs = 2_200)
        jb.pop(out)
        assertTrue("target ${jb.targetDelayFrames} should cover the 140 ms spread", jb.targetDelayFrames >= 7)
        assertTrue(jb.targetDelayFrames <= JitterBuffer.MAX_FRAMES)
    }

    @Test
    fun a400msWifiBurst_isBufferedWithoutOverflowDrops() {
        val jb = buffer()
        for (s in 1L..20L) {
            jb.pcm(s, s.toInt() * 10, senderMs = s * 20)
        }
        assertEquals(0L, jb.packetsDroppedOverflow)
        val decoded = List(20) { jb.tick() }
        assertEquals((1..20).map { it * 10 }, decoded)
    }

    @Test
    fun theTargetFallsBackOnceTheWindowForgetsTheBurst() {
        val jb = buffer()
        for (s in 1L..8L) jb.pcm(s, s.toInt(), senderMs = s * 20)
        repeat(20) { jb.tick() }
        now += JitterBuffer.WINDOW_MS + 1_000
        // Steady arrivals since: each packet 20 ms after the last, as sent.
        var seq = 9L
        var sender = 10_000L
        repeat(3) { jb.pcm(seq++, 1, senderMs = sender); sender += 20; now += 20 }
        jb.pop(out)
        assertEquals(JitterBuffer.MIN_FRAMES, jb.targetDelayFrames)
    }

    @Test
    fun backlogBeyondTheMaximumIsDropped_keepingTheNewest() {
        val jb = buffer()
        for (s in 1L..30L) jb.pcm(s, s.toInt(), senderMs = s * 20)
        assertEquals(JitterBuffer.MAX_BACKLOG_FRAMES, jb.currentDepthFrames)
        assertEquals(5L, jb.packetsDroppedOverflow)
        assertEquals("plays from the oldest kept frame", 6, jb.tick())
    }

    @Test
    fun aSenderThatStartsOver_isHeardAgainInsteadOfDroppedAsLate() {
        val jb = buffer()
        for (s in 5_000L..5_001L) jb.pcm(s, 1, senderMs = s * 20)
        jb.tick(); jb.tick()
        repeat(8) { jb.tick() }
        jb.pcm(1, 77, senderMs = 20); jb.pcm(2, 78, senderMs = 40)
        assertEquals(77, jb.tick())
    }

    @Test
    fun packetsWithoutASenderTimeStillPlay() {
        val jb = buffer()
        jb.pcm(1, 100, senderMs = -1); jb.pcm(2, 200, senderMs = -1)
        assertEquals(listOf(100, 200), List(2) { jb.tick() })
    }

    @Test
    fun anOpusFrameLostWithItsSuccessorHere_isRebuiltFromFec_andCountsAsLive() {
        val jb = buffer()
        val tx = OpusCodec()
        var phase = 0.0
        val packets = List(12) {
            val pcm = ShortArray(n) { (6000 * sin(phase)).toInt().toShort().also { phase += 2 * PI * 220 / AudioConfig.SAMPLE_RATE_HZ } }
            val b = ByteArray(OpusCodec.MAX_PACKET_BYTES)
            b.copyOf(tx.encode(pcm, n, b, 0))
        }
        // Packets arrive as sent, one per 20 ms; number 6 never comes.
        var live = 0
        for (s in 0 until 12) {
            now += 20
            if (s != 6) jb.push(s.toLong(), s * 20L, CodecId.OPUS, packets[s], 0, packets[s].size)
            jb.pop(out); if (jb.lastPopWasLive) live++
        }
        repeat(2) { now += 20; jb.pop(out); if (jb.lastPopWasLive) live++ }
        assertEquals(1L, jb.framesFecRecovered)
        assertEquals(0L, jb.framesConcealedInTalkspurt)
        assertEquals("every frame came from the sender, one via FEC", 12, live)
    }

    @Test
    fun theSummaryNamesEveryCount() {
        val s = buffer().summary()
        for (key in listOf("target=", "depth=", "dec=", "fec=", "conceal=", "tail=", "late=", "over=", "spurts=")) {
            assertTrue(s, s.contains(key))
        }
    }
}
