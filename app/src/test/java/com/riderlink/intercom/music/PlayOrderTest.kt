package com.riderlink.intercom.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class PlayOrderTest {

    private fun order(size: Int, current: Int = 0, shuffle: Boolean = false, seed: Int = 7) =
        PlayOrder(Random(seed)).apply { reset(size, current, shuffle) }

    @Test
    fun inOrderPlaysTheQueueThenStopsWhenRepeatIsOff() {
        val o = order(3)
        assertEquals(1, o.next(wrap = false))
        assertEquals(2, o.next(wrap = false))
        assertNull(o.next(wrap = false))
        assertEquals(2, o.current) // stays on the last song
    }

    @Test
    fun repeatAllWrapsToTheFirstSong() {
        val o = order(3, current = 2)
        assertEquals(0, o.next(wrap = true))
        assertEquals(1, o.next(wrap = true))
    }

    @Test
    fun previousGoesBackAndStopsAtTheFirstSong() {
        val o = order(3, current = 1)
        assertEquals(0, o.previous())
        assertEquals(0, o.previous())
    }

    @Test
    fun shuffleVisitsEverySongOnceBeforeRepeating() {
        for (seed in 0 until 20) {
            val o = order(14, current = 5, shuffle = true, seed = seed)
            val played = mutableListOf(o.current)
            while (true) played += o.next(wrap = false) ?: break
            assertEquals(5, played.first()) // turning shuffle on keeps the current song
            assertEquals((0 until 14).toSet(), played.toSet())
            assertEquals(14, played.size)
        }
    }

    @Test
    fun shuffleWithRepeatAllStartsAFreshRoundThatAlsoCoversEverySong() {
        for (seed in 0 until 20) {
            val o = order(5, current = 0, shuffle = true, seed = seed)
            val first = mutableListOf(o.current)
            repeat(4) { first += o.next(wrap = true)!! }
            val second = mutableListOf<Int>()
            repeat(5) { second += o.next(wrap = true)!! }
            assertEquals((0 until 5).toSet(), first.toSet())
            assertEquals((0 until 5).toSet(), second.toSet())
            assertNotEquals("no song twice in a row across the wrap", first.last(), second.first())
        }
    }

    @Test
    fun previousInShuffleGoesBackThroughWhatPlayed() {
        val o = order(10, current = 3, shuffle = true)
        val played = mutableListOf(o.current)
        repeat(4) { played += o.next(wrap = false)!! }
        assertEquals(played[3], o.previous())
        assertEquals(played[2], o.previous())
        assertEquals(played[3], o.next(wrap = false)) // forward again retraces the same order
    }

    @Test
    fun turningShuffleOffContinuesFromTheCurrentSongInQueueOrder() {
        val o = order(6, current = 0, shuffle = true)
        val now = o.next(wrap = false)!!
        o.setShuffle(false, now)
        assertEquals(now, o.current)
        if (now + 1 < 6) assertEquals(now + 1, o.next(wrap = false)) else assertNull(o.next(wrap = false))
    }

    @Test
    fun songsAddedDuringShuffleAreStillToCome() {
        val o = order(4, current = 2, shuffle = true)
        o.next(wrap = false)
        o.append(3)
        val rest = mutableListOf<Int>()
        while (true) rest += o.next(wrap = false) ?: break
        assertTrue(rest.containsAll(listOf(4, 5, 6)))
        assertEquals(2 + rest.size, 7)
    }

    @Test
    fun startingASongDirectlyInShuffleKeepsTheRestToCome() {
        val o = order(8, current = 0, shuffle = true)
        o.moveTo(6)
        assertEquals(6, o.current)
        assertEquals(0, o.previous())
        assertEquals(6, o.next(wrap = false))
        val played = mutableListOf(0, 6)
        while (true) played += o.next(wrap = false) ?: break
        assertEquals((0 until 8).toSet(), played.toSet())
        assertEquals(8, played.size)
    }

    @Test
    fun emptyQueueHasNothingToPlay() {
        val o = order(0, current = -1)
        assertEquals(-1, o.current)
        assertNull(o.first())
        assertNull(o.next(wrap = true))
        assertNull(o.previous())
    }
}
