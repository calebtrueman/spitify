package com.localfy.app.playback

import com.localfy.app.data.Song
import com.localfy.app.data.db.PlayEventEntity
import com.localfy.app.data.podcast.resumeKey
import com.localfy.app.desktop.JsonStore
import com.localfy.app.desktop.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class PlayerConnectionTest {
    init { TestEnv.ensure() }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val engine = FakeEngine()
    private val library = (1L..20L).map { song(it) }
    private val songs = library.associateBy { it.id }.toMutableMap()
    private var radioResult: List<Song> = emptyList()
    private var hidden: Set<Long> = emptySet()
    private val plays = mutableListOf<Long>()
    private val skips = mutableListOf<Long>()
    private val listens = mutableListOf<PlayEventEntity>()
    private val resumeRequests = mutableListOf<String>()
    private val messages = mutableListOf<String>()

    private val player = PlayerConnection(
        resolve = { songs[it] },
        recordPlay = { plays += it },
        recordSkip = { skips += it },
        recordListen = { listens += it },
        radio = { radioResult },
        librarySongs = { library },
        resumePosition = { key -> resumeRequests += key; 42_000L },
        saveProgress = { _, _, _ -> },
        setPlayed = { _, _, _ -> },
        scope = scope,
        hiddenSongs = { hidden },
        engine = engine,
        prefs = Prefs("player-test-${UUID.randomUUID()}"),
        computeDispatcher = Dispatchers.Unconfined,
    )

    init {
        scope.launch { player.messages.collect { messages += it } }
        // The radio continuation is exercised on its own; keep the other queues predictable.
        player.setAutoplay(false)
    }

    @After fun tearDown() { scope.cancel() }

    private val st get() = player.state.value
    private fun play(list: List<Song>, start: Int = 0, shuffle: Boolean? = false) {
        player.playSongs(list, start, shuffle = shuffle)
        engine.ready()
    }

    @Test fun playSongsLoadsTheStartSongAndQueuesTheNext() {
        play(library.take(5), start = 2)
        assertEquals(listOf(1L, 2, 3, 4, 5), st.queue)
        assertEquals(2, st.currentIndex)
        assertEquals(3L, engine.current?.songId)
        assertEquals(4L, engine.next?.songId)
        assertTrue(st.isPlaying)
    }

    @Test fun autoTransitionAdvancesTheQueue() {
        play(library.take(3))
        engine.finishTrack()
        assertEquals(1, st.currentIndex)
        assertEquals(3L, engine.next?.songId)
        engine.finishTrack()
        assertEquals(2, st.currentIndex)
        assertNull(engine.next)
        engine.finishTrack()
        assertEquals(PlaybackState.ENDED, st.playbackState)
    }

    @Test fun previousRestartsAfterThreeSeconds() {
        play(library.take(3), start = 1)
        engine.positionMs = 5_000
        player.previous()
        assertEquals(listOf(0L), engine.seeks)
        assertEquals(1, st.currentIndex)
        engine.positionMs = 1_000
        player.previous()
        assertEquals(0, st.currentIndex)
        assertEquals(1L, engine.current?.songId)
        // Nothing before the first song: restart it.
        engine.positionMs = 500
        player.previous()
        assertEquals(0, st.currentIndex)
        assertEquals(listOf(0L, 0L), engine.seeks)
    }

    @Test fun nextSkipsAndRecordsAnEarlySkip() {
        play(library.take(3))
        engine.positionMs = 10_000
        player.next()
        assertEquals(1, st.currentIndex)
        assertEquals(listOf(1L), skips)
    }

    @Test fun repeatCyclesOffAllOne() {
        play(library.take(2))
        player.cycleRepeat()
        assertEquals(RepeatMode.ALL, st.repeatMode)
        player.cycleRepeat()
        assertEquals(RepeatMode.ONE, st.repeatMode)
        // Repeat one: the engine is told to play the same slot again.
        assertEquals(engine.current?.uid, engine.next?.uid)
        engine.finishTrack()
        assertEquals(0, st.currentIndex)
        player.cycleRepeat()
        assertEquals(RepeatMode.OFF, st.repeatMode)
    }

    @Test fun repeatAllWrapsToTheStart() {
        play(library.take(2), start = 1)
        player.cycleRepeat() // ALL
        assertEquals(1L, engine.next?.songId)
        engine.finishTrack()
        assertEquals(0, st.currentIndex)
    }

    @Test fun shuffleKeepsCurrentAndUnshuffleRestoresOrder() {
        play(library.take(10), start = 3)
        player.toggleShuffle()
        assertTrue(st.shuffle)
        assertEquals(0, st.currentIndex)
        assertEquals(4L, st.queue[0])
        assertEquals(library.take(10).map { it.id }.toSet(), st.queue.toSet())
        assertEquals(1, engine.loads.size) // the playing song is untouched
        player.toggleShuffle()
        assertFalse(st.shuffle)
        assertEquals(library.take(10).map { it.id }, st.queue)
        assertEquals(3, st.currentIndex)
    }

    @Test fun addToQueueGoesAfterOtherQueuedSongs() {
        play(library.take(4))
        assertTrue(player.addToQueue(listOf(songs[10]!!)))
        assertTrue(player.addToQueue(listOf(songs[11]!!)))
        assertEquals(listOf(1L, 10, 11, 2, 3, 4), st.queue)
        assertEquals(setOf(1, 2), st.manualQueueIndices)
        player.playNext(listOf(songs[12]!!))
        assertEquals(listOf(1L, 12, 10, 11, 2, 3, 4), st.queue)
        assertTrue(messages.any { it == "Added 1 song to queue" })
    }

    @Test fun autoplayContinuesWithRadioPicks() {
        player.setAutoplay(true)
        hidden = setOf(7L)
        radioResult = listOf(songs[6]!!, songs[7]!!, songs[8]!!, songs[9]!!)
        play(library.take(2))
        engine.finishTrack() // now on the last song: refill
        val auto = st.autoplayQueueIndices.sorted()
        assertEquals((2..6).toList(), auto)
        val added = auto.map { st.queue[it] }
        assertEquals(listOf(6L, 8, 9), added.take(3)) // radio order first, hidden song left out
        assertFalse(7L in added)
        assertFalse(2L in added)
        // Turning autoplay off removes the continuation.
        player.setAutoplay(false)
        assertEquals(listOf(1L, 2L), st.queue)
    }

    @Test fun errorsSkipToTheNextSongWithAMessage() {
        val bad = song(30, fileName = "broken.xyz")
        songs[30] = bad
        play(listOf(bad, songs[2]!!))
        engine.fail(EngineError.Kind.UNSUPPORTED)
        assertEquals(1, st.currentIndex)
        assertEquals(2L, engine.current?.songId)
        assertEquals("Can't play “T30” (XYZ isn't supported) — skipping", messages.last())
        engine.fail(EngineError.Kind.NETWORK)
        assertEquals("Couldn't reach “T2”. Check your connection.", messages.last())
    }

    @Test fun crossfadeSkipsConsecutiveAlbumTracksAndSpokenWord() {
        val a1 = song(40, album = "LP", track = 1); val a2 = song(41, album = "LP", track = 2); val other = song(42)
        listOf(a1, a2, other).forEach { songs[it.id] = it }
        player.setAutoplay(false)
        player.setCrossfade(6_000)
        play(listOf(a1, a2, other))
        assertEquals(0, engine.nextCrossfadeMs)
        player.setCrossfadeKeepAlbums(false)
        assertEquals(6_000, engine.nextCrossfadeMs)
        player.setCrossfadeKeepAlbums(true)
        engine.finishTrack()
        assertEquals(6_000, engine.nextCrossfadeMs) // a2 -> other: different albums
        val ep = song(43, podcast = true, episodeId = 9)
        songs[43] = ep
        player.addToQueue(listOf(ep))
        assertEquals(0, engine.nextCrossfadeMs) // spoken word never crossfades
    }

    @Test fun sleepAtEndOfTrackStopsAfterTheCurrentSong() {
        play(library.take(3))
        player.sleepAtEndOfTrack()
        assertNull(engine.next)
        engine.finishTrack()
        assertEquals(1, st.currentIndex)
        assertFalse(engine.playWhenReady)
        assertNull(player.sleepTimer.value)
        assertEquals(2L, engine.current?.songId)
    }

    @Test fun episodesResumeByEpisodeKey() {
        val ep = song(-9, podcast = true, episodeId = 9, sourceUri = "https://feed.example/ep9.mp3")
        assertEquals("ep:9", ep.resumeKey)
        assertEquals("12", song(12).resumeKey)
        songs[-9] = ep
        player.playEpisode(ep)
        assertEquals(listOf("ep:9"), resumeRequests)
        assertEquals(42_000L, engine.currentStartMs)
        assertTrue(engine.current!!.isRemote)
        assertTrue(engine.current!!.spoken)
    }

    @Test fun clearUpNextAndRemoveAndMove() {
        play(library.take(5), start = 1)
        player.move(4, 0)
        assertEquals(listOf(5L, 1, 2, 3, 4), st.queue)
        assertEquals(2, st.currentIndex)
        player.removeAt(0)
        assertEquals(1, st.currentIndex)
        player.removeAt(1) // the playing song: the next one takes over
        assertEquals(listOf(1L, 3, 4), st.queue)
        assertEquals(3L, engine.current?.songId)
        player.clearUpNext()
        assertEquals(listOf(1L, 3), st.queue)
        assertNull(engine.next)
    }

    @Test fun filesPlayFromTheirOwnPath() {
        val s = song(50, sourceUri = "file:/music/50.flac")
        songs[50] = s
        play(listOf(s))
        val url = kotlinx.coroutines.runBlocking { engine.current!!.url() }
        assertEquals("file:/music/50.flac", url)
        assertFalse(engine.current!!.isRemote)
        assertEquals(50L, player.playingSongId())
    }

    // ---- Queue scenarios

    /** A second player on [prefsName] (a restart): nothing is touched before [PlayerConnection.connect]. */
    private fun restarted(prefsName: String, eng: FakeEngine) = PlayerConnection(
        resolve = { songs[it] }, recordPlay = {}, recordSkip = {}, recordListen = {}, radio = { emptyList() },
        librarySongs = { library }, resumePosition = { 0L }, saveProgress = { _, _, _ -> }, setPlayed = { _, _, _ -> },
        scope = scope, engine = eng, prefs = Prefs(prefsName), computeDispatcher = Dispatchers.Unconfined,
    )

    /** Plays [list] from [start] on a player saving to [prefsName], adds song 10 to the queue and stops at 61 s. */
    private fun savedSession(prefsName: String, list: List<Song> = library.take(5), start: Int = 2): PlayerConnection {
        val eng = FakeEngine()
        val first = restarted(prefsName, eng)
        first.setAutoplay(false)
        first.playSongs(list, start, shuffle = false); eng.ready()
        first.addToQueue(listOf(songs[10]!!))
        eng.positionMs = 61_000
        first.saveNow()
        JsonStore.flushAll()
        return first
    }

    @Test fun playNextTwicePutsTheLatestFirstAndAddToQueueKeepsOrder() {
        play(library.take(4))
        player.playNext(listOf(songs[10]!!))
        player.playNext(listOf(songs[11]!!))
        assertEquals(listOf(1L, 11, 10, 2, 3, 4), st.queue)
        // Add to queue goes after everything you queued, before the rest of the album, in the order added.
        player.addToQueue(listOf(songs[12]!!)); player.addToQueue(listOf(songs[13]!!, songs[14]!!))
        assertEquals(listOf(1L, 11, 10, 12, 13, 14, 2, 3, 4), st.queue)
        assertEquals((1..5).toSet(), st.manualQueueIndices)
        assertEquals(11L, engine.next?.songId)
        // Playing through them: the queued songs come first, then the album carries on.
        repeat(6) { engine.finishTrack() }
        assertEquals(2L, engine.current?.songId)
        // Once on a queued song, new additions still go right after the current one.
        player.addToQueue(listOf(songs[15]!!))
        assertEquals(15L, st.queue[st.currentIndex + 1])
    }

    @Test fun addingWhileShuffledStaysNextAndSurvivesUnshuffle() {
        play(library.take(6))
        player.toggleShuffle()
        player.addToQueue(listOf(songs[10]!!))
        player.playNext(listOf(songs[11]!!))
        assertEquals(listOf(1L, 11, 10), st.queue.take(3))
        assertEquals(setOf(1, 2), st.manualQueueIndices)
        player.toggleShuffle()
        assertEquals(listOf(1L, 11, 10, 2, 3, 4, 5, 6), st.queue)
        assertEquals(0, st.currentIndex)
        assertEquals(setOf(1, 2), st.manualQueueIndices)
    }

    @Test fun movingAcrossTheCurrentSongKeepsItPlaying() {
        play(library.take(5), start = 2)
        player.move(0, 4)
        assertEquals(listOf(2L, 3, 4, 5, 1), st.queue)
        assertEquals(1, st.currentIndex)
        assertEquals(3L, st.currentId)
        player.move(4, 0)
        assertEquals(listOf(1L, 2, 3, 4, 5), st.queue)
        assertEquals(3L, st.currentId)
        assertEquals(4L, engine.next?.songId)
        assertEquals(1, engine.loads.size)
    }

    @Test fun rowsActOnlyOnTheSongTheyShowed() {
        play(library.take(5))
        // The queue changed under a stale row: nothing happens rather than acting on another song.
        player.skipTo(3, songId = 99)
        player.removeAt(3, songId = 99)
        assertEquals(0, st.currentIndex)
        assertEquals(5, st.queue.size)
        player.removeAt(3, songId = 4)
        assertEquals(listOf(1L, 2, 3, 5), st.queue)
        player.skipTo(3, songId = 5)
        assertEquals(5L, st.currentId)
    }

    @Test fun playAfterTheQueueRanOutPlaysWhatWasAddedSince() {
        play(library.take(2))
        engine.finishTrack(); engine.finishTrack()
        assertEquals(PlaybackState.ENDED, st.playbackState)
        player.addToQueue(listOf(songs[10]!!))
        player.togglePlay()
        assertEquals(2, st.currentIndex)
        assertEquals(10L, engine.current?.songId)
        assertTrue(engine.playWhenReady)
        // Nothing added: play starts the last song again.
        engine.ready(); engine.finishTrack()
        player.togglePlay()
        assertEquals(2, st.currentIndex)
        assertEquals(10L, engine.current?.songId)
        assertEquals(0L, engine.currentStartMs)
    }

    @Test fun autoplayComesAfterTheSongsYouAdded() {
        player.setAutoplay(true)
        radioResult = listOf(songs[6]!!, songs[7]!!, songs[8]!!)
        play(library.take(3))
        player.addToQueue(listOf(songs[10]!!))
        engine.finishTrack() // on the queued song: two left, so the radio fills in behind them
        assertEquals(listOf(1L, 10, 2, 3), st.queue.take(4))
        assertEquals(setOf(1), st.manualQueueIndices)
        assertTrue(st.autoplayQueueIndices.isNotEmpty())
        assertTrue(st.autoplayQueueIndices.all { it >= 4 })
        // Adding more still goes before the radio picks.
        player.addToQueue(listOf(songs[11]!!))
        assertEquals(11L, st.queue[2])
        assertTrue(st.autoplayQueueIndices.all { it >= 5 })
    }

    @Test fun restartRestoresOrderCurrentSongAndPosition() {
        val name = "player-restore-${UUID.randomUUID()}"
        savedSession(name)
        val eng = FakeEngine()
        val again = restarted(name, eng)
        // Settings changed while the library is still loading (e.g. synced from another device) don't wipe the saved queue.
        again.setAutoplay(false); again.cycleRepeat(); again.cycleRepeat(); again.cycleRepeat()
        again.connect()
        assertEquals(listOf(1L, 2, 3, 10, 4, 5), again.state.value.queue)
        assertEquals(2, again.state.value.currentIndex)
        assertEquals(setOf(3), again.state.value.manualQueueIndices)
        assertEquals(61_000L, eng.currentStartMs)
        assertFalse(eng.playWhenReady)
        assertEquals(10L, eng.next?.songId)
        // Restarting again before playing anything (even without a clean exit) still comes back to 61 s.
        JsonStore.flushAll()
        val eng3 = FakeEngine()
        restarted(name, eng3).connect()
        assertEquals(61_000L, eng3.currentStartMs)
        assertEquals(3L, eng3.current?.songId)
    }

    @Test fun restoreSkipsSongsThatAreGoneAndStartsTheNextFromTheTop() {
        val name = "player-restore-${UUID.randomUUID()}"
        savedSession(name)
        songs.remove(3L) // the current song's file was deleted (or it was an online-only song)
        songs.remove(1L)
        val eng = FakeEngine()
        val again = restarted(name, eng)
        again.connect()
        assertEquals(listOf(2L, 10, 4, 5), again.state.value.queue)
        assertEquals(10L, again.state.value.currentId)
        assertEquals(setOf(1), again.state.value.manualQueueIndices)
        assertEquals(0L, eng.currentStartMs)
    }

    @Test fun aRestoredSongThatFailsDoesntStartPlayingByItself() {
        val name = "player-restore-${UUID.randomUUID()}"
        savedSession(name)
        val eng = FakeEngine()
        val again = restarted(name, eng)
        again.connect()
        eng.fail(EngineError.Kind.OTHER) // the file is missing on disk
        assertEquals(3, again.state.value.currentIndex)
        assertEquals(10L, eng.current?.songId)
        assertFalse(eng.playWhenReady)
        assertFalse(again.state.value.isPlaying)
    }

    @Test fun listenIsLoggedWhenSkipping() {
        play(library.take(3))
        // Simulate 10 s of ticks without waiting for the real ticker.
        repeat(40) { tickListen() }
        player.next()
        assertEquals(1, listens.size)
        assertEquals(1L, listens.single().songId)
        assertTrue(listens.single().skipped)
    }

    private fun tickListen() {
        val f = PlayerConnection::class.java.getDeclaredField("listenedMs").apply { isAccessible = true }
        f.setLong(player, f.getLong(player) + 250)
    }
}
