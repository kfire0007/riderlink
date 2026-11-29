package com.riderlink.intercom.music

import kotlin.random.Random

/**
 * The order songs play in, as queue indices. In order mode it is simply 0, 1, 2, …; with shuffle on
 * it is a shuffled list, so every song plays once before any repeats, and [previous] walks back
 * through what actually played. The queue changes only through [append], [remove] and [move].
 *
 * Not thread-safe: [HostMusicPlayer] uses it under its lock.
 */
class PlayOrder(private val random: Random = Random.Default) {

    private val order = ArrayList<Int>()
    private var pos = -1

    var shuffle: Boolean = false
        private set

    /** The queue index now playing, or -1 before the first song. */
    val current: Int get() = order.getOrNull(pos) ?: -1

    /** True when there is nothing after the current song (without wrapping). */
    val atEnd: Boolean get() = pos >= order.size - 1

    /** Rebuilds the order for a queue of [size] songs with [current] playing (or -1). */
    fun reset(size: Int, current: Int, shuffle: Boolean) {
        this.shuffle = shuffle
        order.clear()
        order.addAll(0 until size)
        pos = -1
        val valid = current in 0 until size
        if (shuffle) {
            order.shuffle(random)
            if (valid) {
                order.remove(Integer.valueOf(current))
                order.add(0, current)
                pos = 0
            }
        } else if (valid) {
            pos = current
        }
    }

    /** Turns shuffle on or off; [current] keeps playing and starts the new order. */
    fun setShuffle(on: Boolean, current: Int) = reset(order.size, current, on)

    /** [count] songs were added to the end of the queue. With shuffle, they land among the unplayed. */
    fun append(count: Int) {
        val start = order.size
        for (i in start until start + count) {
            if (shuffle) order.add(random.nextInt(pos + 1, order.size + 1), i) else order.add(i)
        }
    }

    /** The first song to play from the top, or null when the queue is empty. */
    fun first(): Int? {
        if (order.isEmpty()) return null
        pos = 0
        return order[0]
    }

    /**
     * Makes [index] the current song (a song started directly). In shuffle it becomes the next one
     * played, so the songs still waiting keep their places.
     */
    fun moveTo(index: Int) {
        if (index !in order.indices || current == index) return
        if (!shuffle) {
            pos = index
            return
        }
        val at = order.indexOf(index)
        order.removeAt(at)
        if (at <= pos) pos--
        order.add(pos + 1, index)
        pos++
    }

    /**
     * Steps to the next song. At the end: with [wrap], starts over (a fresh shuffle that doesn't open
     * with the song that just played); without it, returns null and stays put.
     */
    fun next(wrap: Boolean): Int? {
        if (order.isEmpty()) return null
        if (pos + 1 < order.size) return order[++pos]
        if (!wrap) return null
        if (shuffle && order.size > 1) {
            val last = order.getOrNull(pos)
            order.shuffle(random)
            if (order[0] == last) {
                val swap = random.nextInt(1, order.size)
                order[0] = order[swap]
                order[swap] = last
            }
        }
        pos = 0
        return order[0]
    }

    /**
     * Song [index] left the queue; the songs after it in the queue each move down one index. If it
     * was the current song, the position steps back one, so [next] gives the song that followed it
     * in play order (and [current] is briefly the one before it: move on with [next] or [rewind]).
     */
    fun remove(index: Int) {
        val at = order.indexOf(index)
        if (at < 0) return
        order.removeAt(at)
        if (at <= pos) pos--
        for (i in order.indices) if (order[i] > index) order[i]--
    }

    /**
     * The queue song at [from] moved to [to] (the others between shift over by one). The current
     * song stays current. In order mode the order is still the queue order; in shuffle the songs
     * keep their places in the shuffled order.
     */
    fun move(from: Int, to: Int) {
        if (from !in order.indices || to !in order.indices || from == to) return
        if (!shuffle) {
            if (pos >= 0) pos = movedIndex(pos, from, to)
            return
        }
        for (i in order.indices) order[i] = movedIndex(order[i], from, to)
    }

    /** Back to before the first song: nothing is current, and [first] or [next] starts from the top. */
    fun rewind() {
        pos = -1
    }

    /** Steps back to the song played before; at the first song, stays on it. Null when empty. */
    fun previous(): Int? {
        if (order.isEmpty()) return null
        pos = (pos - 1).coerceAtLeast(0)
        return order[pos]
    }

    companion object {
        /** Where queue index [i] ends up when the song at [from] moves to [to]. */
        fun movedIndex(i: Int, from: Int, to: Int): Int = when {
            i == from -> to
            from < to && i in (from + 1)..to -> i - 1
            from > to && i in to until from -> i + 1
            else -> i
        }
    }
}
