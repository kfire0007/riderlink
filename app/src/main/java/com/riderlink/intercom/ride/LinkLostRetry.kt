package com.riderlink.intercom.ride

/**
 * A Peer that lost the Host keeps trying to get back, and gives up after a while.
 *
 * A *spell* starts when the Peer's ride becomes Network lost. While it lasts, every time the ride
 * settles back into Network lost or Failed (the last attempt didn't get through), the next retry is
 * scheduled after the next delay in [retryDelaysMs] (the last delay repeats). The spell ends when the
 * link is back ([stop] on Riding) or the ride ends; if it is still going after [giveUpAfterMs], [giveUp]
 * runs once.
 *
 * Runs on the Ride's [scheduler] only, like the rest of ride state.
 */
internal class LinkLostRetry(
    private val scheduler: RideScheduler,
    private val retry: () -> Unit,
    private val giveUp: () -> Unit,
    /** How many retries this spell has scheduled so far (0 when it ends). */
    private val onAttempts: (Int) -> Unit = {},
    private val retryDelaysMs: List<Long> = RETRY_DELAYS_MS,
    private val giveUpAfterMs: Long = GIVE_UP_AFTER_MS
) {
    init {
        require(retryDelaysMs.isNotEmpty())
    }

    private var retryTimer: Cancellable? = null
    private var giveUpTimer: Cancellable? = null
    private var retriesScheduled = 0

    /** Bumped by [stop], so a timer that fires after being cancelled does nothing. */
    private var generation = 0L

    /** A spell is going: the Peer lost the Host and hasn't got back yet. */
    val active: Boolean get() = giveUpTimer != null

    /** The Peer's ride is Network lost: start a spell if none is going, and schedule the next retry. */
    fun onLinkLost() {
        if (!active) {
            val myGeneration = generation
            giveUpTimer = scheduler.postDelayed(giveUpAfterMs) {
                if (myGeneration != generation) return@postDelayed
                stop()
                giveUp()
            }
        }
        scheduleRetry()
    }

    /** The Peer's ride is Failed: if a spell is going, that was a retry that didn't get through; try again. */
    fun onAttemptFailed() {
        if (active) scheduleRetry()
    }

    /** A retry is starting now (ours, or the rider tapped Retry): drop the pending one. */
    fun onRetryStarted() {
        retryTimer?.cancel()
        retryTimer = null
    }

    /** The link is back, or the ride ended: no more retries, no giving up. */
    fun stop() {
        generation++
        retryTimer?.cancel()
        retryTimer = null
        giveUpTimer?.cancel()
        giveUpTimer = null
        if (retriesScheduled != 0) onAttempts(0)
        retriesScheduled = 0
    }

    private fun scheduleRetry() {
        retryTimer?.cancel()
        val delay = retryDelaysMs[minOf(retriesScheduled, retryDelaysMs.lastIndex)]
        retriesScheduled++
        onAttempts(retriesScheduled)
        val myGeneration = generation
        retryTimer = scheduler.postDelayed(delay) {
            if (myGeneration != generation) return@postDelayed
            retryTimer = null
            retry()
        }
    }

    companion object {
        /** Waits before each retry: 3 s, 6 s, 12 s, 20 s, then every 30 s. */
        val RETRY_DELAYS_MS = listOf(3_000L, 6_000L, 12_000L, 20_000L, 30_000L)

        /** How long a Peer keeps trying before it ends the ride. */
        const val GIVE_UP_AFTER_MS = 10 * 60_000L
    }
}
