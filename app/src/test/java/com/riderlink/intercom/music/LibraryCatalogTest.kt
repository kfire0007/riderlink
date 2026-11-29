package com.riderlink.intercom.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryCatalogTest {

    private val labels = LibraryLabels(
        unknownTitle = "Untitled song",
        unknownArtist = "Unknown artist",
        unknownAlbum = "Unknown album",
        variousArtists = "Various artists",
        albumCount = { n -> if (n == 1) "1 album" else "$n albums" },
    )

    private fun song(
        id: Long,
        title: String? = "Song $id",
        artist: String? = "Artist",
        artistId: Long = 1,
        album: String? = "Album",
        albumId: Long = 1,
        durationMs: Long = 200_000,
        track: Int = 0,
        displayName: String? = "song$id.mp3",
        isMusic: Boolean = true,
    ) = RawSong(id, title, displayName, artist, artistId, album, albumId, durationMs, track, isMusic)

    @Test
    fun keepsMusicOfThirtySecondsOrMoreAndUnmeasuredSongs() {
        assertTrue(LibraryCatalog.keep(song(1, durationMs = 30_000)))
        assertTrue(LibraryCatalog.keep(song(2, durationMs = 0)))
        assertFalse(LibraryCatalog.keep(song(3, durationMs = 29_999)))
        assertFalse(LibraryCatalog.keep(song(4, isMusic = false)))
    }

    @Test
    fun titleFallsBackToFileNameThenLabel() {
        assertEquals("Money", LibraryCatalog.title(song(1, title = " Money "), labels))
        assertEquals("01 Money", LibraryCatalog.title(song(1, title = "", displayName = "01 Money.flac"), labels))
        assertEquals("01 Money", LibraryCatalog.title(song(1, title = "<unknown>", displayName = "01 Money.flac"), labels))
        assertEquals("Untitled song", LibraryCatalog.title(song(1, title = null, displayName = null), labels))
        assertEquals("Untitled song", LibraryCatalog.title(song(1, title = null, displayName = ".mp3"), labels))
    }

    @Test
    fun mediaStoreUnknownArtistAndAlbumGetLabels() {
        val r = song(1, artist = "<unknown>", album = "  ")
        assertEquals("Unknown artist", LibraryCatalog.artist(r, labels))
        assertEquals("Unknown album", LibraryCatalog.album(r, labels))
    }

    @Test
    fun allSongsAreMusicOnlyByTitleIgnoringCaseAccentsAndThe() {
        val raws = listOf(
            song(1, title = "zebra"),
            song(2, title = "The Apple"),
            song(3, title = "Éclair"),
            song(4, title = "banana"),
            song(5, title = "Ringtone", durationMs = 5_000),
            song(6, title = "Podcast", isMusic = false),
        )
        val titles = LibraryCatalog.allSongs(raws, labels).map { LibraryCatalog.title(it, labels) }
        assertEquals(listOf("The Apple", "banana", "Éclair", "zebra"), titles)
    }

    @Test
    fun albumSongsGoByDiscAndTrackWithUntrackedLast() {
        val raws = listOf(
            song(1, title = "B", track = 0, albumId = 7),
            song(2, title = "Disc2 Track1", track = 2001, albumId = 7),
            song(3, title = "Track2", track = 2, albumId = 7),
            song(4, title = "Track1", track = 1, albumId = 7),
            song(5, title = "A", track = 0, albumId = 7),
            song(6, title = "Other album", track = 1, albumId = 8),
        )
        val ids = LibraryCatalog.songsOfAlbum(raws, 7, labels).map { it.id }
        assertEquals(listOf(4L, 3L, 2L, 5L, 1L), ids)
    }

    @Test
    fun artistSongsGoAlbumByAlbumInTrackOrder() {
        val raws = listOf(
            song(1, album = "Wish You Were Here", albumId = 2, track = 2, artistId = 9),
            song(2, album = "Animals", albumId = 1, track = 2, artistId = 9),
            song(3, album = "Wish You Were Here", albumId = 2, track = 1, artistId = 9),
            song(4, album = "Animals", albumId = 1, track = 1, artistId = 9),
            song(5, album = "Animals", albumId = 1, track = 3, artistId = 10),
        )
        assertEquals(listOf(4L, 2L, 3L, 1L), LibraryCatalog.songsOfArtist(raws, 9, labels).map { it.id })
    }

    @Test
    fun playlistKeepsItsOwnOrderAndSkipsMissingOrShortSongs() {
        val raws = listOf(song(1), song(2), song(3, durationMs = 10_000))
        val members = listOf(
            PlaylistMember(2, playOrder = 1),
            PlaylistMember(99, playOrder = 2), // deleted from the phone
            PlaylistMember(3, playOrder = 3), // too short
            PlaylistMember(1, playOrder = 4),
        )
        assertEquals(listOf(2L, 1L), LibraryCatalog.songsOfPlaylist(raws, members.reversed()).map { it.id })
    }

    @Test
    fun albumsAreByNameWithArtistOrVariousArtistsAndUnknownLast() {
        val raws = listOf(
            song(1, album = "Thriller", albumId = 1, artist = "Michael Jackson"),
            song(2, album = "Thriller", albumId = 1, artist = "Michael Jackson"),
            song(3, album = "Now 42", albumId = 2, artist = "A"),
            song(4, album = "Now 42", albumId = 2, artist = "B"),
            song(5, album = "<unknown>", albumId = 3, artist = "C"),
            song(6, album = "The Abbey Road", albumId = 4, artist = "The Beatles"),
            song(7, album = "Jingles", albumId = 5, durationMs = 3_000),
        )
        val albums = LibraryCatalog.albums(raws, labels)
        assertEquals(listOf("The Abbey Road", "Now 42", "Thriller", "Unknown album"), albums.map { it.name })
        assertEquals(listOf("The Beatles", "Various artists", "Michael Jackson", "C"), albums.map { it.subtitle })
        assertEquals(listOf(1, 2, 2, 1), albums.map { it.songCount })
    }

    @Test
    fun artistsAreByNameAndCountTheirAlbums() {
        val raws = listOf(
            song(1, artist = "Queen", artistId = 1, albumId = 1),
            song(2, artist = "Queen", artistId = 1, albumId = 2),
            song(3, artist = "Queen", artistId = 1, albumId = 2),
            song(4, artist = "<unknown>", artistId = 2, albumId = 3),
            song(5, artist = "ABBA", artistId = 3, albumId = 4),
        )
        val artists = LibraryCatalog.artists(raws, labels)
        assertEquals(listOf("ABBA", "Queen", "Unknown artist"), artists.map { it.name })
        assertEquals(listOf("1 album", "2 albums", "1 album"), artists.map { it.subtitle })
        assertEquals(listOf(1, 3, 1), artists.map { it.songCount })
    }

    @Test
    fun playlistsWithoutKeptSongsAreHiddenAndUntitledGetALabel() {
        val raws = listOf(song(1), song(2), song(3, durationMs = 1_000))
        val members = mapOf(
            10L to listOf(PlaylistMember(1, 1), PlaylistMember(2, 2)),
            11L to listOf(PlaylistMember(3, 1)), // only a short clip
            12L to listOf(PlaylistMember(2, 1)),
            13L to emptyList(),
        )
        val lists = LibraryCatalog.playlists(
            raws, listOf(10L to "Road trip", 11L to "Clips", 12L to null, 13L to "Empty"),
            { members[it].orEmpty() }, "Untitled playlist",
        )
        assertEquals(listOf("Road trip", "Untitled playlist"), lists.map { it.name })
        assertEquals(listOf(2, 1), lists.map { it.songCount })
    }

    @Test
    fun searchMatchesWordStartsIgnoringCaseAndAccents() {
        assertTrue(LibraryCatalog.matches("", "anything"))
        assertTrue(LibraryCatalog.matches("  ", "anything"))
        assertTrue(LibraryCatalog.matches("beyo", "Halo", "Beyoncé"))
        assertTrue(LibraryCatalog.matches("dark moon", "The Dark Side of the Moon"))
        assertTrue(LibraryCatalog.matches("ac dc", "AC/DC"))
        assertTrue(LibraryCatalog.matches("CAFÉ", "cafe del mar"))
        assertFalse(LibraryCatalog.matches("oon", "The Dark Side of the Moon"))
        assertFalse(LibraryCatalog.matches("dark sun", "The Dark Side of the Moon"))
    }

    @Test
    fun durationReadsLikeAClock() {
        assertEquals("", LibraryCatalog.duration(0))
        assertEquals("0:30", LibraryCatalog.duration(30_000))
        assertEquals("3:07", LibraryCatalog.duration(187_400))
        assertEquals("1:02:03", LibraryCatalog.duration(3_723_000))
    }
}
