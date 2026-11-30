package com.riderlink.intercom.music

import java.text.Normalizer
import java.util.Locale

/**
 * One row of `MediaStore.Audio.Media` exactly as the cursor gave it (nulls and all), so the
 * filtering, naming and sorting in [LibraryCatalog] stays free of Android and runs in unit tests.
 * [track] is MediaStore's TRACK: disc * 1000 + track number, 0 when unknown.
 */
data class RawSong(
    val id: Long,
    val title: String?,
    val displayName: String?,
    val artist: String?,
    val artistId: Long,
    val album: String?,
    val albumId: Long,
    val durationMs: Long,
    val track: Int,
    val isMusic: Boolean = true,
)

/** One member of a MediaStore playlist: which song, and where it sits in the playlist. */
data class PlaylistMember(val audioId: Long, val playOrder: Int)

/** The words [LibraryCatalog] falls back on, from the app's strings (so tests can pass plain ones). */
data class LibraryLabels(
    val unknownTitle: String,
    val unknownArtist: String,
    val unknownAlbum: String,
    val variousArtists: String,
    /** An artist's subtitle, e.g. "3 albums". */
    val albumCount: (Int) -> String,
)

/**
 * The pure half of [MusicLibrary]: which MediaStore rows count as music, what to call them, and
 * in what order to show them. Albums by name, an album's songs by disc and track, an artist's songs
 * by album then track, all songs by title, playlists by name with their own order inside.
 * "Unknown album" and "Unknown artist" (from "<unknown>" or blank tags) sort last.
 */
object LibraryCatalog {
    /** Shorter than this is a notification, a voice memo or a jingle, not group music. */
    const val MIN_DURATION_MS = 30_000L

    /** MediaStore writes this when a tag is missing. */
    private const val MEDIASTORE_UNKNOWN = "<unknown>"

    /** Music, and not a short clip. A duration of 0 means MediaStore has not measured it yet: kept. */
    fun keep(r: RawSong): Boolean = r.isMusic && (r.durationMs <= 0 || r.durationMs >= MIN_DURATION_MS)

    /** The tag title, else the file name without its extension, else [LibraryLabels.unknownTitle]. */
    fun title(r: RawSong, labels: LibraryLabels): String =
        known(r.title) ?: known(r.displayName)?.let(::stripExtension)?.let(::known) ?: labels.unknownTitle

    fun artist(r: RawSong, labels: LibraryLabels): String = known(r.artist) ?: labels.unknownArtist

    fun album(r: RawSong, labels: LibraryLabels): String = known(r.album) ?: labels.unknownAlbum

    /** All the music, by title (then artist). */
    fun allSongs(raws: List<RawSong>, labels: LibraryLabels): List<RawSong> =
        raws.filter(::keep).sortedWith(
            compareBy<RawSong, String>(nameOrder) { title(it, labels) }
                .thenBy(nameOrder) { artist(it, labels) }
                .thenBy { it.id }
        )

    /** One album's songs, by disc and track; untracked songs last, by title. */
    fun songsOfAlbum(raws: List<RawSong>, albumId: Long, labels: LibraryLabels): List<RawSong> =
        raws.filter { keep(it) && it.albumId == albumId }.sortedWith(trackOrder(labels))

    /** One artist's songs, album by album, each album in track order. */
    fun songsOfArtist(raws: List<RawSong>, artistId: Long, labels: LibraryLabels): List<RawSong> =
        raws.filter { keep(it) && it.artistId == artistId }.sortedWith(
            compareBy<RawSong, String>(nameOrder) { album(it, labels) }
                .thenBy { it.albumId }
                .then(trackOrder(labels))
        )

    /** A playlist's songs in its own order, skipping members that are gone or not music. */
    fun songsOfPlaylist(raws: List<RawSong>, members: List<PlaylistMember>): List<RawSong> {
        val byId = raws.filter(::keep).associateBy { it.id }
        return members.sortedBy { it.playOrder }.mapNotNull { byId[it.audioId] }
    }

    /** Albums with at least one kept song, by name. The subtitle is the artist, or "Various artists". */
    fun albums(raws: List<RawSong>, labels: LibraryLabels): List<MusicLibrary.Group> =
        raws.filter(::keep).groupBy { it.albumId }.map { (id, songs) ->
            val artists = songs.map { artist(it, labels) }.distinct()
            MusicLibrary.Group(
                id = id,
                name = album(songs.first(), labels),
                subtitle = artists.singleOrNull() ?: labels.variousArtists,
                songCount = songs.size,
            )
        }.sortedWith(unknownLast(labels.unknownAlbum))

    /** Artists with at least one kept song, by name. The subtitle counts their albums. */
    fun artists(raws: List<RawSong>, labels: LibraryLabels): List<MusicLibrary.Group> =
        raws.filter(::keep).groupBy { it.artistId }.map { (id, songs) ->
            MusicLibrary.Group(
                id = id,
                name = artist(songs.first(), labels),
                subtitle = labels.albumCount(songs.map { it.albumId }.distinct().size),
                songCount = songs.size,
            )
        }.sortedWith(unknownLast(labels.unknownArtist))

    /** Playlists that still hold at least one kept song, by name. */
    fun playlists(
        raws: List<RawSong>,
        playlists: List<Pair<Long, String?>>,
        membersOf: (Long) -> List<PlaylistMember>,
        untitled: String,
    ): List<MusicLibrary.Group> {
        val kept = raws.filter(::keep).mapTo(HashSet()) { it.id }
        return playlists.mapNotNull { (id, name) ->
            val count = membersOf(id).count { it.audioId in kept }
            if (count == 0) null else MusicLibrary.Group(id, known(name) ?: untitled, "", count)
        }.sortedWith(groupOrder)
    }

    /**
     * True when every word of [query] starts a word in one of [fields], ignoring case and accents
     * ("beyo" finds "Beyoncé", "dark moon" finds "The Dark Side of the Moon"). A blank query matches.
     */
    fun matches(query: String, vararg fields: String): Boolean {
        val words = fold(query).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val fieldWords = fields.flatMap { fold(it).split(' ') }.filter { it.isNotEmpty() }
        return words.all { w -> fieldWords.any { it.startsWith(w) } }
    }

    /** "3:07", or "1:02:03" past an hour; "" when unknown. */
    fun duration(ms: Long): String {
        if (ms <= 0) return ""
        val s = ms / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, sec)
        else String.format(Locale.ROOT, "%d:%02d", m, sec)
    }

    /** A name to sort by: lower case, no accents, no leading "The " or punctuation. */
    fun sortKey(name: String): String {
        val f = fold(name)
        return if (f.startsWith("the ") && f.length > 4) f.substring(4) else f
    }

    private fun known(s: String?): String? = s?.trim()?.takeIf { it.isNotEmpty() && it != MEDIASTORE_UNKNOWN }

    private fun stripExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot >= 0) name.substring(0, dot) else name
    }

    /** Lower case, accents dropped, anything but letters and digits turned into single spaces. */
    private fun fold(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()

    private val nameOrder: Comparator<String> = compareBy<String> { sortKey(it).isEmpty() }.thenBy { sortKey(it) }.thenBy { it }

    private val groupOrder: Comparator<MusicLibrary.Group> =
        compareBy<MusicLibrary.Group, String>(nameOrder) { it.name }.thenBy { it.id }

    private fun unknownLast(unknown: String): Comparator<MusicLibrary.Group> =
        compareBy<MusicLibrary.Group> { it.name == unknown }.then(groupOrder)

    private fun trackOrder(labels: LibraryLabels): Comparator<RawSong> =
        compareBy<RawSong> { it.track <= 0 }
            .thenBy { it.track }
            .thenBy(nameOrder) { title(it, labels) }
            .thenBy { it.id }
}
