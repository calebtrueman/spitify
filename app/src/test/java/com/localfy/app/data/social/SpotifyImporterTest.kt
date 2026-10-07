package com.localfy.app.data.social

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyImporterTest {
    private val me = "a".repeat(64)
    private val friend = "b".repeat(64)

    /** Room and the matcher stand-ins: songs found by title, playlists by id. */
    private class Library(val found: Map<String, Long>) : SpotifyImporter.Host {
        val playlists = linkedMapOf<Long, Pair<String, List<Long>>>()
        val covers = HashMap<Long, String>()
        val links = HashMap<String, Long>()
        val shared = mutableListOf<SharedPlaylist>()
        val sharedWith = HashSet<String>()
        var next = 1L; var resolving = 0; var mostResolving = 0
        override suspend fun resolve(track: SharedTrack): Long? {
            synchronized(this) { resolving++; mostResolving = maxOf(mostResolving, resolving) }
            // Later songs answer sooner: the order must still be Spotify's.
            delay(50L - (track.title.removePrefix("Song ").toIntOrNull() ?: 0) % 50)
            synchronized(this) { resolving-- }
            return found[track.title]
        }
        override suspend fun existing(sourceURL: String) = links[sourceURL]?.takeIf { it in playlists }
        override suspend fun remember(sourceURL: String, playlistId: Long) { links[sourceURL] = playlistId }
        override suspend fun create(name: String) = next++.also { playlists[it] = name to emptyList() }
        override suspend fun rename(playlistId: Long, name: String) { playlists[playlistId] = name to playlists.getValue(playlistId).second }
        override suspend fun setSongs(playlistId: Long, songIds: List<Long>) { playlists[playlistId] = playlists.getValue(playlistId).first to songIds }
        override suspend fun setCover(playlistId: Long, image: String?) { image?.let { covers[playlistId] = it } }
        override fun sharedWithFriends(playlist: SharedPlaylist) = playlist.key in sharedWith
        override suspend fun removeShared(playlist: SharedPlaylist) { shared.remove(playlist) }
    }

    private fun spotify(name: String, titles: List<String>, id: String = "37i9dQZF1DXcBWIGoYBM5M", owner: String = me) = SharedPlaylist(
        id = "spotify-$id", owner = owner, name = name, image = "https://i.scdn.co/image/cover", sourceURL = "https://open.spotify.com/playlist/$id", sourceName = "Spotify",
        tracks = titles.mapIndexed { i, t -> SharedTrack(id = "spotify:$id:$i", title = t, artist = "Artist") },
    )

    @Test fun importMakesALibraryPlaylistInSpotifyOrder() = runBlocking {
        val titles = (1..20).map { "Song $it" }
        val library = Library(titles.withIndex().filter { it.index % 5 != 0 }.associate { it.value to (100L + it.index) })
        val progress = mutableListOf<Pair<Int, Int>>()
        val result = SpotifyImporter(library).import(spotify("Road trip", titles)) { done, total -> synchronized(progress) { progress += done to total } }
        val (name, songs) = library.playlists.getValue(result.playlistId)
        assertEquals("Road trip", name)
        assertEquals(titles.indices.filter { it % 5 != 0 }.map { 100L + it }, songs)
        assertEquals(16, result.added); assertEquals(4, result.missing); assertEquals(20, result.total)
        assertEquals("https://i.scdn.co/image/cover", library.covers[result.playlistId])
        assertTrue("at most 4 matches at a time", library.mostResolving <= 4)
        assertEquals(0 to 20, progress.first()); assertEquals(20 to 20, progress.maxBy { it.first })
    }

    @Test fun reimportingTheSameLinkUpdatesThePlaylist() = runBlocking {
        val library = Library(mapOf("One" to 1L, "Two" to 2L, "Three" to 3L))
        val importer = SpotifyImporter(library)
        val first = importer.import(spotify("Mix", listOf("One", "Two")))
        val second = importer.import(spotify("Mix (new)", listOf("Three", "One", "Missing")))
        assertEquals(first.playlistId, second.playlistId)
        assertEquals(1, library.playlists.size)
        assertEquals("Mix (new)" to listOf(3L, 1L), library.playlists.getValue(first.playlistId))
        assertEquals(1, second.missing)
        // Deleted since: a new one is made.
        library.playlists.clear()
        val third = importer.import(spotify("Mix", listOf("One")))
        assertEquals(listOf(1L), library.playlists.getValue(third.playlistId).second)
    }

    @Test fun ownPrivateSpotifySharedPlaylistsAreMigrated() = runBlocking {
        val library = Library(mapOf("One" to 1L, "Two" to 2L))
        val mine = spotify("Mine", listOf("Two", "One", "Gone"), id = "1111111111111111111111")
        val public = spotify("Public", listOf("One"), id = "2222222222222222222222").copy(isPublic = true)
        val edited = spotify("Edited", listOf("One"), id = "3333333333333333333333").copy(editors = listOf(friend))
        val theirs = spotify("Theirs", listOf("One"), id = "4444444444444444444444", owner = friend)
        val sent = spotify("Sent", listOf("One"), id = "5555555555555555555555").also { library.sharedWith += it.key }
        val ownMix = SharedPlaylist(owner = me, name = "My own", tracks = listOf(SharedTrack(title = "One", artist = "Artist")))
        library.shared += listOf(mine, public, edited, theirs, sent, ownMix)
        val results = SpotifyImporter(library).migrate(library.shared.toList(), me)
        assertEquals(1, results.size)
        assertEquals("Mine" to listOf(2L, 1L), library.playlists.getValue(results[0].playlistId))
        assertEquals("https://i.scdn.co/image/cover", library.covers[results[0].playlistId])
        assertEquals(results[0].playlistId, library.links[mine.sourceURL])
        assertFalse(mine in library.shared)
        assertEquals(listOf(public, edited, theirs, sent, ownMix), library.shared)
    }

    @Test fun spotifyLinks() {
        assertTrue(SpotifyImporter.spotifyURL("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"))
        assertTrue(SpotifyImporter.spotifyURL("https://spotify.link/abc"))
        assertFalse(SpotifyImporter.spotifyURL("https://open.spotify.com.example.test/playlist/x"))
        assertFalse(SpotifyImporter.spotifyURL(null))
    }
}
