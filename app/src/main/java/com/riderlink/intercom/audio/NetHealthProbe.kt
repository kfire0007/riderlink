package com.riderlink.intercom.audio

import android.media.AudioTrack
import android.os.Build
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * [DEBUG-net] Temporary instrumentation (debug builds): every 2 s, how audio arrived, was played and
 * was mixed, to find why voices sound robotic with some phones hosting. Delete with the fix.
 *
 * Threads: [onArrival] from receive threads, [onRead] from the capture thread, [onTick] and
 * [report] from the playback thread.
 */
class NetHealthProbe(private val log: (String) -> Unit) {
    private val lastArrivalNs = ConcurrentHashMap<Any, Long>()
    @Volatile private var arrivalGapMaxMs = 0L
    private val arrivalGapsOver60 = AtomicInteger()
    private val arrivals = AtomicInteger()

    @Volatile private var lastReadNs = 0L
    @Volatile private var readGapMaxMs = 0L
    @Volatile private var readGapsOver30 = 0
    @Volatile private var reads = 0

    private var lastTickNs = 0L
    private var tickGapMaxMs = 0L
    private var tickGapsOver30 = 0
    private var tickGapsOver50 = 0
    private var ticks = 0
    private var tickCostMaxUs = 0L
    private var windowStartNs = 0L

    private val previous = HashMap<Any, LongArray>()
    private var previousUnderruns = -1
    private var previousMicOverwritten = 0L
    private var previousMicMissed = 0L

    fun onArrival(source: Any) {
        val now = System.nanoTime()
        arrivals.incrementAndGet()
        val prev = lastArrivalNs.put(source, now) ?: return
        val gapMs = (now - prev) / 1_000_000L
        if (gapMs > 500) return // between talkspurts, not jitter
        if (gapMs > arrivalGapMaxMs) arrivalGapMaxMs = gapMs
        if (gapMs > 60) arrivalGapsOver60.incrementAndGet()
    }

    fun onRead() {
        val now = System.nanoTime()
        reads++
        val prev = lastReadNs
        lastReadNs = now
        if (prev == 0L) return
        val gapMs = (now - prev) / 1_000_000L
        if (gapMs > readGapMaxMs) readGapMaxMs = gapMs
        if (gapMs > 30) readGapsOver30++
    }

    fun onTick(costUs: Long) {
        val now = System.nanoTime()
        ticks++
        if (costUs > tickCostMaxUs) tickCostMaxUs = costUs
        if (lastTickNs != 0L) {
            val gapMs = (now - lastTickNs) / 1_000_000L
            if (gapMs > tickGapMaxMs) tickGapMaxMs = gapMs
            if (gapMs > 30) tickGapsOver30++
            if (gapMs > 50) tickGapsOver50++
        }
        lastTickNs = now
        if (windowStartNs == 0L) windowStartNs = now
    }

    /** Logs one line every 2 s. [buffers] are the jitter buffers being played (per rider, or the Host's mix). */
    fun report(
        role: String,
        buffers: Map<out Any, JitterBuffer>,
        track: AudioTrack?,
        micOverwritten: Long,
        micMissed: Long
    ) {
        val now = System.nanoTime()
        if (windowStartNs == 0L || now - windowStartNs < 2_000_000_000L) return
        val sb = StringBuilder("[DEBUG-net] ").append(role)
        sb.append(" ticks ").append(ticks).append(" tickGapMax ").append(tickGapMaxMs)
            .append(" >30ms ").append(tickGapsOver30).append(" >50ms ").append(tickGapsOver50)
            .append(" tickCostMaxUs ").append(tickCostMaxUs)
        sb.append(" | reads ").append(reads).append(" readGapMax ").append(readGapMaxMs)
            .append(" >30ms ").append(readGapsOver30)
        sb.append(" | arrivals ").append(arrivals.getAndSet(0)).append(" arrGapMax ").append(arrivalGapMaxMs)
            .append(" >60ms ").append(arrivalGapsOver60.getAndSet(0))
        if (track != null) {
            val underruns = if (Build.VERSION.SDK_INT >= 24) track.underrunCount else -1
            val delta = if (previousUnderruns < 0) 0 else underruns - previousUnderruns
            previousUnderruns = underruns
            sb.append(" | trackUnderruns +").append(delta)
            if (Build.VERSION.SDK_INT >= 24) sb.append(" trackBuf ").append(track.bufferSizeInFrames)
            sb.append(" out ").append(track.routedDevice?.type)
        }
        sb.append(" | hostMic overwritten +").append(micOverwritten - previousMicOverwritten)
            .append(" missed +").append(micMissed - previousMicMissed)
        previousMicOverwritten = micOverwritten
        previousMicMissed = micMissed
        var i = 0
        for ((key, buffer) in buffers) {
            val now3 = longArrayOf(buffer.packetsReceived, buffer.packetsDroppedLate, buffer.packetsLostPlc)
            val before = previous.put(key, now3) ?: longArrayOf(0, 0, 0)
            sb.append(" | buf").append(i++).append(" rx +").append(now3[0] - before[0])
                .append(" late +").append(now3[1] - before[1])
                .append(" plc +").append(now3[2] - before[2])
                .append(" depth ").append(buffer.currentDepthFrames)
        }
        log(sb.toString())
        arrivalGapMaxMs = 0L
        readGapMaxMs = 0L; readGapsOver30 = 0; reads = 0
        tickGapMaxMs = 0L; tickGapsOver30 = 0; tickGapsOver50 = 0; ticks = 0; tickCostMaxUs = 0L
        windowStartNs = now
    }
}
