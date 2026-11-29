package com.riderlink.intercom.record

/**
 * Counts headset-button presses so a quick triple press can drop a ride-log marker without
 * changing mute or push-to-talk: the first two presses toggle as usual (so they cancel out), and
 * the third, within [windowMs] of the first, is the marker instead of a third toggle.
 */
class TriplePress(private val windowMs: Long = 1_500L) {
    private var firstAt = 0L
    private var count = 0

    /** A press at [nowMs]: true if it completes a triple press (don't toggle; mark instead). */
    fun press(nowMs: Long): Boolean {
        if (count == 0 || nowMs - firstAt > windowMs) {
            firstAt = nowMs
            count = 1
            return false
        }
        count++
        if (count >= 3) {
            count = 0
            return true
        }
        return false
    }
}
