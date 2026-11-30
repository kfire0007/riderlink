package com.riderlink.intercom.music

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.riderlink.intercom.R

/**
 * Android's music library (MediaStore), so the Host can add group music by album, artist,
 * playlist or song instead of picking files. Only music (`IS_MUSIC != 0`) of 30 s or more is
 * listed; what counts, what things are called and their order live in [LibraryCatalog].
 *
 * Every call reads MediaStore and may take a moment on a big library: call from a background
 * thread (e.g. `withContext(Dispatchers.IO)`). The song scan is cached in this object; [refresh]
 * drops it. Needs [requiredPermission]; without it the lists are empty. Thread-safe.
 */
class MusicLibrary(context: Context) {
    data class Song(val uri: Uri, val title: String, val artist: String, val durationMs: Long)

    /** An album, artist or playlist: [subtitle] is an album's artist or an artist's album count. */
    data class Group(val id: Long, val name: String, val subtitle: String, val songCount: Int)

    private val appContext = context.applicationContext
    private val resolver: ContentResolver = appContext.contentResolver
    private val labels = LibraryLabels(
        unknownTitle = appContext.getString(R.string.library_unknown_title),
        unknownArtist = appContext.getString(R.string.library_unknown_artist),
        unknownAlbum = appContext.getString(R.string.library_unknown_album),
        variousArtists = appContext.getString(R.string.library_various_artists),
        albumCount = { n -> appContext.resources.getQuantityString(R.plurals.library_album_count, n, n) },
    )

    @Volatile
    private var scan: List<RawSong>? = null

    /** True when the app may read the music library. */
    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, requiredPermission()) == PackageManager.PERMISSION_GRANTED

    /** Forgets the cached scan, so the next call sees songs added or removed since. */
    fun refresh() {
        scan = null
    }

    fun albums(): List<Group> = LibraryCatalog.albums(songs(), labels)
    fun artists(): List<Group> = LibraryCatalog.artists(songs(), labels)

    fun playlists(): List<Group> = LibraryCatalog.playlists(
        songs(), queryPlaylists(), ::queryMembers, appContext.getString(R.string.library_untitled_playlist)
    )

    fun songsOfAlbum(id: Long): List<Song> = LibraryCatalog.songsOfAlbum(songs(), id, labels).map(::toSong)
    fun songsOfArtist(id: Long): List<Song> = LibraryCatalog.songsOfArtist(songs(), id, labels).map(::toSong)
    fun songsOfPlaylist(id: Long): List<Song> = LibraryCatalog.songsOfPlaylist(songs(), queryMembers(id)).map(::toSong)
    fun allSongs(): List<Song> = LibraryCatalog.allSongs(songs(), labels).map(::toSong)

    private fun toSong(r: RawSong) = Song(
        uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, r.id),
        title = LibraryCatalog.title(r, labels),
        artist = LibraryCatalog.artist(r, labels),
        durationMs = r.durationMs,
    )

    /** Not cached without permission, so the lists fill in as soon as it is granted. */
    private fun songs(): List<RawSong> = scan ?: if (!hasPermission()) emptyList() else querySongs().also { scan = it }

    private fun querySongs(): List<RawSong> {
        if (!hasPermission()) return emptyList()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ARTIST_ID,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.TRACK,
        )
        val out = ArrayList<RawSong>()
        runCatching {
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection,
                "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, null
            )?.use { c ->
                val id = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val title = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val name = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val artist = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val artistId = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST_ID)
                val album = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val albumId = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                val duration = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val track = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
                while (c.moveToNext()) {
                    out += RawSong(
                        id = c.getLong(id),
                        title = c.getString(title),
                        displayName = c.getString(name),
                        artist = c.getString(artist),
                        artistId = c.getLong(artistId),
                        album = c.getString(album),
                        albumId = c.getLong(albumId),
                        durationMs = c.getLong(duration),
                        track = c.getInt(track),
                    )
                }
            }
        }
        return out
    }

    @Suppress("DEPRECATION") // Playlists still read fine on Android 12+; there is no replacement.
    private fun queryPlaylists(): List<Pair<Long, String?>> {
        if (!hasPermission()) return emptyList()
        val out = ArrayList<Pair<Long, String?>>()
        runCatching {
            resolver.query(
                MediaStore.Audio.Playlists.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Playlists._ID, MediaStore.Audio.Playlists.NAME), null, null, null
            )?.use { c ->
                val id = c.getColumnIndexOrThrow(MediaStore.Audio.Playlists._ID)
                val name = c.getColumnIndexOrThrow(MediaStore.Audio.Playlists.NAME)
                while (c.moveToNext()) out += c.getLong(id) to c.getString(name)
            }
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun queryMembers(playlistId: Long): List<PlaylistMember> {
        if (!hasPermission()) return emptyList()
        val out = ArrayList<PlaylistMember>()
        runCatching {
            resolver.query(
                MediaStore.Audio.Playlists.Members.getContentUri(MediaStore.VOLUME_EXTERNAL, playlistId),
                arrayOf(MediaStore.Audio.Playlists.Members.AUDIO_ID, MediaStore.Audio.Playlists.Members.PLAY_ORDER),
                null, null, null
            )?.use { c ->
                val audio = c.getColumnIndexOrThrow(MediaStore.Audio.Playlists.Members.AUDIO_ID)
                val order = c.getColumnIndexOrThrow(MediaStore.Audio.Playlists.Members.PLAY_ORDER)
                while (c.moveToNext()) out += PlaylistMember(c.getLong(audio), c.getInt(order))
            }
        }
        return out
    }

    companion object {
        /** `READ_MEDIA_AUDIO` on Android 13+, `READ_EXTERNAL_STORAGE` before. */
        fun requiredPermission(): String =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.READ_MEDIA_AUDIO
            else Manifest.permission.READ_EXTERNAL_STORAGE
    }
}
