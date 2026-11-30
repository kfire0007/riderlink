package com.riderlink.intercom.music

import android.content.SharedPreferences

/** One remembered song: its document uri (as a string) and title. */
data class SavedTrack(val uri: String, val title: String)

/** What the Host's player remembers between app launches. */
data class SavedQueue(
    val tracks: List<SavedTrack> = emptyList(),
    val index: Int = -1,
    val shuffle: Boolean = false,
    val repeat: RepeatMode = RepeatMode.OFF
)

/**
 * Keeps the music queue in SharedPreferences as one string, so it survives the app being killed.
 * The (de)serialising is pure ([encode] / [decode]) so it can be tested off Android.
 */
class MusicQueueStore(private val prefs: SharedPreferences) {

    fun load(): SavedQueue? = decode(prefs.getString(KEY, null))

    fun save(queue: SavedQueue) {
        prefs.edit().putString(KEY, encode(queue)).apply()
    }

    companion object {
        const val PREFS_NAME = "music_queue"
        private const val KEY = "queue"
        private const val HEADER = "riderlink-music-queue 1"

        /**
         * A header line, then "index TAB shuffle TAB repeat", then one "uri TAB title" line per song.
         * Backslash, tab, CR and newline inside fields are escaped, so the separators stay unambiguous.
         */
        fun encode(queue: SavedQueue): String = buildString {
            append(HEADER).append('\n')
            append(queue.index).append('\t')
            append(if (queue.shuffle) '1' else '0').append('\t')
            append(queue.repeat.name)
            for (t in queue.tracks) {
                append('\n').append(escape(t.uri)).append('\t').append(escape(t.title))
            }
        }

        /** The queue in [text], or null if it is missing or not something [encode] wrote. */
        fun decode(text: String?): SavedQueue? {
            if (text.isNullOrEmpty()) return null
            val lines = text.split('\n')
            if (lines.size < 2 || lines[0] != HEADER) return null
            val head = lines[1].split('\t')
            if (head.size < 3) return null
            val tracks = lines.drop(2).mapNotNull { line ->
                val fields = line.split('\t')
                if (fields.size < 2 || fields[0].isEmpty()) null
                else SavedTrack(unescape(fields[0]), unescape(fields[1]))
            }
            val index = head[0].toIntOrNull()?.takeIf { it in tracks.indices } ?: -1
            val repeat = RepeatMode.entries.firstOrNull { it.name == head[2] } ?: RepeatMode.OFF
            return SavedQueue(tracks, index, shuffle = head[1] == "1", repeat = repeat)
        }

        private fun escape(s: String): String = buildString(s.length) {
            for (c in s) when (c) {
                '\\' -> append("\\\\")
                '\t' -> append("\\t")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> append(c)
            }
        }

        private fun unescape(s: String): String = buildString(s.length) {
            var i = 0
            while (i < s.length) {
                val c = s[i++]
                if (c != '\\' || i == s.length) {
                    append(c)
                    continue
                }
                when (val e = s[i++]) {
                    't' -> append('\t')
                    'n' -> append('\n')
                    'r' -> append('\r')
                    else -> append(e)
                }
            }
        }
    }
}
