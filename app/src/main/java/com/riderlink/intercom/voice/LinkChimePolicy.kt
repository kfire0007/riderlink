package com.riderlink.intercom.voice

import com.riderlink.intercom.audio.ChimeType
import com.riderlink.intercom.ride.Cancellable

/**
 * Decides when to play in-ear link chimes so brief RF/Wi-Fi hiccups (< [PROLONGED_DROP_MS])
 * recover silently without beep spam, while real prolonged drops play [ChimeType.LINK_LOST]
 * and [ChimeType.RECONNECTED] with a cooldown ([CHIME_COOLDOWN_MS]).
 */
class LinkChimePolicy(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val schedule: (delayMs: Long, block: () -> Unit) -> Cancellable,
    private val playChime: (ChimeType) -> Unit,
    private val onProlongedDrop: (() -> Unit)? = null
) {
    private var hasLinkedOnce = false
    private var wasLinked = false
    private var notifiedLinkLost = false
    private var lastLostChimeMs = Long.MIN_VALUE / 2
    private var pendingDropTimer: Cancellable? = null

    fun onLinkChanged(linked: Boolean) {
        if (linked) {
            if (wasLinked) return
            wasLinked = true
            pendingDropTimer?.cancel()
            pendingDropTimer = null
            if (!hasLinkedOnce) {
                hasLinkedOnce = true
                playChime(ChimeType.CONNECTED)
            } else if (notifiedLinkLost) {
                notifiedLinkLost = false
                playChime(ChimeType.RECONNECTED)
            }
        } else {
            if (!wasLinked) return
            wasLinked = false
            pendingDropTimer?.cancel()
            pendingDropTimer = schedule(PROLONGED_DROP_MS) {
                pendingDropTimer = null
                if (!wasLinked && hasLinkedOnce) {
                    onProlongedDrop?.invoke()
                    val now = clockMs()
                    if (now - lastLostChimeMs >= CHIME_COOLDOWN_MS) {
                        lastLostChimeMs = now
                        notifiedLinkLost = true
                        playChime(ChimeType.LINK_LOST)
                    }
                }
            }
        }
    }

    fun reset() {
        pendingDropTimer?.cancel()
        pendingDropTimer = null
        hasLinkedOnce = false
        wasLinked = false
        notifiedLinkLost = false
        lastLostChimeMs = Long.MIN_VALUE / 2
    }

    companion object {
        const val PROLONGED_DROP_MS = 5_000L
        const val CHIME_COOLDOWN_MS = 15_000L
    }
}
