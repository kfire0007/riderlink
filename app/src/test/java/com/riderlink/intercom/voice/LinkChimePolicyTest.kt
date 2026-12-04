package com.riderlink.intercom.voice

import com.riderlink.intercom.audio.ChimeType
import com.riderlink.intercom.ride.Cancellable
import org.junit.Assert.assertEquals
import org.junit.Test

class LinkChimePolicyTest {

    private var nowMs = 10_000L
    private val chimes = mutableListOf<ChimeType>()
    private val timers = mutableListOf<FakeTimer>()

    private data class FakeTimer(val fireAtMs: Long, val block: () -> Unit, var cancelled: Boolean = false)

    private fun policy(): LinkChimePolicy = LinkChimePolicy(
        clockMs = { nowMs },
        schedule = { delayMs, block ->
            val timer = FakeTimer(nowMs + delayMs, block)
            timers.add(timer)
            Cancellable { timer.cancelled = true }
        },
        playChime = { chimes.add(it) }
    )

    private fun advanceBy(ms: Long) {
        nowMs += ms
        val ready = timers.filter { !it.cancelled && it.fireAtMs <= nowMs }
        timers.removeAll(ready)
        ready.forEach { it.block() }
    }

    @Test
    fun firstLinkPlaysConnected() {
        val p = policy()
        p.onLinkChanged(true)
        assertEquals(listOf(ChimeType.CONNECTED), chimes)
    }

    @Test
    fun briefDropUnder5Seconds_recoversSilentlyWithZeroChimes() {
        val p = policy()
        p.onLinkChanged(true)
        chimes.clear()

        p.onLinkChanged(false)
        advanceBy(3_000L)
        p.onLinkChanged(true)
        advanceBy(5_000L)

        assertEquals(emptyList<ChimeType>(), chimes)
    }

    @Test
    fun prolongedDropOver5Seconds_playsLinkLostThenReconnected() {
        val p = policy()
        p.onLinkChanged(true)
        chimes.clear()

        p.onLinkChanged(false)
        advanceBy(5_000L)
        assertEquals(listOf(ChimeType.LINK_LOST), chimes)

        p.onLinkChanged(true)
        assertEquals(listOf(ChimeType.LINK_LOST, ChimeType.RECONNECTED), chimes)
    }

    @Test
    fun repeatedProlongedDropsWithinCooldown_suppressDuplicateLinkLost() {
        val p = policy()
        p.onLinkChanged(true)
        chimes.clear()

        // First prolonged drop at t=10s -> LINK_LOST at t=15s
        p.onLinkChanged(false)
        advanceBy(5_000L)
        p.onLinkChanged(true)
        assertEquals(listOf(ChimeType.LINK_LOST, ChimeType.RECONNECTED), chimes)
        chimes.clear()

        // Second prolonged drop at t=16s -> fires at t=21s (6s since last LINK_LOST < 15s cooldown)
        advanceBy(1_000L)
        p.onLinkChanged(false)
        advanceBy(5_000L)
        p.onLinkChanged(true)
        assertEquals(emptyList<ChimeType>(), chimes)

        // Third prolonged drop after cooldown (>= 15s since t=15s -> t=31s)
        advanceBy(10_000L)
        p.onLinkChanged(false)
        advanceBy(5_000L)
        assertEquals(listOf(ChimeType.LINK_LOST), chimes)
    }
}
