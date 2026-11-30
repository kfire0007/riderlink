package com.riderlink.intercom.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The queue sheet's edits: play a picked song, remove one, reorder, with the play order kept in step. */
class QueueEditsTest {

    private val songs = listOf("a", "b", "c", "d", "e")

    private fun order(size: Int = 5, current: Int = 2, shuffle: Boolean = false, seed: Int = 3) =
        PlayOrder(Random(seed)).apply { reset(size, current, shuffle) }

    /** Everything still to play after the current song, as song names. */
    private fun rest(o: PlayOrder, queue: List<String>): List<String> {
        val out = mutableListOf<String>()
        while (true) out += queue[o.next(wrap = false) ?: break]
        return out
    }

    // --- playAt ----------------------------------------------------------------------------

    @Test
    fun playAtInOrderCarriesOnFromThePickedSong() {
        val o = order(current = 0)
        o.moveTo(3)
        assertEquals(3, o.current)
        assertEquals(listOf("e"), rest(o, songs))
    }

    @Test
    fun playAtInShufflePlaysThePickedSongAndKeepsEveryOtherStillToCome() {
        for (seed in 0 until 10) {
            val o = order(size = 9, current = 0, shuffle = true, seed = seed)
            o.next(wrap = false)
            val picked = (0 until 9).first { it != o.current && it != 0 }
            val playedBefore = setOf(0, o.current)
            o.moveTo(picked)
            assertEquals(picked, o.current)
            assertTrue(o.shuffle)
            val after = mutableListOf<Int>()
            while (true) after += o.next(wrap = false) ?: break
            assertEquals((0 until 9).toSet() - playedBefore - picked, after.toSet())
        }
    }

    // --- remove ----------------------------------------------------------------------------

    @Test
    fun removingASongBeforeTheCurrentOneKeepsItPlaying() {
        val o = order(current = 2)
        val edit = QueueEdits.remove(songs, 2, 0, o, wrap = false)!!
        assertEquals(listOf("b", "c", "d", "e"), edit.queue)
        assertEquals(1, edit.index)
        assertEquals("c", edit.queue[edit.index])
        assertFalse(edit.currentChanged)
        assertEquals(1, o.current)
        assertEquals(listOf("d", "e"), rest(o, edit.queue))
    }

    @Test
    fun removingASongAfterTheCurrentOneKeepsItPlayingAndSkipsTheRemovedOne() {
        val o = order(current = 2)
        val edit = QueueEdits.remove(songs, 2, 3, o, wrap = false)!!
        assertEquals(listOf("a", "b", "c", "e"), edit.queue)
        assertEquals(2, edit.index)
        assertFalse(edit.currentChanged)
        assertEquals(listOf("e"), rest(o, edit.queue))
    }

    @Test
    fun removingTheCurrentSongMovesToTheNextOne() {
        val o = order(current = 2)
        val edit = QueueEdits.remove(songs, 2, 2, o, wrap = false)!!
        assertEquals(listOf("a", "b", "d", "e"), edit.queue)
        assertTrue(edit.currentChanged)
        assertEquals("d", edit.queue[edit.index])
        assertEquals(edit.index, o.current)
        assertEquals(listOf("e"), rest(o, edit.queue))
    }

    @Test
    fun removingTheCurrentSongInShuffleMovesToTheNextShuffledOne() {
        for (seed in 0 until 10) {
            val queue = (0 until 6).map { "s$it" }
            val expected = rest(order(size = 6, current = 0, shuffle = true, seed = seed), queue)
            val o = order(size = 6, current = 0, shuffle = true, seed = seed)
            val edit = QueueEdits.remove(queue, 0, 0, o, wrap = false)!!
            assertTrue(edit.currentChanged)
            assertEquals(expected.first(), edit.queue[edit.index])
            assertEquals(edit.index, o.current)
            assertEquals(expected.drop(1), rest(o, edit.queue))
        }
    }

    @Test
    fun removingTheLastSongInOrderWithRepeatOffStops() {
        val o = order(current = 4)
        val edit = QueueEdits.remove(songs, 4, 4, o, wrap = false)!!
        assertTrue(edit.currentChanged)
        assertEquals(-1, edit.index)
        assertEquals(-1, o.current)
        assertEquals(0, o.first()) // Play starts from the top again
    }

    @Test
    fun removingTheLastSongInOrderWithRepeatAllWrapsToTheFirst() {
        val o = order(current = 4)
        val edit = QueueEdits.remove(songs, 4, 4, o, wrap = true)!!
        assertEquals(0, edit.index)
        assertEquals(0, o.current)
    }

    @Test
    fun removingTheOnlySongStopsWithAnEmptyQueue() {
        val o = order(size = 1, current = 0)
        val edit = QueueEdits.remove(listOf("a"), 0, 0, o, wrap = true)!!
        assertTrue(edit.queue.isEmpty())
        assertEquals(-1, edit.index)
        assertTrue(edit.currentChanged)
        assertEquals(-1, o.current)
        assertNull(o.next(wrap = true))
    }

    @Test
    fun removingWithNothingPlayingKeepsNothingPlaying() {
        val o = order(current = -1)
        val edit = QueueEdits.remove(songs, -1, 1, o, wrap = false)!!
        assertEquals(-1, edit.index)
        assertFalse(edit.currentChanged)
        assertEquals(0, o.first())
    }

    @Test
    fun removingOutsideTheQueueDoesNothing() {
        val o = order()
        assertNull(QueueEdits.remove(songs, 2, 5, o, wrap = false))
        assertNull(QueueEdits.remove(songs, 2, -1, o, wrap = false))
        assertEquals(2, o.current)
    }

    @Test
    fun removingInShuffleKeepsEverySongStillToComeOnce() {
        for (seed in 0 until 10) {
            val queue = (0 until 8).map { "s$it" }
            val o = order(size = 8, current = 0, shuffle = true, seed = seed)
            o.next(wrap = false)
            val current = queue[o.current]
            val victim = (0 until 8).first { queue[it] != current && it != 0 }
            val edit = QueueEdits.remove(queue, o.current, victim, o, wrap = false)!!
            assertEquals(current, edit.queue[edit.index])
            assertEquals(edit.index, o.current)
            val after = rest(o, edit.queue)
            assertFalse(after.contains(queue[victim]))
            assertEquals(after.size, after.toSet().size)
            assertEquals(queue.toSet() - queue[victim] - current - "s0", after.toSet())
        }
    }

    // --- move ------------------------------------------------------------------------------

    @Test
    fun movingTheCurrentSongKeepsItPlayingAndTheIndexFollowsIt() {
        val o = order(current = 1)
        val edit = QueueEdits.move(songs, 1, 1, 4, o)!!
        assertEquals(listOf("a", "c", "d", "e", "b"), edit.queue)
        assertEquals(4, edit.index)
        assertFalse(edit.currentChanged)
        assertEquals(4, o.current)
        assertTrue(rest(o, edit.queue).isEmpty()) // in order: it is now the last song
    }

    @Test
    fun movingASongFromAfterToBeforeTheCurrentOneShiftsTheIndexUp() {
        val o = order(current = 2)
        val edit = QueueEdits.move(songs, 2, 4, 0, o)!!
        assertEquals(listOf("e", "a", "b", "c", "d"), edit.queue)
        assertEquals(3, edit.index)
        assertEquals("c", edit.queue[edit.index])
        assertEquals(listOf("d"), rest(o, edit.queue))
    }

    @Test
    fun movingASongFromBeforeToAfterTheCurrentOneShiftsTheIndexDown() {
        val o = order(current = 2)
        val edit = QueueEdits.move(songs, 2, 0, 3, o)!!
        assertEquals(listOf("b", "c", "d", "a", "e"), edit.queue)
        assertEquals(1, edit.index)
        assertEquals(listOf("d", "a", "e"), rest(o, edit.queue))
    }

    @Test
    fun movingSongsOnOneSideOfTheCurrentOneLeavesItsIndex() {
        val o = order(current = 1)
        val edit = QueueEdits.move(songs, 1, 4, 2, o)!!
        assertEquals(listOf("a", "b", "e", "c", "d"), edit.queue)
        assertEquals(1, edit.index)
        assertEquals(listOf("e", "c", "d"), rest(o, edit.queue))
    }

    @Test
    fun movingInShuffleKeepsTheSameSongsToComeInTheSameOrder() {
        for (seed in 0 until 10) {
            val queue = (0 until 7).map { "s$it" }
            val probe = order(size = 7, current = 3, shuffle = true, seed = seed)
            val expected = rest(probe, queue)
            val o = order(size = 7, current = 3, shuffle = true, seed = seed)
            val edit = QueueEdits.move(queue, 3, 3, 0, o)!!
            assertEquals("s3", edit.queue[edit.index])
            assertEquals(0, edit.index)
            val moved = QueueEdits.move(edit.queue, edit.index, 6, 2, o)!!
            assertEquals("s3", moved.queue[moved.index])
            assertEquals(expected, rest(o, moved.queue))
        }
    }

    @Test
    fun movingToTheSamePlaceOrOutsideTheQueueDoesNothing() {
        val o = order()
        assertNull(QueueEdits.move(songs, 2, 1, 1, o))
        assertNull(QueueEdits.move(songs, 2, 0, 5, o))
        assertEquals(2, o.current)
    }

    @Test
    fun movedIndexShiftsOnlyTheSongsBetween() {
        // a b c d e, b (1) -> 3: a c d b e
        assertEquals(listOf(0, 3, 1, 2, 4), (0 until 5).map { PlayOrder.movedIndex(it, 1, 3) })
        // d (3) -> 0: d a b c e
        assertEquals(listOf(1, 2, 3, 0, 4), (0 until 5).map { PlayOrder.movedIndex(it, 3, 0) })
    }
}
