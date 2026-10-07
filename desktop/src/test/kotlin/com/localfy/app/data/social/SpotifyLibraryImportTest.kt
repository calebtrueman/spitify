package com.localfy.app.data.social

import com.localfy.app.data.DataFile
import com.localfy.app.data.LibraryRepository
import com.localfy.app.data.Song
import com.localfy.app.data.TestAudio
import com.localfy.app.data.art.OnlineArtRepository
import com.localfy.app.data.meta.MetadataRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** "Add from Spotify" makes a normal library playlist; older shared-playlist imports are converted once. */
class SpotifyLibraryImportTest {
    private val root = TestAudio.tempDir("spotify-import")
    private val data = File(root, "data")
    private val cache = File(root, "cache")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val me = "a".repeat(64)
    private val library = LibraryRepository(scope, MetadataRepository(scope, OnlineArtRepository(cache, data).apply { setEnabled(false) }, data, cache),
        dataDir = data, cacheDir = cache, defaultFolders = listOf(File(root, "Music").apply { mkdirs() }), watchFolders = false)

    @After fun tearDown() { library.stop(); DataFile.flushAll(); scope.cancel(); root.deleteRecursively() }

    private fun song(n: Int, title: String) = Song(-1000L - n, title, "Band", "Album", 1, "Band", 200_000, 1, 1, 2020, null, "", 0, 0, null, sourceUri = "spitify://music/$n")

    /** The catalogue: every title except those starting "Missing"; looked up slowly, in random order. */
    private val running = AtomicInteger(); private val most = AtomicInteger(); private val lookups = AtomicInteger()
    private suspend fun resolve(track: SharedTrack): Song {
        lookups.incrementAndGet()
        val now = running.incrementAndGet(); most.accumulateAndGet(now, ::maxOf)
        try {
            delay((5L..40L).random())
            check(!track.title.startsWith("Missing")) { "No matching copy of “${track.title}” was found." }
            return song(track.title.filter(Char::isDigit).toInt(), track.title)
        } finally { running.decrementAndGet() }
    }

    private fun cover(): File = File.createTempFile("cover", ".png", root).apply { writeBytes(TestAudio.cover(100)) }

    private fun importer(file: File = File(data, "spotify_imports.json")) =
        SpotifyLibraryImport(scope, library, ::resolve, downloadCover = { cover() }, file = file)

    private fun spotify(id: String, name: String, titles: List<String>) = SharedPlaylist(
        id = "spotify-$id", owner = me, name = name, image = "https://i.scdn.co/image/$id", sourceURL = "https://open.spotify.com/playlist/$id",
        sourceName = "Spotify", tracks = titles.map { SharedTrack(title = it, artist = "Band", durationMs = 200_000) },
    )

    private fun songsOf(id: Long) = library.playlistDb.value.entries.filter { it.playlistId == id }.sortedBy { it.position }.map { it.songId }

    @Test fun importsIntoALibraryPlaylistInSpotifyOrderAndReimportUpdatesIt() = runBlocking {
        val import = importer()
        val titles = (1..20).map { if (it % 7 == 0) "Missing $it" else "Song $it" }
        val playlist = spotify("abc", "Road Trip", titles)

        val result = import.import(playlist)
        // Spotify's order, with the songs that couldn't be found left out and counted.
        assertEquals(titles.filterNot { it.startsWith("Missing") }.map { -1000L - it.filter(Char::isDigit).toInt() }, songsOf(result.playlistId))
        assertEquals(listOf("Missing 7", "Missing 14"), result.missing.map { it.title })
        assertEquals(18, result.added)
        assertFalse(result.updated)
        assertTrue("at most four lookups at a time (was ${most.get()})", most.get() in 2..4)
        // A normal playlist with Spotify's name and cover; nothing in the shared library.
        assertEquals("Road Trip", library.playlistDb.value.playlists.single().name)
        assertTrue(library.playlistCover(result.playlistId).isFile)
        assertEquals(result.playlistId, import.playlistFor(playlist))
        val done = import.progress.value.getValue(playlist.sourceURL!!)
        assertEquals(20, done.matched); assertEquals(result, done.result)

        // The same Spotify link again (it changed on Spotify): the same playlist is updated.
        val changed = spotify("abc", "Road Trip 2026", listOf("Song 3", "Song 1", "Missing 99", "Song 30"))
        val again = import.import(changed)
        assertEquals(result.playlistId, again.playlistId)
        assertTrue(again.updated)
        assertEquals(listOf(-1003L, -1001L, -1030L), songsOf(again.playlistId))
        assertEquals("Road Trip 2026", library.playlistDb.value.playlists.single().name)

        // Remembered across restarts.
        import.flush()
        assertEquals(result.playlistId, importer().playlistFor(changed))
        // Another Spotify playlist is a new one; a deleted import is made again.
        val other = import.import(spotify("xyz", "Other", listOf("Song 2")))
        assertTrue(other.playlistId != result.playlistId)
        library.deletePlaylist(other.playlistId).join()
        assertNull(import.playlistFor(spotify("xyz", "Other", emptyList())))
        assertFalse(import.import(spotify("xyz", "Other", listOf("Song 2"))).updated)
        assertEquals(setOf("Road Trip 2026", "Other"), library.playlistDb.value.playlists.map { it.name }.toSet())
    }

    @Test fun startReportsProgress() = runBlocking {
        val import = importer()
        val playlist = spotify("p", "Progress", (1..12).map { "Song $it" })
        import.start(playlist)
        eventually { import.progress.value[playlist.sourceURL]?.result != null }
        val p = import.progress.value.getValue(playlist.sourceURL!!)
        assertEquals(12, p.total); assertEquals(12, p.matched); assertFalse(p.running)
        assertEquals(12, songsOf(p.result!!.playlistId).size)
    }

    @Test fun migratesOwnSpotifySharedPlaylistsOnce() = runBlocking {
        val import = importer()
        val friend = "b".repeat(64)
        val owned = spotify("old", "Old Import", listOf("Song 5", "Missing 1", "Song 4"))
        val legacy = SharedPlaylist(id = "spotify-legacy", owner = me, name = "No Link", tracks = listOf(SharedTrack(title = "Song 9", artist = "Band")))
        val withEditor = spotify("ed", "Shared With Editor", listOf("Song 1")).copy(editors = listOf(friend))
        val public = spotify("pub", "Public", listOf("Song 1")).copy(isPublic = true)
        val sentToFriend = spotify("sent", "Sent", listOf("Song 1"))
        val mine = SharedPlaylist(owner = me, name = "Made Here", tracks = listOf(SharedTrack(title = "Song 1", artist = "Band")))
        val removed = mutableListOf<String>()

        val count = import.migrate(listOf(owned, legacy, withEditor, public, sentToFriend, mine), shared = { it == sentToFriend }, remove = { removed += it.name })
        assertEquals(2, count)
        assertEquals(listOf("Old Import", "No Link"), removed)
        val playlists = library.playlistDb.value.playlists.associateBy { it.name }
        assertEquals(setOf("Old Import", "No Link"), playlists.keys)
        assertEquals(listOf(-1005L, -1004L), songsOf(playlists.getValue("Old Import").id))
        assertEquals(listOf(-1009L), songsOf(playlists.getValue("No Link").id))
        assertTrue(library.playlistCover(playlists.getValue("Old Import").id).isFile)
        assertTrue(import.migrated)

        // Once only, even after a restart; a later import of the same link updates the migrated playlist.
        import.flush()
        val restarted = importer()
        assertTrue(restarted.migrated)
        assertEquals(0, restarted.migrate(listOf(owned), shared = { false }, remove = { removed += it.name }))
        assertEquals(2, removed.size)
        assertTrue(restarted.import(owned).updated)
        assertEquals(2, library.playlistDb.value.playlists.size)
    }
}
