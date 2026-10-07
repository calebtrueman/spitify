package com.localfy.app.data.sync

import com.localfy.app.data.music.MusicStreams
import com.localfy.app.data.music.OnlineTrack
import com.localfy.app.data.social.eventually
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Synced streams that arrived with only a catalogue id get their album, cover and credits. */
class StreamDetailsTest {
    private val dir = Files.createTempDirectory("stream-details").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun tearDown() { scope.cancel(); dir.deleteRecursively() }

    /** What a synced song carries: its catalogue id, title, artist and release id. */
    private fun sparse(id: String, release: String) = OnlineTrack(id, "Song $id", "Band, Guest", "", release, 200_000, 0, 1, null, true)
    private fun full(id: String, release: String, n: Int) = OnlineTrack(id, "Song $id", "Band", "Album $release", release, 200_000, n, 1,
        "https://img.example/$release.jpg", true, albumArtist = "Band", artistNames = listOf("Band", "Guest"))

    private val releases = (1..8).associate { r -> "${700 + r}" to (1..3).map { n -> full("${r * 10 + n}", "${700 + r}", n) } }
    private val albumCalls = ConcurrentHashMap<String, AtomicInteger>()
    private val searches = AtomicInteger()
    private val running = AtomicInteger(); private val most = AtomicInteger()

    private suspend fun album(id: String): List<OnlineTrack> {
        albumCalls.getOrPut(id) { AtomicInteger() }.incrementAndGet()
        val now = running.incrementAndGet(); most.accumulateAndGet(now, ::maxOf)
        try { delay(60); return releases[id] ?: error("This item is no longer available.") } finally { running.decrementAndGet() }
    }

    @Test fun sparseStreamsGetAlbumCoverAndCreditsWithOneLookupPerAlbum() = runBlocking {
        val streams = MusicStreams(dir, probe = { true })
        val tracks = releases.values.flatten().map { sparse(it.id, it.releaseId) }
        streams.save(tracks)
        val details = StreamDetails(scope, register = { _, t -> streams.register(t) }, album = ::album, search = { searches.incrementAndGet(); emptyList() })
        tracks.forEach { details.enrich(streams.track(it.id)) }
        tracks.forEach { details.enrich(streams.track(it.id)) } // asked twice: still one lookup

        eventually { tracks.all { streams.track(it.id)!!.artwork != null } }
        val one = streams.track("12")!!
        assertEquals("Album 701", one.album)
        assertEquals("https://img.example/701.jpg", one.artwork)
        assertEquals(listOf("Band", "Guest"), one.artistNames)
        assertEquals(2, one.track)
        assertEquals(releases.keys, albumCalls.keys)
        assertTrue("one lookup per album: $albumCalls", albumCalls.values.all { it.get() == 1 })
        assertTrue("at most four at a time (was ${most.get()})", most.get() in 2..4)
        assertEquals(0, searches.get())
        // The library's saved songs show the new details.
        eventually { streams.saved.value.all { it.album.startsWith("Album") && it.artUrl != null } }
        assertEquals("Band", streams.saved.value.first { it.title == "Song 12" }.albumArtist)

        // A sparse copy registered again (a shared playlist naming the song) doesn't undo them.
        streams.register(sparse("12", "701"))
        assertEquals(one, streams.track("12"))
    }

    @Test fun searchWhenThereIsNoAlbumAndFailuresWaitAnHour() = runBlocking {
        val streams = MusicStreams(dir, probe = { true })
        var clock = 1_000_000L
        val found = full("99", "800", 4)
        var catalogue = emptyList<OnlineTrack>()
        val details = StreamDetails(scope, register = { _, t -> streams.register(t) }, album = ::album,
            search = { searches.incrementAndGet(); catalogue }, now = { clock })
        // No release id: found by searching, matched by id.
        streams.register(sparse("99", ""))
        catalogue = listOf(full("98", "800", 3), found)
        details.enrich(streams.track("99"))
        eventually { streams.track("99")!!.album == "Album 800" }
        assertEquals(1, searches.get())

        // Not in the catalogue: tried once, then not again for an hour.
        streams.register(sparse("55", "999"))
        catalogue = emptyList()
        details.enrich(streams.track("55"))
        eventually { searches.get() == 2 }
        delay(200)
        details.enrich(streams.track("55"))
        clock += 30 * 60_000
        details.enrich(streams.track("55"))
        delay(300)
        assertEquals(2, searches.get())
        assertEquals(1, albumCalls["999"]?.get())
        clock += 31 * 60_000
        catalogue = listOf(full("55", "999", 1))
        details.enrich(streams.track("55"))
        eventually { streams.track("55")!!.artwork != null }
        // The failed album lookup wasn't kept, so it was asked again.
        assertEquals(2, albumCalls["999"]?.get())

        // Streams that already have an album and a cover aren't looked up.
        streams.register(full("77", "801", 1).copy(artistNames = null, track = 0))
        details.enrich(streams.track("77"))
        delay(200)
        assertNull(albumCalls["801"])
    }
}
