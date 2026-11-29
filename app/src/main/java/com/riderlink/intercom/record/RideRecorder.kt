package com.riderlink.intercom.record

import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The ride logger (ticket 21): records one Ride into its own folder for later analysis.
 *
 * - `mic-NNNN.wav`: the raw mic, before the speech detector; `played-NNNN.wav`: what this phone
 *   played. 16 kHz mono, one file a minute, at most [maxSeconds] each.
 * - `telemetry.txt`: one block a second (the voice side's sample plus the mic's own summary).
 * - `events.txt`: what happened and when, markers included. `arrivals.txt`: one line per voice
 *   packet received (rider, sequence, size), for replaying jitter-buffer targets.
 *
 * Audio and packets come from audio and receive threads and never block them: they land in rings
 * that a writer thread empties to disk several times a second. Every line starts with the
 * wall-clock time and the seconds since the ride began.
 */
class RideRecorder(
    private val folders: RideFolders,
    private val sampleRate: Int = 16_000,
    private val maxSeconds: Long = 2 * 3600L,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val _recording = MutableStateFlow(false)

    /** True while a ride is being recorded (the ride screen's badge). */
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    @Volatile
    var currentRide: File? = null
        private set

    private val mic = PcmRing(sampleRate * 4)
    private val played = PcmRing(sampleRate * 4)
    private val events = ConcurrentLinkedQueue<String>()
    private val telemetry = ConcurrentLinkedQueue<String>()

    // Packets: rider id, sequence, size and arrival time, packed into a preallocated ring.
    private val packetLock = Any()
    private val packets = LongArray(5 * 4096)
    private var packetHead = 0
    private var packetCount = 0
    private var packetsDropped = 0L

    private var writer: Thread? = null
    @Volatile private var stopRequested = false
    @Volatile private var startedAt = 0L
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** Starts recording a new ride; [header] lines (app version, phone, …) open events.txt. */
    fun start(header: List<String>) {
        if (_recording.value) return
        val now = clock()
        val dir = folders.create(now)
        currentRide = dir
        startedAt = now
        stopRequested = false
        events.clear(); telemetry.clear()
        mic.read(ShortArray(sampleRate * 4)); played.read(ShortArray(sampleRate * 4)) // drop leftovers
        synchronized(packetLock) { packetCount = 0 }
        _recording.value = true
        header.forEach { event(it) }
        writer = Thread({ writeLoop(dir) }, "RiderLink-RideLog").apply { isDaemon = true; start() }
    }

    /** Stops and closes every file. Safe to call when not recording. */
    fun stop() {
        if (!_recording.value) return
        event("ride log stopped")
        _recording.value = false
        stopRequested = true
        writer?.join(3_000)
        writer = null
    }

    /** Capture thread: one raw mic frame. */
    fun onMicFrame(pcm: ShortArray) { if (_recording.value) mic.write(pcm) }

    /** Playback thread: one frame this phone played. */
    fun onPlayedFrame(pcm: ShortArray, count: Int = pcm.size) { if (_recording.value) played.write(pcm, count) }

    /** Receive threads: one voice packet from rider [riderId]; [senderTimeMs] is its send time (or -1). */
    fun onPacket(riderId: Int, sequence: Long, size: Int, senderTimeMs: Long = -1L) {
        if (!_recording.value) return
        val now = clock()
        synchronized(packetLock) {
            if (packetCount * 5 >= packets.size) { packetsDropped++; return }
            val i = ((packetHead + packetCount) * 5) % packets.size
            packets[i] = now; packets[i + 1] = riderId.toLong(); packets[i + 2] = sequence; packets[i + 3] = size.toLong()
            packets[i + 4] = senderTimeMs
            packetCount++
        }
    }

    /** Any thread: something that happened. */
    fun event(text: String) {
        if (_recording.value) events.add(line(text))
    }

    /** Any thread: the once-a-second sample of the voice side. */
    fun telemetry(text: String) { if (_recording.value) telemetry.add(line(text)) }

    /** A marker: "something was wrong here". */
    fun mark(source: String) = event("MARK ($source)")

    private fun line(text: String): String {
        val now = clock()
        return "%s +%.1f %s".format(synchronized(stamp) { stamp.format(Date(now)) }, (now - startedAt) / 1000.0, text)
    }

    private fun writeLoop(dir: File) {
        val chunk = sampleRate * 60
        val micWav = WavChunkWriter(dir, "mic", sampleRate, chunk, maxSeconds * sampleRate)
        val playedWav = WavChunkWriter(dir, "played", sampleRate, chunk, maxSeconds * sampleRate)
        val eventsOut = File(dir, "events.txt").bufferedWriter()
        val telemetryOut = File(dir, "telemetry.txt").bufferedWriter()
        val arrivalsOut = File(dir, "arrivals.txt").bufferedWriter().apply { write("# arrival_ms rider seq bytes sender_ms\n") }
        val buf = ShortArray(sampleRate / 2)
        val frameSamples = sampleRate / FRAMES_PER_SECOND
        val second = MicSecond(frameSamples, sampleRate)
        var micFullNoted = false
        try {
            while (true) {
                val last = stopRequested
                drainAudio(mic, buf) { n ->
                    micWav.write(buf, n)
                    // One summary line per second of mic (50 frames), however the audio arrives.
                    var off = 0
                    while (off < n) {
                        val take = minOf(frameSamples, n - off)
                        second.add(buf, take, off)
                        off += take
                        if (second.frameCount >= FRAMES_PER_SECOND) telemetry.add(line(second.summary()))
                    }
                }
                drainAudio(played, buf) { n -> playedWav.write(buf, n) }
                if (micWav.full && !micFullNoted) { micFullNoted = true; event("audio cap of ${maxSeconds / 60} min reached; audio stops, logs go on") }
                drainPackets(arrivalsOut)
                drainText(events, eventsOut)
                drainText(telemetry, telemetryOut)
                eventsOut.flush(); telemetryOut.flush(); arrivalsOut.flush()
                if (last) break
                Thread.sleep(200)
            }
            if (mic.dropped.get() + played.dropped.get() + packetsDropped > 0) {
                eventsOut.write(line("dropped while writing: mic ${mic.dropped.get()} samples, played ${played.dropped.get()} samples, packets $packetsDropped") + "\n")
            }
        } catch (_: InterruptedException) {
        } finally {
            micWav.close(); playedWav.close()
            runCatching { eventsOut.close() }; runCatching { telemetryOut.close() }; runCatching { arrivalsOut.close() }
        }
    }

    private inline fun drainAudio(ring: PcmRing, buf: ShortArray, sink: (Int) -> Unit) {
        while (true) {
            val n = ring.read(buf)
            if (n <= 0) return
            sink(n)
        }
    }

    private fun drainPackets(out: BufferedWriter) {
        val copy: LongArray
        val n: Int
        synchronized(packetLock) {
            n = packetCount
            if (n == 0) return
            copy = LongArray(n * 5)
            for (k in 0 until n) {
                val i = ((packetHead + k) * 5) % packets.size
                System.arraycopy(packets, i, copy, k * 5, 5)
            }
            packetHead = (packetHead + n) % (packets.size / 5)
            packetCount = 0
        }
        for (k in 0 until n) out.write("${copy[k * 5]} ${copy[k * 5 + 1]} ${copy[k * 5 + 2]} ${copy[k * 5 + 3]} ${copy[k * 5 + 4]}\n")
    }

    private fun drainText(queue: ConcurrentLinkedQueue<String>, out: BufferedWriter) {
        while (true) {
            val s = queue.poll() ?: return
            out.write(s); out.write("\n")
        }
    }

    private companion object {
        const val FRAMES_PER_SECOND = 50
    }
}
