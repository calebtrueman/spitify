package com.localfy.app.playback

import com.localfy.app.data.Song
import com.localfy.app.playback.AutoLibrary.Companion.inCar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The media ids Android Auto sends back when a row is tapped. */
class AutoLibraryIdsTest {
    @Test fun playableIdsRoundTripIncludingRepeatsAndSlashesInNames() {
        assertEquals(AutoLibrary.PlayableRef("album:12", 345, 0), AutoLibrary.parse(AutoLibrary.playableId("album:12", 345)))
        assertEquals("playlist:3/7#2", AutoLibrary.playableId("playlist:3", 7, 2))
        assertEquals(AutoLibrary.PlayableRef("playlist:3", 7, 2), AutoLibrary.parse("playlist:3/7#2"))
        // Artist / genre names and search queries may contain slashes themselves.
        assertEquals(AutoLibrary.PlayableRef("artist:AC/DC", 9, 0), AutoLibrary.parse("artist:AC/DC/9"))
        assertEquals(AutoLibrary.PlayableRef("search:a/b", -4, 0), AutoLibrary.parse("search:a/b/-4"))
    }

    @Test fun foldersActionsAndPlainQueueIdsAreNotPlayableRefs() {
        assertNull(AutoLibrary.parse("artist:AC/DC"))
        assertNull(AutoLibrary.parse("action:shuffle_all"))
        assertNull(AutoLibrary.parse("123"))
        assertNull(AutoLibrary.parse("album:1/2#x"))
        assertEquals(123L, AutoLibrary.songId("123"))
        assertEquals(5L, AutoLibrary.songId("mix:daily1/5#1"))
        assertNull(AutoLibrary.songId("lib:albums"))
    }

    @Test fun carOnlyOffersLibraryFilesItCanPlay() {
        val song = Song(1, "T", "A", "B", 1, "A", 1000, 1, 1, 2026, null, "", 0, 0, "audio/flac", "1.flac")
        assertTrue(song.inCar)
        assertFalse(song.copy(fileName = "1.wma").inCar)
        assertFalse(song.copy(sourceUri = "spitify:track/42").inCar)
        assertTrue("podcast episodes stay", song.copy(sourceUri = "https://example.com/e.mp3", isPodcast = true).inCar)
    }
}
