package com.localfy.app

import android.content.ComponentName
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.localfy.app.playback.PlaybackService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * The real queue through the real playback service: songs added with Play next / Add to queue keep
 * their place and their "added by you" mark on the service side (what a car or a restarted app sees),
 * through shuffle on and off, and in the saved queue. Needs at least 8 playable songs on the device.
 */
@RunWith(AndroidJUnit4::class)
class QueueRoundTripTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as LocalfyApp
    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
    private fun waitFor(label: String, block: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!main(block) && System.currentTimeMillis() < end) Thread.sleep(50)
        assertTrue(label, main(block))
    }
    private fun MediaItem.flag(key: String) = mediaMetadata.extras?.getBoolean(key) == true

    @Test fun addedSongsKeepTheirPlaceAndMarkThroughTheServiceShuffleAndSave() {
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, android.Manifest.permission.READ_MEDIA_AUDIO)
        main { app.library.ensureStarted(); app.player.connect() }
        waitFor("library loaded") { app.library.library.value.songs.count { it.playable } >= 8 }
        waitFor("player connected") { app.player.state.value.connected }
        val songs = main { app.library.library.value.songs.filter { it.playable }.distinctBy { it.id }.take(8) }
        val list = songs.take(5)
        val (a, b, c) = songs.drop(5)
        val player = app.player
        try {
            main { player.playSongs(list, 0, shuffle = false, source = "Queue test"); player.setPlaying(false) }
            waitFor("list playing") { player.state.value.queue == list.map { it.id } }
            main { player.addToQueue(listOf(a)); player.playNext(listOf(b)); player.addToQueue(listOf(c)) }
            val expected = listOf(list[0].id, b.id, a.id, c.id) + list.drop(1).map { it.id }
            waitFor("added songs in order") { player.state.value.queue == expected && player.state.value.manualQueueIndices == setOf(1, 2, 3) }

            // A fresh controller sees only what the service holds.
            val future = main { MediaController.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java))).buildAsync() }
            val fresh = future.get(15, TimeUnit.SECONDS)
            try {
                val items = main { (0 until fresh.mediaItemCount).map { fresh.getMediaItemAt(it) } }
                assertEquals(expected.map { it.toString() }, items.map { it.mediaId })
                assertEquals(listOf(false, true, true, true, false, false, false, false), items.map { it.flag("spitify.manual_queue") })
            } finally { main { fresh.release() } }

            // Shuffle: the added songs stay next, in order; off puts the list back around them.
            main { player.toggleShuffle() }
            waitFor("shuffled") { player.state.value.shuffle && player.state.value.queue.size == 8 && player.state.value.queue.subList(1, 4) == listOf(b.id, a.id, c.id) }
            main { player.toggleShuffle() }
            waitFor("unshuffled") { !player.state.value.shuffle && player.state.value.queue == expected }

            // Saved for the next start, with the added songs marked.
            main { player.saveNow() }
            val prefs = app.getSharedPreferences(com.localfy.app.playback.PlayerPrefs.FILE, 0)
            assertEquals(expected.joinToString(","), prefs.getString("queue", null))
            assertEquals("1,2,3", prefs.getString("manual_queue_indices", null))
            assertEquals(0, prefs.getInt("index", -1))

            // Removing by row still finds the song if the index is stale.
            main { player.removeAt(5, a.id) }
            waitFor("removed the added song") { player.state.value.queue == expected - a.id }
        } finally {
            main { player.setPlaying(false); player.clearUpNext() }
        }
    }
}
