package com.riderlink.intercom.music

/**
 * A queue after an edit: the songs, the index of the current song (-1 for none), and whether the
 * current song changed because it was removed (the player then has to start [index] or stop).
 */
data class QueueEdit<T>(val queue: List<T>, val index: Int, val currentChanged: Boolean)

/**
 * The queue sheet's edits (remove, reorder), keeping the [PlayOrder] in step with the queue.
 * Pure, so they are tested off Android; [HostMusicPlayer] calls them under its lock.
 */
object QueueEdits {

    /**
     * Removes the song at [at]. Removing the current song moves on to the next one in play order
     * ([wrap] past the end, as the Next button does), or to none (-1) when there is no next song.
     * Null when [at] is not in the queue.
     */
    fun <T> remove(queue: List<T>, current: Int, at: Int, order: PlayOrder, wrap: Boolean): QueueEdit<T>? {
        if (at !in queue.indices) return null
        val songs = queue.toMutableList().apply { removeAt(at) }
        order.remove(at)
        return when {
            at < current -> QueueEdit(songs, current - 1, currentChanged = false)
            at > current -> QueueEdit(songs, current, currentChanged = false)
            else -> {
                val next = order.next(wrap)
                if (next == null) order.rewind()
                QueueEdit(songs, next ?: -1, currentChanged = true)
            }
        }
    }

    /**
     * Moves the song at [from] to [to]; the current song stays current and its index follows it.
     * Null when nothing moves.
     */
    fun <T> move(queue: List<T>, current: Int, from: Int, to: Int, order: PlayOrder): QueueEdit<T>? {
        if (from !in queue.indices || to !in queue.indices || from == to) return null
        val songs = queue.toMutableList().apply { add(to, removeAt(from)) }
        order.move(from, to)
        val index = if (current in queue.indices) PlayOrder.movedIndex(current, from, to) else current
        return QueueEdit(songs, index, currentChanged = false)
    }
}
