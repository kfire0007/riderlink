package com.riderlink.intercom.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MusicQueueStoreTest {

    @Test
    fun aQueueComesBackExactlyAsSaved() {
        val queue = SavedQueue(
            tracks = listOf(
                SavedTrack("content://com.android.externalstorage.documents/document/primary%3AMusic%2Fa.mp3", "Highway Song"),
                SavedTrack("content://x/tree/primary%3AMusic/document/primary%3AMusic%2Fb.flac", "Tab\there, new\nline, back\\slash"),
                SavedTrack("content://x/document/3", "")
            ),
            index = 1,
            shuffle = true,
            repeat = RepeatMode.ONE
        )
        assertEquals(queue, MusicQueueStore.decode(MusicQueueStore.encode(queue)))
    }

    @Test
    fun anEmptyQueueRoundTrips() {
        val queue = SavedQueue(repeat = RepeatMode.ALL)
        assertEquals(queue, MusicQueueStore.decode(MusicQueueStore.encode(queue)))
    }

    @Test
    fun nothingSavedOrSomethingElseGivesNull() {
        assertNull(MusicQueueStore.decode(null))
        assertNull(MusicQueueStore.decode(""))
        assertNull(MusicQueueStore.decode("{\"queue\":[]}"))
    }

    @Test
    fun aBadIndexOrRepeatFallsBackSafely() {
        val text = MusicQueueStore.encode(SavedQueue(listOf(SavedTrack("content://x/1", "One")), index = 0))
            .replaceFirst("0\t0\tOFF", "9\t0\tSOMETIMES")
        val decoded = MusicQueueStore.decode(text)!!
        assertEquals(-1, decoded.index)
        assertEquals(RepeatMode.OFF, decoded.repeat)
        assertEquals(1, decoded.tracks.size)
    }
}
