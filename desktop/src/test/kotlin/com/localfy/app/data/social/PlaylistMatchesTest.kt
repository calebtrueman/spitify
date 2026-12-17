package com.localfy.app.data.social

import com.localfy.app.data.Song
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PlaylistMatchesTest {
    private val dir: File = Files.createTempDirectory("matches").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun tearDown() { scope.cancel(); dir.deleteRecursively() }

    private fun song(id: Long, title: String, artist: String, duration: Long = 200_000, uri: String? = null) =
        Song(id, title, artist, "Album", 1, artist, duration, 1, 1, 2020, null, "/music", 0, 0, "audio/flac", sourceUri = uri)

    private val library = listOf(song(1, "Café del Mar", "Energy 52"), song(2, "Hey Jude", "The Beatles", 431_000), song(3, "Hey Jude", "The Beatles", 300_000))
    private var current = library
    private fun matches() = PlaylistMatches(scope, librarySongs = { current }, file = File(dir, "m.json"))

    @Test fun prefersLibraryIgnoringAccentsCaseAndSmallDurationDrift() = runBlocking {
        val m = matches()
        assertEquals(1L, m.resolve(SharedTrack(title = "cafe DEL mar", artist = "ENERGY 52", durationMs = 203_000)).id)
        assertEquals(2L, m.resolve(SharedTrack(title = "Hey Jude", artist = "The Beatles", durationMs = 430_000)).id)
        assertEquals(1L, m.resolve(SharedTrack(title = "Café del Mar", artist = "Energy 52", durationMs = 0)).id)
    }

    @Test fun neverStreamsATrackThatIsntHere() = runBlocking {
        val m = matches()
        // A catalogue id (an older device's streamed song) doesn't make a song playable here.
        val streamed = SharedTrack(title = "Unknown", artist = "X", sourceID = "42")
        assertEquals("“Unknown” isn't on this computer.", runCatching { m.resolve(streamed) }.exceptionOrNull()?.message)
        assertTrue(PlaylistMatches.key(streamed) in m.failed.value)
        // Its file is added later: found, and no longer listed as failed.
        current = library + song(9, "Unknown", "X")
        assertEquals(9L, m.resolve(streamed).id)
        assertFalse(PlaylistMatches.key(streamed) in m.failed.value)
    }

    @Test fun failureIsRememberedUntilChoice() = runBlocking {
        val m = matches()
        val track = SharedTrack(title = "Nowhere", artist = "Nobody", durationMs = 1000)
        assertTrue(runCatching { m.resolve(track) }.exceptionOrNull()!!.message!!.contains("isn't on this computer"))
        assertTrue(PlaylistMatches.key(track) in m.failed.value)
        m.choose(track, library[1])
        eventually { PlaylistMatches.key(track) !in m.failed.value }
        assertEquals(2L, m.resolve(track).id)
        delay(500)
        // Choices persist.
        val again = matches()
        assertEquals(2L, again.resolve(track).id)
    }

    @Test fun prepareWarmsAllTracks() = runBlocking {
        val m = matches()
        val playlist = SharedPlaylist(owner = "a".repeat(64), name = "P", tracks = listOf(SharedTrack(title = "Hey Jude", artist = "The Beatles", durationMs = 300_500), SharedTrack(title = "Missing", artist = "Nobody")))
        m.prepare(playlist)
        eventually { m.failed.value.size == 1 }
        m.retry(playlist)
        eventually { m.failed.value.size == 1 }
    }
}
