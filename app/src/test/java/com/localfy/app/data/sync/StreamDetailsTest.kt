package com.localfy.app.data.sync

import com.localfy.app.data.music.OnlineTrack
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamDetailsTest {
    private fun sparse(id: String, release: String = "") = OnlineTrack(id, "Song $id", "Artist", "", release, 180_000, 0, 1, null, true)
    private fun full(id: String, release: String, n: Int) = OnlineTrack(id, "Song $id", "Artist", "Album $release", release, 180_000, n, 1, "https://img.test/$release.jpg", true,
        albumArtist = "Artist", artistNames = listOf("Artist", "Guest"))

    private class Catalogue(val albums: Map<String, List<OnlineTrack>>, val results: List<OnlineTrack> = emptyList()) : StreamDetails.Catalogue {
        val albumCalls = mutableListOf<String>(); var searches = 0; var running = 0; var most = 0; var fail = false
        private suspend fun <T> busy(block: () -> T): T {
            synchronized(this) { running++; most = maxOf(most, running) }
            try { delay(20); if (fail) error("offline"); return block() } finally { synchronized(this) { running-- } }
        }
        override suspend fun album(releaseId: String) = busy { synchronized(this) { albumCalls += releaseId }; albums[releaseId] ?: error("no album") }
        override suspend fun search(query: String) = busy { synchronized(this) { searches++ }; results }
    }

    @Test fun fillsAlbumArtworkAndArtistsOneLookupPerRelease() = runBlocking {
        val releases = (1..10).map { "10$it" }
        val albums = releases.associateWith { r -> (1..3).map { n -> full("$r$n", r, n) } }
        val catalogue = Catalogue(albums)
        val registered = mutableListOf<OnlineTrack>()
        val details = StreamDetails(catalogue, { synchronized(registered) { registered += it } }, clock = { 0L })
        val tracks = releases.flatMap { r -> (1..3).map { n -> sparse("$r$n", r) } }
        val out = details.fill(tracks)
        assertEquals(30, out.size)
        assertEquals(releases.sorted(), catalogue.albumCalls.sorted())
        assertTrue("at most 4 lookups at a time, was ${catalogue.most}", catalogue.most <= 4)
        val one = registered.first { it.id == "1012" }
        assertEquals("Album 101", one.album); assertEquals("https://img.test/101.jpg", one.artwork)
        assertEquals(listOf("Artist", "Guest"), one.artistNames); assertEquals(2, one.track)
        // Remembered for the session: no new lookup.
        details.fill(listOf(sparse("1013", "101")))
        assertEquals(10, catalogue.albumCalls.size)
    }

    @Test fun searchesWithoutAReleaseAndSkipsFullOnes() = runBlocking {
        val catalogue = Catalogue(emptyMap(), results = listOf(full("999", "5", 1), full("42", "7", 4)))
        val registered = mutableListOf<OnlineTrack>()
        val details = StreamDetails(catalogue, { registered += it }, clock = { 0L })
        details.fill(listOf(sparse("42"), full("43", "8", 1)))
        assertEquals(1, catalogue.searches)
        assertEquals(listOf("42"), registered.map { it.id })
        assertEquals("Album 7", registered[0].album)
    }

    @Test fun failedLookupsWaitAnHour() = runBlocking {
        var now = 0L
        val catalogue = Catalogue(mapOf("5" to listOf(full("1", "5", 1))))
        catalogue.fail = true
        val details = StreamDetails(catalogue, {}, clock = { now })
        assertEquals(0, details.fill(listOf(sparse("1", "5"))).size)
        catalogue.fail = false
        now += 30 * 60_000L
        assertEquals(0, details.fill(listOf(sparse("1", "5"))).size)
        assertEquals(0, catalogue.albumCalls.size)
        now += 31 * 60_000L
        assertEquals(1, details.fill(listOf(sparse("1", "5"))).size)
    }
}
