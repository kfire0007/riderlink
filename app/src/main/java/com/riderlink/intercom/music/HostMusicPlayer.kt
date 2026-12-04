package com.riderlink.intercom.music

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.riderlink.intercom.audio.AudioConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/** Pull-only music for the Host's mixer: one 16 kHz mono 20 ms frame per call, never blocking. */
fun interface MusicFrameSource {
    /** Fills [out] and returns true when music is playing and a frame is ready; false otherwise. */
    fun readFrame(out: ShortArray): Boolean
}

data class MusicTrack(val uri: Uri, val title: String)

enum class RepeatMode { OFF, ALL, ONE }

data class MusicState(
    val queue: List<MusicTrack> = emptyList(),
    val index: Int = -1,
    val playing: Boolean = false,
    val shuffle: Boolean = false,
    val repeat: RepeatMode = RepeatMode.OFF
) {
    val current: MusicTrack? get() = queue.getOrNull(index)

    /** What the group should see as playing (null when paused or empty). */
    val nowPlaying: String? get() = if (playing) current?.title else null
}

/** Where the current song is: updated about twice a second while playing; durationMs 0 when unknown. */
data class MusicProgress(val positionMs: Long = 0, val durationMs: Long = 0)

/**
 * RiderLink's own mini music player for group rides (docs/adr/0003). The Host picks songs from its
 * phone; this decodes them itself (any format Android's MediaCodec plays: MP3, AAC, FLAC, …), turns
 * them into the intercom's 16 kHz mono, and hands the mixer one frame per tick.
 *
 * Memory stays small: a song is streamed, never loaded whole, through a ½-second [PcmRingBuffer].
 * The decoder thread blocks when the buffer is full, so it only works as fast as the group listens.
 *
 * The queue, the current song, shuffle and repeat are remembered across app restarts
 * ([MusicQueueStore]); a restored queue comes back paused.
 */
class HostMusicPlayer(
    private val context: Context,
    private val log: (String) -> Unit = {}
) : MusicFrameSource {

    private val _state = MutableStateFlow(MusicState())
    val state: StateFlow<MusicState> = _state.asStateFlow()

    private val _progress = MutableStateFlow(MusicProgress())

    /** Position in the current song, as heard by the group (frames handed to the mixer). */
    val progress: StateFlow<MusicProgress> = _progress.asStateFlow()

    /** Frames of the current song handed to the mixer; counted on the mix thread, reset on track change. */
    private val framesPlayed = AtomicInteger()

    @Volatile
    private var durationMs = 0L

    private val order = PlayOrder()
    private val store = MusicQueueStore(context.getSharedPreferences(MusicQueueStore.PREFS_NAME, Context.MODE_PRIVATE))

    /** One buffer per track, so a stopping decoder can never write into the next song. */
    @Volatile
    private var ring = newRing()
    private val lock = Any()
    private var decoder: Thread? = null

    /** Bumped on every track change; a decoder thread from an older generation stops. */
    @Volatile
    private var generation = 0

    init {
        restore()
    }

    // --- Queue and transport ---------------------------------------------------------------

    /** Adds [uris] to the end of the queue; starts playing if nothing was. */
    fun add(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread({
                uris.forEach(::keepReadable)
                addTracks(uris.map { MusicTrack(it, titleOf(it)) })
            }, "RiderLink-MusicAdd").apply {
                isDaemon = true
                start()
            }
            return
        }
        uris.forEach(::keepReadable)
        addTracks(uris.map { MusicTrack(it, titleOf(it)) })
    }

    private fun addTracks(tracks: List<MusicTrack>) {
        if (tracks.isEmpty()) return
        synchronized(lock) {
            val s = _state.value
            val startNow = s.current == null || (!s.playing && order.atEnd && ring.available == 0)
            order.append(tracks.size)
            publishLocked(s.copy(queue = s.queue + tracks))
            if (startNow) playIndexLocked(s.queue.size)
        }
    }

    fun togglePlay() = synchronized(lock) {
        val s = _state.value
        when {
            s.current == null -> order.first()?.let(::playIndexLocked) ?: Unit
            s.playing -> publishLocked(s.copy(playing = false))
            decoder == null -> playIndexLocked(s.index) // finished or never started: replay
            else -> publishLocked(s.copy(playing = true))
        }
    }

    /** The next song in play order. Past the last one it wraps when repeat is ALL or ONE, else stops. */
    fun next() = synchronized(lock) {
        val s = _state.value
        val nextIndex = order.next(wrap = s.repeat != RepeatMode.OFF)
        if (nextIndex != null) playIndexLocked(nextIndex) else stopLocked()
    }

    /** The song played before this one (back through the shuffle); at the first song, restarts it. */
    fun previous() = synchronized(lock) {
        order.previous()?.let(::playIndexLocked)
        Unit
    }

    /** Shuffle on or off; the current song keeps playing either way. */
    fun toggleShuffle() = synchronized(lock) {
        val s = _state.value
        order.setShuffle(!s.shuffle, s.index)
        publishLocked(s.copy(shuffle = !s.shuffle))
    }

    /** OFF -> ALL -> ONE -> OFF. */
    fun cycleRepeat() = synchronized(lock) {
        val s = _state.value
        val repeat = when (s.repeat) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        publishLocked(s.copy(repeat = repeat))
    }

    /** Stops and empties the queue (shuffle and repeat stay as they were), and lets go of the songs' files. */
    fun clearQueue() {
        synchronized(lock) {
            stopDecoderLocked()
            val s = _state.value
            order.reset(0, -1, s.shuffle)
            publishLocked(MusicState(shuffle = s.shuffle, repeat = s.repeat))
            resetProgress()
        }
        // The music queue is the only thing in the app that keeps document permissions: release them all.
        runCatching {
            val resolver = context.contentResolver
            for (p in resolver.persistedUriPermissions) {
                runCatching { resolver.releasePersistableUriPermission(p.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
        }
    }

    /**
     * Plays the song at [index] now (picked from the queue sheet). Shuffle and repeat stay as they
     * are; the play order carries on from there. The song already playing just keeps playing, and a
     * paused one resumes.
     */
    fun playAt(index: Int) = synchronized(lock) {
        val s = _state.value
        when {
            index !in s.queue.indices -> Unit
            index == s.index && s.playing -> Unit
            index == s.index && decoder != null -> publishLocked(s.copy(playing = true))
            else -> playIndexLocked(index)
        }
    }

    /**
     * Removes the song at [index]. Removing the song now playing moves on to the next one (as Next
     * does), or stops when there is none; a paused song's removal leaves the next one ready, paused.
     */
    fun removeAt(index: Int) {
        val removed = synchronized(lock) {
            val s = _state.value
            val edit = QueueEdits.remove(s.queue, s.index, index, order, wrap = s.repeat != RepeatMode.OFF) ?: return
            if (!edit.currentChanged) {
                publishLocked(s.copy(queue = edit.queue, index = edit.index))
            } else {
                stopDecoderLocked()
                resetProgress()
                publishLocked(s.copy(queue = edit.queue, index = edit.index, playing = false))
                if (s.playing && edit.index >= 0) playIndexLocked(edit.index)
            }
            s.queue[index].takeUnless { gone -> edit.queue.any { it.uri == gone.uri } }
        }
        removed?.let { releaseReadable(it.uri) }
    }

    /** Moves the song at [from] to [to] in the queue; the current song keeps playing and [MusicState.index] follows it. */
    fun move(from: Int, to: Int) = synchronized(lock) {
        val s = _state.value
        val edit = QueueEdits.move(s.queue, s.index, from, to, order) ?: return@synchronized
        publishLocked(s.copy(queue = edit.queue, index = edit.index))
    }

    /**
     * Adds every song in the folder [treeUri] (and its subfolders), sorted by name. Reads the
     * folder on a background thread, since a big music folder takes a while to list.
     */
    fun addFolder(treeUri: Uri) {
        keepReadable(treeUri)
        Thread({
            val songs = runCatching { audioFilesIn(treeUri) }
                .onFailure { log("Music: couldn't read the folder: ${it.message}") }
                .getOrDefault(emptyList())
            if (songs.isEmpty()) log("Music: no songs in that folder") else add(songs)
        }, "RiderLink-MusicFolder").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * The ride ended: stop decoding and let the codec go, but keep the queue and where it was.
     * Play starts the current song again on the next ride.
     */
    fun stopForRideEnd() = synchronized(lock) {
        stopLocked()
    }

    override fun readFrame(out: ShortArray): Boolean {
        if (!_state.value.playing || !ring.readFrame(out)) return false
        val frames = framesPlayed.incrementAndGet()
        if (frames % PROGRESS_EVERY_FRAMES == 0) publishProgress(frames)
        return true
    }

    private fun publishProgress(frames: Int) {
        val duration = durationMs
        var position = frames.toLong() * AudioConfig.FRAME_DURATION_MS
        if (duration > 0) position = position.coerceAtMost(duration)
        _progress.value = MusicProgress(position, duration)
    }

    private fun resetProgress() {
        framesPlayed.set(0)
        durationMs = 0
        _progress.value = MusicProgress()
    }

    // --- Remembering the queue -------------------------------------------------------------

    /** Sets the state, and saves it when anything worth remembering changed. */
    private fun publishLocked(new: MusicState) {
        val old = _state.value
        _state.value = new
        if (old.queue !== new.queue || old.index != new.index || old.shuffle != new.shuffle || old.repeat != new.repeat) {
            runCatching {
                store.save(SavedQueue(new.queue.map { SavedTrack(it.uri.toString(), it.title) }, new.index, new.shuffle, new.repeat))
            }.onFailure { log("Music: couldn't save the queue: ${it.message}") }
        }
    }

    private fun restore() {
        val saved = runCatching { store.load() }.getOrNull() ?: return
        val queue = saved.tracks.map { MusicTrack(Uri.parse(it.uri), it.title) }
        synchronized(lock) {
            order.reset(queue.size, saved.index, saved.shuffle)
            _state.value = MusicState(queue, saved.index, playing = false, shuffle = saved.shuffle, repeat = saved.repeat)
        }
    }

    /** Asks to keep reading a picked document (or folder) after the app restarts; some pickers can't grant it. */
    private fun keepReadable(uri: Uri) {
        runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    /** Lets go of a removed song's own document permission (songs from a picked folder share the folder's). */
    private fun releaseReadable(uri: Uri) {
        runCatching {
            val resolver = context.contentResolver
            if (resolver.persistedUriPermissions.any { it.uri == uri }) {
                resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    // --- Decoding --------------------------------------------------------------------------

    private fun playIndexLocked(index: Int) {
        val s = _state.value
        val track = s.queue.getOrNull(index) ?: return stopLocked()
        stopDecoderLocked()
        order.moveTo(index)
        resetProgress()
        val trackRing = newRing().also { ring = it }
        val myGeneration = ++generation
        publishLocked(s.copy(index = index, playing = true))
        decoder = Thread({ decodeAndAdvance(track, trackRing, myGeneration) }, "RiderLink-Music").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopLocked() {
        stopDecoderLocked()
        publishLocked(_state.value.copy(playing = false))
    }

    private fun stopDecoderLocked() {
        generation++
        ring.close()
        decoder?.interrupt()
        decoder = null
    }

    /**
     * Songs in a row that ended within a second of starting (wouldn't open or decode). On the
     * second road test a whole queue of 246 such songs raced by in a tenth of a second; now the
     * player stops after [MAX_QUICK_FAILURES] and says why.
     */
    private var quickFailures = 0

    private fun decodeAndAdvance(track: MusicTrack, ring: PcmRingBuffer, myGeneration: Int) {
        val startedAt = System.nanoTime()
        val finished = try {
            decode(track, ring, myGeneration)
        } catch (e: Exception) {
            // Stopped (next, previous, ride ended): the interrupt isn't a broken song.
            if (generation != myGeneration || e is InterruptedException) return
            log("Music: couldn't play '${track.title}': ${e.message}")
            true // skip a broken file rather than stall the queue
        }
        if (!finished) return
        // Let the buffered tail play out, then move on.
        while (generation == myGeneration && ring.available >= AudioConfig.SAMPLES_PER_FRAME) {
            try {
                Thread.sleep(AudioConfig.FRAME_DURATION_MS.toLong())
            } catch (_: InterruptedException) {
                return
            }
        }
        synchronized(lock) {
            if (generation != myGeneration) return
            decoder = null
            val s = _state.value
            quickFailures = if (System.nanoTime() - startedAt < QUICK_FAILURE_NANOS) quickFailures + 1 else 0
            if (quickFailures >= MAX_QUICK_FAILURES) {
                log("Music: stopped, $quickFailures songs in a row would not play (last: '${track.title}')")
                quickFailures = 0
                publishLocked(s.copy(playing = false))
                return
            }
            // Repeat ONE replays this song; otherwise on through the play order (ALL wraps, OFF stops).
            val nextIndex = if (s.repeat == RepeatMode.ONE) s.index else order.next(wrap = s.repeat == RepeatMode.ALL)
            if (nextIndex != null) playIndexLocked(nextIndex) else publishLocked(s.copy(playing = false))
        }
    }

    /** Streams [track] into the ring. Returns true at the end of the song, false if stopped early. */
    private fun decode(track: MusicTrack, ring: PcmRingBuffer, myGeneration: Int): Boolean {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, track.uri, null)
            val trackIndex = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("no audio track")
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            if (format.containsKey(MediaFormat.KEY_DURATION) && generation == myGeneration) {
                durationMs = (format.getLong(MediaFormat.KEY_DURATION) / 1000).coerceAtLeast(0)
                publishProgress(framesPlayed.get())
            }
            runCatching { format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) }
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            require(sampleRate > 0 && channels > 0) { "invalid audio format: ${sampleRate}Hz ${channels}ch" }
            var floatPcm = false
            var resampler = Resampler(sampleRate, AudioConfig.SAMPLE_RATE_HZ)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var extractorDone = false
            var stalledOutputs = 0
            var mono = ShortArray(4096)
            var shorts = ShortArray(8192)
            var floats = FloatArray(0)
            val out = ShortArray(4096)

            while (generation == myGeneration) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        if (extractorDone) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val buf = codec.getInputBuffer(inIdx)!!
                            val size = extractor.readSampleData(buf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                if (!extractor.advance()) extractorDone = true
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        require(sampleRate > 0 && channels > 0) { "invalid output format: ${sampleRate}Hz ${channels}ch" }
                        val pcmEnc = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else {
                            AudioFormat.ENCODING_PCM_16BIT
                        }
                        require(pcmEnc == AudioFormat.ENCODING_PCM_16BIT || pcmEnc == AudioFormat.ENCODING_PCM_FLOAT) {
                            "unsupported PCM encoding: $pcmEnc"
                        }
                        floatPcm = pcmEnc == AudioFormat.ENCODING_PCM_FLOAT
                        resampler = Resampler(sampleRate, AudioConfig.SAMPLE_RATE_HZ)
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone && ++stalledOutputs >= MAX_STALLED_OUTPUTS) {
                            throw IllegalStateException("decoder stalled after EOS")
                        }
                    }
                    outIdx >= 0 -> {
                        stalledOutputs = 0
                        val buf = codec.getOutputBuffer(outIdx)!!.order(ByteOrder.LITTLE_ENDIAN)
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val frames = if (floatPcm) info.size / 4 / channels else info.size / 2 / channels
                        val samples = frames * channels
                        if (mono.size < frames) mono = ShortArray(frames)
                        // Bulk-copy out of the codec's buffer (per-sample ByteBuffer reads are slow), then downmix.
                        if (floatPcm) {
                            if (floats.size < samples) floats = FloatArray(samples)
                            buf.asFloatBuffer().get(floats, 0, samples)
                            downmix(frames, channels, mono) { floats[it] * 32767f }
                        } else {
                            if (shorts.size < samples) shorts = ShortArray(samples)
                            buf.asShortBuffer().get(shorts, 0, samples)
                            if (channels == 1) {
                                System.arraycopy(shorts, 0, mono, 0, frames)
                            } else {
                                downmix(frames, channels, mono) { shorts[it].toFloat() }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)

                        var n = 0
                        var ok = true
                        resampler.process(mono, frames) { sample ->
                            out[n++] = sample
                            if (n == out.size) {
                                ok = ok && ring.write(out, n)
                                n = 0
                            }
                        }
                        if (ok && n > 0) ok = ring.write(out, n)
                        if (!ok) return false // stopped while waiting for room
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                    }
                }
            }
            return false
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** Averages interleaved channels into [mono]; [sample] reads one interleaved sample as 16-bit scale. */
    private inline fun downmix(frames: Int, channels: Int, mono: ShortArray, sample: (Int) -> Float) {
        var i = 0
        for (f in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) sum += sample(i++)
            mono[f] = (sum / channels).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun newRing() = PcmRingBuffer(capacitySamples = AudioConfig.SAMPLE_RATE_HZ / 2)

    private fun titleOf(uri: Uri): String {
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "Song"
        return name.substringBeforeLast('.').ifBlank { name }
    }

    /** Audio documents under [treeUri], depth-first, each folder sorted by name. */
    private fun audioFilesIn(treeUri: Uri): List<Uri> {
        val songs = mutableListOf<Uri>()
        fun walk(documentId: String, depth: Int) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            val entries = mutableListOf<Triple<String, String, String>>()
            context.contentResolver.query(children, columns, null, null, null)?.use { c ->
                while (c.moveToNext()) entries += Triple(c.getString(0), c.getString(1).orEmpty(), c.getString(2).orEmpty())
            }
            for ((id, _, mime) in entries.sortedBy { it.second.lowercase() }) {
                when {
                    mime == DocumentsContract.Document.MIME_TYPE_DIR ->
                        if (depth < MAX_FOLDER_DEPTH) walk(id, depth + 1)
                    mime.startsWith("audio/") -> songs += DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                }
            }
        }
        walk(DocumentsContract.getTreeDocumentId(treeUri), depth = 0)
        return songs
    }

    private companion object {
        /** A song that ends this soon after starting didn't really play. */
        private const val QUICK_FAILURE_NANOS = 1_000_000_000L

        /** After this many such songs in a row the player stops instead of racing through the queue. */
        private const val MAX_QUICK_FAILURES = 3

        const val TIMEOUT_US = 10_000L
        const val MAX_STALLED_OUTPUTS = 250
        const val MAX_FOLDER_DEPTH = 3

        /** 25 frames of 20 ms: progress updates twice a second. */
        const val PROGRESS_EVERY_FRAMES = 500 / AudioConfig.FRAME_DURATION_MS
    }
}
