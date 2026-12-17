package com.localfy.app

import android.content.ComponentName
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Bundle
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.localfy.app.playback.PlaybackService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Drives PlaybackService the way Android Auto really does: the platform MediaBrowser for the tree
 * and a platform MediaController's transport controls (playFromMediaId / playFromSearch / custom
 * actions), the legacy path Media3 serves to the car. Logs under "AutoLegacy".
 */
@RunWith(AndroidJUnit4::class)
class AndroidAutoLegacyTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as LocalfyApp

    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun waitFor(label: String, timeoutMs: Long = 10_000, block: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!main(block) && System.currentTimeMillis() < end) Thread.sleep(100)
        assertTrue(label, main(block))
    }

    private fun connect(): MediaBrowser {
        val connected = CountDownLatch(1)
        var failed = false
        lateinit var browser: MediaBrowser
        main {
            browser = MediaBrowser(app, ComponentName(app, PlaybackService::class.java), object : MediaBrowser.ConnectionCallback() {
                override fun onConnected() { connected.countDown() }
                override fun onConnectionFailed() { failed = true; connected.countDown() }
            }, Bundle().apply { putInt("androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_LIMIT", 4) })
            browser.connect()
        }
        assertTrue(connected.await(20, TimeUnit.SECONDS))
        assertFalse("connection accepted", failed)
        return browser
    }

    private fun MediaBrowser.kids(parentId: String): List<MediaBrowser.MediaItem> {
        val loaded = CountDownLatch(1)
        var items: List<MediaBrowser.MediaItem>? = null
        val callback = object : MediaBrowser.SubscriptionCallback() {
            override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowser.MediaItem>) { items = children.toList(); loaded.countDown() }
            override fun onError(parentId: String) { loaded.countDown() }
        }
        main { subscribe(parentId, callback) }
        assertTrue("children of $parentId loaded", loaded.await(30, TimeUnit.SECONDS))
        main { unsubscribe(parentId, callback) }
        assertNotNull("children of $parentId", items)
        return items!!
    }

    @Test fun carBrowsesPlaysQueuesAndSearchesLikeAndroidAuto(): Unit = runBlocking {
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, android.Manifest.permission.READ_MEDIA_AUDIO)
        app.library.refresh()
        waitFor("library scanned", 30_000) { !app.library.library.value.isEmpty }
        val browser = connect()
        val controller = main { MediaController(app, browser.sessionToken) }
        val errors = java.util.Collections.synchronizedList(mutableListOf<String>())
        main { controller.registerCallback(object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) { state?.errorMessage?.let { errors += it.toString() } }
        }) }
        try {
            val tabs = browser.kids(browser.root)
            assertEquals(listOf("For you", "Library", "Podcasts", "Books"), tabs.map { it.description.title.toString() })
            assertTrue(tabs.all { it.isBrowsable })

            val home = browser.kids("tab:home")
            Log.i("AutoLegacy", "For you: " + home.joinToString { it.description.title.toString() })
            assertEquals("Shuffle all", home.first().description.title.toString())

            // Albums → an album → tap the 3rd track: the whole album queues from there.
            main { app.player.state.value.shuffle }.let { if (it) main { app.player.toggleShuffle() } }
            val albums = browser.kids("lib:albums")
            Log.i("AutoLegacy", "${albums.size} albums")
            val album = albums.first { browser.kids(it.mediaId!!).size >= 4 }
            val tracks = browser.kids(album.mediaId!!)
            assertTrue(tracks.all { it.isPlayable && it.description.iconUri != null })
            main { controller.transportControls.playFromMediaId(tracks[2].mediaId, null) }
            waitFor("album queued from the tapped song") {
                controller.queue?.size == tracks.size && controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == tracks[2].description.title.toString()
            }
            val queue = controller.queue!!
            assertEquals("car highlights the playing queue item", queue[2].queueId, controller.playbackState!!.activeQueueItemId)
            assertTrue("queue items have art", queue.all { it.description.iconUri != null })
            assertEquals("car shows where the queue plays from", album.description.title.toString(), controller.queueTitle?.toString())
            waitFor("phone queue follows the car") { app.player.state.value.queue.size == tracks.size && app.player.state.value.currentIndex == 2 }
            assertEquals(album.description.title.toString(), app.player.state.value.source)
            Log.i("AutoLegacy", "album tap OK: ${queue.size} queued, playing ${controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)}")

            // Shuffle button in the car (custom action) shuffles the real queue, current song stays.
            val shuffle = controller.playbackState!!.customActions.firstOrNull { it.action == "spitify.shuffle" }
            assertNotNull("car shows a shuffle button", shuffle)
            main { controller.transportControls.sendCustomAction(shuffle!!, null) }
            waitFor("shuffle on") { app.player.state.value.shuffle }
            waitFor("still playing the tapped song first") { controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == tracks[2].description.title.toString() }

            // With shuffle on, tapping a song plays it first and shuffles the rest of the album.
            main { controller.transportControls.playFromMediaId(tracks[0].mediaId, null) }
            waitFor("tapped song first with shuffle") { app.player.state.value.currentIndex == 0 && controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == tracks[0].description.title.toString() && controller.queue?.size == tracks.size }
            main { controller.transportControls.sendCustomAction(shuffle!!, null) }
            waitFor("shuffle off") { !app.player.state.value.shuffle }

            // A playlist with the same song twice: tapping the 2nd copy starts there.
            // Songs that surely play here (a file the emulator can't decode would be skipped).
            val songs = app.library.library.value.albumById[album.mediaId!!.substringAfter(':').toLong()]!!.songs.take(3)
            val playlistId = app.library.createPlaylist("Car dupes ${System.currentTimeMillis()}", listOf(songs[0].id, songs[1].id, songs[0].id, songs[2].id))
            try {
                waitFor("playlist visible") { app.library.playlists.value.any { it.id == playlistId && it.songs.size == 4 } }
                val rows = browser.kids("playlist:$playlistId")
                assertEquals(4, rows.size)
                assertEquals("each row has its own id", 4, rows.map { it.mediaId }.distinct().size)
                main { controller.transportControls.playFromMediaId(rows[2].mediaId, null) }
                try { waitFor("second copy playing") { app.player.state.value.currentIndex == 2 && app.player.state.value.queue.take(4) == listOf(songs[0].id, songs[1].id, songs[0].id, songs[2].id) } }
                finally { Log.i("AutoLegacy", "dupes: index ${app.player.state.value.currentIndex} of ${app.player.state.value.queue}") }
            } finally { app.library.deletePlaylist(playlistId) }

            // Shuffle all.
            main { controller.transportControls.playFromMediaId("action:shuffle_all", null) }
            val carSongs = app.library.library.value.songs.count { it.playable && !it.isStream }
            try { waitFor("shuffle all queues the library") { (controller.queue?.size ?: 0) >= carSongs && app.player.state.value.queue.size >= carSongs } }
            finally { Log.i("AutoLegacy", "shuffle all: car queue ${controller.queue?.size}, phone queue ${app.player.state.value.queue.size}, library $carSongs of ${app.library.library.value.songs.size}") }
            assertTrue(app.player.state.value.shuffle)
            main { app.player.toggleShuffle() }

            // Voice: "play <artist> on Spitify", an empty "play music", and a request with no match.
            val artist = app.library.library.value.songs.first { it.artist.isNotBlank() && !it.artist.startsWith("<") }.artist
            main { controller.transportControls.playFromSearch(artist, Bundle()) }
            waitFor("voice plays the artist") { controller.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST) == artist }
            main { controller.transportControls.playFromSearch("", Bundle()) }
            waitFor("empty voice request plays something") { controller.playbackState?.state == PlaybackState.STATE_PLAYING || controller.playbackState?.state == PlaybackState.STATE_BUFFERING }
            main { controller.transportControls.playFromSearch("zzqx no such thing", Bundle()) }
            waitFor("no-match is explained to the car") { errors.any { "zzqx" in it } }
            Log.i("AutoLegacy", "car error: ${errors.last()}")

            // Search results (the platform browser has no search call; Auto gets these rows from
            // onSearch): tapping one plays it, with the other matches queued.
            val word = album.description.title.toString()
            val found = com.localfy.app.playback.AutoLibrary(app).search(word)
            assertTrue("search finds the album's songs", found.size >= tracks.size)
            main { controller.transportControls.playFromMediaId(com.localfy.app.playback.AutoLibrary.playableId("search:$word", found[1].id), null) }
            waitFor("search result plays") { controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == found[1].title && controller.queue?.size == found.size }

            Log.i("AutoLegacy", "all car checks passed")
        } finally {
            main { controller.transportControls.pause(); browser.disconnect() }
        }
    }
}
