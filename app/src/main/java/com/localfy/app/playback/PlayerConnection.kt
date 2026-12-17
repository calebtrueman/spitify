package com.localfy.app.playback

import com.localfy.app.data.uri

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.core.content.edit
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.localfy.app.data.LibraryRepository
import com.localfy.app.data.Song
import com.localfy.app.data.podcast.PodcastRepository
import com.localfy.app.data.podcast.resumeKey
import androidx.media3.common.PlaybackException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class PlayerUiState(
    val connected: Boolean = false,
    /** Song ids in play order (shuffle is applied to the real queue, so this is always what plays next). */
    val queue: List<Long> = emptyList(),
    val currentIndex: Int = -1,
    val manualQueueIndices: Set<Int> = emptySet(),
    val autoplayQueueIndices: Set<Int> = emptySet(),
    val isPlaying: Boolean = false,
    /** Playing or about to (buffering): what the user asked for. */
    val playWhenReady: Boolean = false,
    val isBuffering: Boolean = false,
    val playbackState: Int = Player.STATE_IDLE,
    val shuffle: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val durationMs: Long = 0,
    val speed: Float = 1f,
    val skipSilence: Boolean = false,
    val autoplay: Boolean = true,
    val normalizeAudio: Boolean = true,
    val crossfadeMs: Int = 0,
    val crossfadeKeepAlbums: Boolean = true,
    /** What the queue was started from, e.g. "Liked Songs" - shown as "Playing from". */
    val source: String? = null,
) {
    val currentId: Long? get() = queue.getOrNull(currentIndex)
    val hasMedia: Boolean get() = currentIndex >= 0
    val upNext: List<IndexedValue<Long>>
        get() = queue.withIndex().drop((currentIndex + 1).coerceAtLeast(0))
}

sealed interface SleepTimer {
    data class At(val endsAtMs: Long) : SleepTimer
    data object EndOfTrack : SleepTimer
}

/**
 * The UI's single handle on playback. Wraps a [MediaController] bound to [PlaybackService]
 * and exposes plain StateFlows so Compose never touches the controller directly.
 */
class PlayerConnection(
    private val context: Context,
    private val repo: LibraryRepository,
    private val scope: CoroutineScope,
    private val resolve: (Long) -> Song?,
    private val podcasts: PodcastRepository,
    /** Every finished/skipped listen goes to the taste engine. */
    private val recordListen: (com.localfy.app.data.db.PlayEventEntity) -> Unit = {},
) {
    /** One-off messages for the UI (e.g. "Can't play this file"). */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val prefs = context.getSharedPreferences(PlayerPrefs.FILE, Context.MODE_PRIVATE)
    private var controller: MediaController? = null

    private val _state = MutableStateFlow(
        PlayerUiState(
            shuffle = prefs.getBoolean(KEY_SHUFFLE, false),
            skipSilence = prefs.getBoolean(KEY_SKIP_SILENCE, false),
            source = prefs.getString(KEY_SOURCE, null),
            autoplay = prefs.getBoolean(PlayerPrefs.AUTOPLAY, true),
            normalizeAudio = prefs.getBoolean(PlayerPrefs.NORMALIZE_AUDIO, true),
            crossfadeMs = prefs.getInt(PlayerPrefs.CROSSFADE_MS, 0),
            crossfadeKeepAlbums = prefs.getBoolean(PlayerPrefs.CROSSFADE_KEEP_ALBUMS, true),
        ),
    )
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private val _position = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _position.asStateFlow()

    private val _seeks = MutableStateFlow(0L)
    /** Bumps on every jump in position (seek, skip), for linked devices. */
    val seeks: StateFlow<Long> = _seeks.asStateFlow()

    /** The position right now, straight from the player. */
    fun livePosition(): Long = controller?.currentPosition ?: _position.value

    private val _sleepTimer = MutableStateFlow<SleepTimer?>(null)
    val sleepTimer: StateFlow<SleepTimer?> = _sleepTimer.asStateFlow()

    /** Original (un-shuffled) order, kept so turning shuffle off restores it like Spotify does. */
    private var unshuffledOrder: List<Long>? = prefs.getString(KEY_UNSHUFFLED, null)
        ?.split(',')?.mapNotNull { it.toLongOrNull() }

    private var countedCurrent = false
    private var ticker: Job? = null
    private var sleepJob: Job? = null
    private var continuationJob: Job? = null
    private var sourceSongs: List<Song> = emptyList()
    private var continuationFilter = ""
    /** The queue state a refill last came back empty for; don't rebuild a radio for it again every tick. */
    private var emptyRefillFor: String? = null
    private var clearedUpNext = false
    private val failedSongs = mutableSetOf<Long>()
    private val app get() = context.applicationContext as com.localfy.app.LocalfyApp

    private var connecting = false

    fun connect() {
        if (controller != null || connecting) return
        connecting = true
        scope.launch {
            val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
            val c = MediaController.Builder(context, token)
                .setListener(object : MediaController.Listener {
                    // Service stopped (e.g. app swiped away): drop the stale controller so we reconnect next time.
                    override fun onDisconnected(controller: MediaController) {
                        this@PlayerConnection.controller = null
                        ticker?.cancel()
                        _state.value = _state.value.copy(isPlaying = false, playWhenReady = false, connected = false)
                    }
                })
                .buildAsync().let { f -> runCatching { f.await() } }
                .getOrElse {
                    // The service refused or died mid-connect; never crash the app over it; onStart retries.
                    connecting = false
                    return@launch
                }
            controller = c
            connecting = false
            c.addListener(listener)
            if (c.shuffleModeEnabled) useOwnShuffle(c)
            if (c.mediaItemCount == 0) restoreQueue(c)
            applySkipSilence()
            publish()
            startTicker()
        }
    }

    /** Drops our binding to the service so it can actually stop (see PlaybackService.onTaskRemoved). */
    fun disconnect() {
        val c = controller ?: return
        controller = null
        ticker?.cancel()
        c.removeListener(listener)
        c.release()
        _state.value = _state.value.copy(isPlaying = false, playWhenReady = false, connected = false)
    }

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            // Streams fire loading/buffering events constantly; only walk the queue when it changed.
            publish(queueChanged = events.contains(Player.EVENT_TIMELINE_CHANGED))
            if (events.contains(Player.EVENT_POSITION_DISCONTINUITY)) _seeks.value += 1
            if (events.contains(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED) && player.shuffleModeEnabled) controller?.let(::useOwnShuffle)
            if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED)) saveQueue()
            if (events.contains(Player.EVENT_IS_PLAYING_CHANGED) && !player.isPlaying) {
                saveQueue()
                lastSongId?.let { saveResume(it, player.currentPosition, player.duration) }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            refillQueue()
            val title = controller?.currentMediaItem?.mediaMetadata?.title ?: "this track"
            val ext = resolve(controller?.currentMediaItem?.mediaId?.toLongOrNull() ?: 0)?.fileName?.substringAfterLast('.', "")?.uppercase()
            _messages.tryEmit(
                if (error.errorCode in PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED..PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED)
                    "Can't play “$title”" + (ext?.let { " ($it isn't supported)" } ?: "") + " — skipping"
                else if (error.errorCode in PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED..PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
                    "No connection. Your own music still plays offline."
                else "Couldn't play “$title”",
            )
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                markCurrentFinished(); endListen(auto = true)
                if (_sleepTimer.value == SleepTimer.EndOfTrack) { controller?.pause(); _sleepTimer.value = null }
                else refillQueue()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            lastSongId?.let { prev -> saveResume(prev, lastPosition, lastDuration) }
            endListen(auto = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
            listenStartedAt = System.currentTimeMillis()
            applySpeedFor(mediaItem)
            val previous = lastSongId
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && previous != null && !countedCurrent && lastPosition < 30_000) {
                repo.recordSkip(previous)
            }
            countedCurrent = false
            lastSongId = mediaItem?.mediaId?.toLongOrNull()
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && _sleepTimer.value == SleepTimer.EndOfTrack) {
                controller?.pause()
                controller?.seekTo(0)
                _sleepTimer.value = null
            }
            saveQueue()
        }
    }

    private var lastSongId: Long? = null
    private var lastPosition = 0L
    private var lastDuration = 0L
    private var listenedMs = 0L
    private var listenStartedAt = System.currentTimeMillis()

    /** Closes the listen for the song that was playing (music only) and reports it. */
    private fun endListen(auto: Boolean) {
        val id = lastSongId
        val heard = listenedMs
        listenedMs = 0
        if (id == null || resolve(id)?.let { it.isPodcast || it.isAudiobook } != false || heard < 3_000) return
        val dur = lastDuration
        val completed = auto || (dur > 0 && heard >= dur * 0.85)
        val skipped = !completed && heard < minOf(30_000L, if (dur > 0) dur / 2 else 30_000L)
        recordListen(com.localfy.app.data.db.PlayEventEntity(songId = id, startedAt = listenStartedAt, listenedMs = heard, durationMs = dur, completed = completed, skipped = skipped, source = _state.value.source))
    }

    /** Episodes and anything over 20 minutes remember where you stopped. */
    private fun tracksResume(song: Song?, durationMs: Long) = song != null && (song.isPodcast || durationMs > 20 * 60_000)

    private fun saveResume(id: Long, pos: Long, dur: Long) {
        val song = resolve(id) ?: return
        if (tracksResume(song, dur) && dur > 0) podcasts.saveProgress(song.resumeKey, pos, dur)
    }

    private fun markCurrentFinished() {
        val song = lastSongId?.let(resolve) ?: return
        if (tracksResume(song, lastDuration)) podcasts.setPlayed(song.resumeKey, true, lastDuration)
    }

    private fun applySpeedFor(item: MediaItem?) {
        val podcast = item?.mediaMetadata?.mediaType.isSpoken()
        val speed = roomSpeed ?: prefs.getFloat(if (podcast) KEY_SPEED_PODCAST else KEY_SPEED_MUSIC, 1f)
        if (controller?.playbackParameters?.speed != speed) controller?.setPlaybackSpeed(speed)
    }

    private fun publish(queueChanged: Boolean = true) {
        val c = controller ?: return
        // Rebuild when the queue changed, or whenever the cached list disagrees with what's playing.
        val stale = _state.value.queue.getOrNull(c.currentMediaItemIndex)?.toString() != c.currentMediaItem?.mediaId
        val ids = if (queueChanged || stale || _state.value.queue.size != c.mediaItemCount) {
            QueueOrder.ids((0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId })
        } else _state.value.queue
        _state.value = _state.value.copy(
            connected = true,
            playbackState = c.playbackState,
            queue = ids,
            manualQueueIndices = if (ids === _state.value.queue) _state.value.manualQueueIndices else (0 until c.mediaItemCount).filter { c.getMediaItemAt(it).isManualQueueItem() }.toSet(),
            autoplayQueueIndices = if (ids === _state.value.queue) _state.value.autoplayQueueIndices else (0 until c.mediaItemCount).filter { c.getMediaItemAt(it).isAutoplayItem() }.toSet(),
            currentIndex = if (ids.isEmpty()) -1 else c.currentMediaItemIndex,
            isPlaying = c.isPlaying,
            playWhenReady = c.playWhenReady,
            isBuffering = c.playbackState == Player.STATE_BUFFERING,
            repeatMode = c.repeatMode,
            durationMs = c.duration.takeIf { it != C.TIME_UNSET } ?: 0L,
            speed = c.playbackParameters.speed,
        )
        _position.value = c.currentPosition
        val prefs = context.getSharedPreferences("widget_state", 0)
        val song = _state.value.currentId?.let(resolve)
        val title = song?.title ?: "Ready when you are"
        val artist = song?.artist ?: "Open Spitify and start listening"
        if (prefs.getString("title", null) != title || prefs.getString("artist", null) != artist || prefs.getBoolean("playing", false) != c.isPlaying || prefs.getLong("songId", 0) != (song?.id ?: 0) || prefs.getLong("artVersion", 0) != (song?.artVersion ?: 0)) {
            prefs.edit().putString("title", title).putString("artist", artist).putBoolean("playing", c.isPlaying).putLong("songId", song?.id ?: 0).putLong("artVersion", song?.artVersion ?: 0).apply()
            com.localfy.app.widgets.MusicWidgetProvider.refresh(context)
        }
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            var sinceSave = 0L
            while (isActive) {
                val c = controller
                if (c != null) {
                    refillQueue()
                    val pos = c.currentPosition
                    _position.value = pos
                    lastPosition = pos
                    val dur = c.duration
                    if (dur > 0) lastDuration = dur
                    // A play counts once you've heard 30s or half the song, whichever comes first.
                    if (!countedCurrent && c.isPlaying && dur > 0 && pos >= minOf(30_000L, dur / 2)) {
                        countedCurrent = true
                        c.currentMediaItem?.mediaId?.toLongOrNull()?.takeIf { it >= 0 }?.let(repo::recordPlay)
                    }
                    if (c.isPlaying) {
                        listenedMs += (TICK_MS * c.playbackParameters.speed).toLong()
                        sinceSave += TICK_MS
                        // The queue itself is saved when it changes; here only the position moves.
                        // Resume points go to the database, whose observers re-run on every write,
                        // so they're saved less often (and always on pause / track change).
                        if (sinceSave % 5_000 == 0L) savePosition(c)
                        if (sinceSave >= 15_000) {
                            sinceSave = 0
                            c.currentMediaItem?.mediaId?.toLongOrNull()?.let { saveResume(it, pos, dur) }
                        }
                    }
                }
                delay(if (c?.isPlaying == true) TICK_MS else 500L)
            }
        }
    }

    // ---- Transport ----

    var queueVersion: Long = 0; private set
    fun playSongs(songs: List<Song>, startIndex: Int = 0, shuffle: Boolean? = null, source: String? = null, startPositionMs: Long = 0L) {
        val c = controller ?: return
        if (songs.isEmpty()) return
        val wanted = songs.getOrNull(startIndex)
        val usable = songs.filter { it.playable }
        if (usable.isEmpty()) { _messages.tryEmit("This format isn't supported (${songs.first().fileName.substringAfterLast('.').uppercase()})"); return }
        if (usable.size != songs.size) return playSongs(usable, usable.indexOf(wanted).coerceAtLeast(0), shuffle, source, startPositionMs)
        queueVersion += 1
        continuationJob?.cancel()
        sourceSongs = songs
        failedSongs.clear()
        clearedUpNext = false
        val wantShuffle = shuffle ?: _state.value.shuffle
        val start = startIndex.coerceIn(songs.indices)
        val ordered: List<Song>
        val first: Int
        if (wantShuffle) {
            val picked = if (shuffle == true && startIndex == 0) songs.random() else songs[start]
            ordered = listOf(picked) + (songs - picked).shuffled()
            first = 0
            unshuffledOrder = songs.map { it.id }
        } else {
            ordered = songs
            first = start
            unshuffledOrder = null
        }
        setShuffleFlag(wantShuffle)
        _state.value = _state.value.copy(source = source)
        prefs.edit { putString(KEY_SOURCE, source) }
        c.setMediaItems(ordered.map { it.toMediaItem() }, first, startPositionMs)
        c.prepare()
        c.play()
    }

    /**
     * A car, Assistant or another app started [songs] directly on the service (see AutoLibrary.expand):
     * track it like [playSongs] would, so shuffle, "Playing from" and autoplay follow the new queue.
     */
    fun adoptExternalQueue(songs: List<Song>, shuffled: Boolean, source: String?) {
        queueVersion += 1
        continuationJob?.cancel()
        sourceSongs = songs
        failedSongs.clear()
        clearedUpNext = false
        unshuffledOrder = if (shuffled) songs.map { it.id } else null
        setShuffleFlag(shuffled)
        _state.value = _state.value.copy(source = source)
        prefs.edit { putString(KEY_SOURCE, source) }
    }

    /** Plays an audiobook from [startIndex] onward (chapters continue), resuming that chapter. */
    fun playBook(chapters: List<Song>, startIndex: Int, source: String?) {
        if (startIndex !in chapters.indices) return // a book whose feed had no playable chapters
        scope.launch {
            val pos = podcasts.resumePosition(chapters[startIndex].resumeKey)
            playSongs(chapters, startIndex, shuffle = false, source = source, startPositionMs = pos)
            controller?.repeatMode = Player.REPEAT_MODE_OFF
        }
    }

    /** Plays an episode (or long local file) from where you left off. */
    fun playEpisode(song: Song, source: String? = song.album) {
        scope.launch { playSongs(listOf(song), 0, shuffle = false, source = source, startPositionMs = podcasts.resumePosition(song.resumeKey)) }
    }

    fun skipBy(deltaMs: Long) {
        val c = controller ?: return
        val target = (c.currentPosition + deltaMs).coerceIn(0, c.duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        c.seekTo(target); _position.value = target
    }

    /** Right after the playing song, ahead of songs added earlier: the latest "Play next" plays first. */
    fun playNext(songs: List<Song>) {
        val c = controller ?: run { _messages.tryEmit("Player is connecting. Please try again."); return }
        val usable = songs.filter { it.playable }
        if (usable.isEmpty()) { if (songs.isNotEmpty()) _messages.tryEmit("These files aren't supported"); return }
        if (c.mediaItemCount == 0) return playSongs(usable)
        insertManual(c, c.currentMediaItemIndex + 1, usable)
    }

    /** Inserts songs you added; if the queue had already finished, playback carries on with them. */
    private fun insertManual(c: MediaController, index: Int, songs: List<Song>) {
        val ended = c.playbackState == Player.STATE_ENDED
        c.addMediaItems(index, songs.map { it.toMediaItem().asManualQueueItem() })
        if (ended) { c.seekTo(index, 0); c.prepare(); c.play() }
        saveQueue()
    }

    fun addToQueue(songs: List<Song>): Boolean {
        val c = controller ?: run { _messages.tryEmit("Player is connecting. Please try again."); return false }
        if (songs.isEmpty()) return false
        val usable = songs.filter { it.playable }
        if (usable.isEmpty()) { _messages.tryEmit("These files aren't supported"); return false }
        if (c.mediaItemCount == 0) playSongs(usable)
        else {
            val insertion = QueueOrder.addToQueueIndex(c.currentMediaItemIndex, (0 until c.mediaItemCount).map { c.getMediaItemAt(it).isManualQueueItem() })
            insertManual(c, insertion, usable)
        }
        val count = usable.size
        val skipped = songs.size - count
        _messages.tryEmit("Added $count ${if (count == 1) "song" else "songs"} to queue" +
            if (skipped > 0) " • $skipped unsupported skipped" else "")
        return true
    }

    fun appendFromSource(songs: List<Song>) {
        val c = controller ?: return
        sourceSongs = (sourceSongs + songs).distinctBy { it.id }
        val insertion = QueueOrder.appendFromSourceIndex(c.currentMediaItemIndex, (0 until c.mediaItemCount).map { c.getMediaItemAt(it).isAutoplayItem() })
        c.addMediaItems(insertion, songs.filter { it.playable }.map { it.toMediaItem() })
        saveQueue()
    }

    private var roomSpeed: Float? = null
    private var roomRepeat: Int? = null
    fun setRoomPlayback(speed: Float?) {
        val c = controller ?: return
        if (speed != null && roomSpeed == null) roomRepeat = c.repeatMode
        roomSpeed = speed
        if (speed != null) { c.repeatMode = Player.REPEAT_MODE_OFF; c.setPlaybackSpeed(speed) }
        else { roomRepeat?.let { c.repeatMode = it }; roomRepeat = null; c.setPlaybackSpeed(prefs.getFloat(KEY_SPEED_MUSIC, 1f)) }
    }
    fun setPlaying(playing: Boolean) { controller?.let { c -> if (playing) { if (c.playbackState == Player.STATE_IDLE) c.prepare(); c.play() } else c.pause() } }

    fun togglePlay() {
        val c = controller ?: return
        if (c.isPlaying) c.pause() else {
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            // Finished: carry on with anything queued after it, else play it again.
            if (c.playbackState == Player.STATE_ENDED) { if (c.hasNextMediaItem()) c.seekToNextMediaItem() else c.seekTo(c.currentMediaItemIndex, 0) }
            c.play()
        }
    }

    fun next() { controller?.seekToNextMediaItem() }

    /** Spotify behaviour: restart the song if more than 3s in, otherwise go back one. */
    fun previous() {
        val c = controller ?: return
        if (c.currentPosition > 3_000 || !c.hasPreviousMediaItem()) c.seekTo(0) else c.seekToPreviousMediaItem()
    }

    fun seekTo(ms: Long) { controller?.seekTo(ms); _position.value = ms }

    /** The player index a queue row meant: [songId] is the song that row showed (null: trust [index]). */
    private fun locate(c: MediaController, index: Int, songId: Long?): Int? =
        QueueOrder.locate(QueueOrder.ids((0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId }), index, songId)

    fun skipTo(index: Int, songId: Long? = null) {
        val c = controller ?: return
        val at = locate(c, index, songId) ?: return
        c.seekTo(at, 0)
        if (c.playbackState == Player.STATE_IDLE) c.prepare()
        c.play()
    }

    fun removeAt(index: Int, songId: Long? = null) {
        val c = controller ?: return
        val at = locate(c, index, songId) ?: return
        val item = c.getMediaItemAt(at)
        val id = item.mediaId.toLongOrNull()
        val manual = item.isManualQueueItem() || item.isAutoplayItem()
        c.removeMediaItem(at)
        if (id != null && !manual) unshuffledOrder = unshuffledOrder?.let { it - id }
        saveQueue()
    }

    /** Moves the row showing [songId] at [from] to where the row at [to] is. */
    fun move(from: Int, to: Int, songId: Long? = null) {
        val c = controller ?: return
        val at = locate(c, from, songId) ?: return
        val target = to + (at - from)
        if (at == target || target !in 0 until c.mediaItemCount) return
        c.moveMediaItem(at, target)
        saveQueue()
    }

    fun clearUpNext() {
        queueVersion += 1
        continuationJob?.cancel()
        clearedUpNext = true
        val c = controller ?: return
        val cur = c.currentMediaItemIndex
        if (cur + 1 < c.mediaItemCount) c.removeMediaItems(cur + 1, c.mediaItemCount)
        unshuffledOrder = null
        saveQueue()
    }

    fun cycleRepeat() {
        continuationJob?.cancel()
        val c = controller ?: return
        c.repeatMode = when (c.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        removeAutoplayItems()
        refillQueue()
    }

    /**
     * Shuffle rewrites the real queue (current song stays, everything after it is shuffled),
     * so "Next up" is always truthful. Turning it off restores the original order.
     */
    fun toggleShuffle() {
        val c = controller ?: return
        continuationJob?.cancel()
        removeAutoplayItems()
        val enable = !_state.value.shuffle
        setShuffleFlag(enable)
        if (c.mediaItemCount < 2) { if (!enable) unshuffledOrder = null; return }
        val cur = c.currentMediaItemIndex
        val all = (0 until c.mediaItemCount).map { c.getMediaItemAt(it) }
        val plan = QueueOrder.reorder(
            ids = QueueOrder.ids(all.map { it.mediaId }), current = cur,
            manual = all.indices.filter { all[it].isManualQueueItem() }.toSet(),
            autoplay = all.indices.filter { all[it].isAutoplayItem() }.toSet(),
            enable = enable, unshuffled = unshuffledOrder,
        )
        unshuffledOrder = plan.unshuffled
        val before = plan.before.map(all::get)
        val after = plan.after.map(all::get)
        // Keep the playing item in place while replacing the items around it.
        if (cur + 1 < c.mediaItemCount) c.removeMediaItems(cur + 1, c.mediaItemCount)
        if (cur > 0) c.removeMediaItems(0, cur)
        if (after.isNotEmpty()) c.addMediaItems(1, after)
        if (before.isNotEmpty()) c.addMediaItems(0, before)
        saveQueue()
    }

    private fun setShuffleFlag(on: Boolean) {
        _state.value = _state.value.copy(shuffle = on)
        prefs.edit { putBoolean(KEY_SHUFFLE, on) }
    }

    /** Music and podcasts each remember their own speed. */
    fun setSpeed(speed: Float) {
        val podcast = controller?.currentMediaItem?.mediaMetadata?.mediaType.isSpoken()
        prefs.edit { putFloat(if (podcast) KEY_SPEED_PODCAST else KEY_SPEED_MUSIC, speed) }
        controller?.setPlaybackSpeed(speed)
    }

    fun setSkipSilence(enabled: Boolean) {
        _state.value = _state.value.copy(skipSilence = enabled)
        prefs.edit { putBoolean(KEY_SKIP_SILENCE, enabled) }
        applySkipSilence()
    }

    /** Read live by the service's [Crossfader]; 0 turns crossfade off. */
    fun setCrossfade(ms: Int) {
        _state.value = _state.value.copy(crossfadeMs = ms)
        prefs.edit { putInt(PlayerPrefs.CROSSFADE_MS, ms) }
    }

    fun setCrossfadeKeepAlbums(keep: Boolean) {
        _state.value = _state.value.copy(crossfadeKeepAlbums = keep)
        prefs.edit { putBoolean(PlayerPrefs.CROSSFADE_KEEP_ALBUMS, keep) }
    }

    private fun applySkipSilence() {
        controller?.sendCustomCommand(
            SessionCommand(PlaybackService.CMD_SKIP_SILENCE, Bundle.EMPTY),
            Bundle().apply { putBoolean(PlaybackService.EXTRA_ENABLED, _state.value.skipSilence) },
        )
    }

    fun setNormalizeAudio(enabled: Boolean) {
        prefs.edit { putBoolean(PlayerPrefs.NORMALIZE_AUDIO, enabled) }
        _state.value = _state.value.copy(normalizeAudio = enabled)
    }

    fun setAutoplay(enabled: Boolean) {
        continuationJob?.cancel()
        prefs.edit { putBoolean(PlayerPrefs.AUTOPLAY, enabled) }
        _state.value = _state.value.copy(autoplay = enabled)
        clearedUpNext = false
        removeAutoplayItems()
        refillQueue()
    }

    internal fun markUnplayable(id: Long?) { if (id != null) failedSongs += id }

    private fun removeAutoplayItems() {
        val c = controller ?: return
        for (i in c.mediaItemCount - 1 downTo c.currentMediaItemIndex + 1) {
            if (c.getMediaItemAt(i).isAutoplayItem()) c.removeMediaItem(i)
        }
    }

    /** Fill ahead while the current song is still playing, including when the phone UI is closed. */
    private fun refillQueue() {
        val c = controller ?: return
        if (!c.playWhenReady || !state.value.autoplay || clearedUpNext || roomSpeed != null ||
            c.repeatMode != Player.REPEAT_MODE_OFF || _sleepTimer.value == SleepTimer.EndOfTrack ||
            c.currentMediaItem?.mediaMetadata?.mediaType.isSpoken() || c.mediaItemCount == 0) return
        val seed = c.currentMediaItem?.mediaId?.toLongOrNull()?.let { id -> resolve(id) ?: sourceSongs.find { it.id == id } } ?: return
        val hiddenSongs = app.taste.hiddenSongs.value
        val hiddenArtists = app.taste.hiddenArtists.value
        val filter = hiddenSongs.sorted().joinToString() + "|" + hiddenArtists.sorted().joinToString()
        if (filter != continuationFilter) { continuationFilter = filter; continuationJob?.cancel(); removeAutoplayItems() }
        if (c.mediaItemCount - c.currentMediaItemIndex - 1 > 2 || continuationJob?.isActive == true) return
        val version = queueVersion
        val attempt = "$version:${c.currentMediaItemIndex}:${c.mediaItemCount}:$filter"
        if (attempt == emptyRefillFor) return
        emptyRefillFor = attempt // cleared below once something is actually queued
        continuationJob = scope.launch {
            val failed = failedSongs.toSet()
            val hiddenIds = app.taste.hiddenSongs.value
            val hiddenNames = app.taste.hiddenArtists.value
            fun allowed(song: Song) = song.playable && !song.isPodcast && !song.isAudiobook && song.id !in failed && song.id !in hiddenIds && song.creditedArtists.none { it in hiddenNames }
            // Ranking a radio scores every song in the library: keep it off the main thread.
            val sources = sourceSongs
            val library = repo.library.value.songs
            var pool = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                (app.taste.songRadio(seed) + sources + library).filter(::allowed).distinctBy { it.id }
            }
            if (version != queueVersion || controller !== c || !state.value.autoplay || clearedUpNext ||
                roomSpeed != null || c.repeatMode != Player.REPEAT_MODE_OFF || _sleepTimer.value == SleepTimer.EndOfTrack) return@launch
            // The queue may have been replaced while ranking (e.g. Android Auto set a whole album
            // and the controller's timeline caught up only now): only fill a queue that's nearly over.
            if (c.mediaItemCount - c.currentMediaItemIndex - 1 > 2) { emptyRefillFor = null; return@launch }
            val recent = (0..c.currentMediaItemIndex).mapNotNull { c.getMediaItemAt(it).mediaId.toLongOrNull() }
            val queued = (c.currentMediaItemIndex until c.mediaItemCount).mapNotNull { c.getMediaItemAt(it).mediaId.toLongOrNull() }.toSet()
            pool = pool.filter(::allowed)
            val byId = pool.associateBy { it.id }
            val candidates = if (state.value.shuffle) pool.shuffled() else pool
            var ids = continuationIds(candidates.map { it.id }, recent, queued, 5)
            if (ids.isEmpty() && queued.size == 1 && pool.size == 1) ids = listOf(pool.single().id)
            if (ids.isEmpty()) return@launch
            val wasEnded = c.playbackState == Player.STATE_ENDED || c.playerError != null
            val next = c.mediaItemCount
            emptyRefillFor = null
            c.addMediaItems(ids.mapNotNull { byId[it]?.toMediaItem()?.asAutoplayItem() })
            if (wasEnded && c.playWhenReady) { c.seekTo(next, 0); c.prepare(); c.play() }
            // Keep a recent history without allowing a radio session to grow without a bound.
            if (c.currentMediaItemIndex > 40) c.removeMediaItems(0, c.currentMediaItemIndex - 30)
            saveQueue()
        }
    }

    /**
     * Points queue items at replacement files (e.g. a FLAC converted to AAC) so they don't try to
     * play deleted files. The playing item is left alone; conversion never touches it.
     */
    /** The song the player is actually on, straight from the player (not the cached UI state). */
    fun playingSongId(): Long? = controller?.currentMediaItem?.mediaId?.toLongOrNull() ?: _state.value.currentId

    fun remapSongs(ids: Map<Long, Long>) {
        val c = controller ?: return
        for (i in 0 until c.mediaItemCount) {
            if (i == c.currentMediaItemIndex) continue
            val item = c.getMediaItemAt(i)
            val new = item.mediaId.toLongOrNull()?.let(ids::get) ?: continue
            val uri = android.content.ContentUris.withAppendedId(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, new)
            c.replaceMediaItem(i, item.buildUpon().setMediaId(new.toString()).setUri(uri)
                .setRequestMetadata(item.requestMetadata.buildUpon().setMediaUri(uri).build()).build())
        }
        unshuffledOrder = unshuffledOrder?.map { ids[it] ?: it }
        saveQueue()
    }

    private fun setSleepGain(gain: Float) {
        controller?.sendCustomCommand(SessionCommand(PlaybackService.CMD_SLEEP_GAIN, Bundle.EMPTY), Bundle().apply { putFloat(PlaybackService.EXTRA_GAIN, gain) })
    }

    // ---- Sleep timer (fades out over the last 10 seconds) ----

    fun setSleepTimer(minutes: Int?) {
        sleepJob?.cancel()
        setSleepGain(1f)
        if (minutes == null) { _sleepTimer.value = null; return }
        val endsAt = System.currentTimeMillis() + minutes * 60_000L
        _sleepTimer.value = SleepTimer.At(endsAt)
        sleepJob = scope.launch {
            while (isActive) {
                val left = endsAt - System.currentTimeMillis()
                if (left <= 0) {
                    controller?.pause()
                    setSleepGain(1f)
                    _sleepTimer.value = null
                    break
                }
                if (left < FADE_MS) setSleepGain((left / FADE_MS.toFloat()).coerceIn(0f, 1f))
                delay(200)
            }
        }
    }

    fun sleepAtEndOfTrack() {
        sleepJob?.cancel()
        setSleepGain(1f)
        _sleepTimer.value = SleepTimer.EndOfTrack
    }

    // ---- Resume where you left off ----

    /** Persist queue + resume point right away (e.g. before the service is torn down). */
    fun saveNow() {
        saveQueue()
        lastSongId?.let { saveResume(it, controller?.currentPosition ?: lastPosition, lastDuration) }
    }

    private fun savePosition(c: MediaController) {
        prefs.edit {
            putInt(KEY_INDEX, c.currentMediaItemIndex)
            putLong(KEY_POSITION, c.currentPosition)
        }
    }

    private fun saveQueue() {
        val c = controller ?: return
        val ids = (0 until c.mediaItemCount).joinToString(",") { c.getMediaItemAt(it).mediaId }
        prefs.edit {
            putString(KEY_QUEUE, ids)
            putString(KEY_AUTOPLAY_ITEMS, (0 until c.mediaItemCount).filter { c.getMediaItemAt(it).isAutoplayItem() }.joinToString(","))
            putString(KEY_MANUAL, (0 until c.mediaItemCount).filter { c.getMediaItemAt(it).isManualQueueItem() }.joinToString(","))
            putInt(KEY_INDEX, c.currentMediaItemIndex)
            putLong(KEY_POSITION, c.currentPosition)
            putInt(KEY_REPEAT, roomRepeat ?: c.repeatMode)
            putString(KEY_UNSHUFFLED, unshuffledOrder?.joinToString(","))
        }
    }

    private suspend fun restoreQueue(c: MediaController) {
        val saved = prefs.getString(KEY_QUEUE, null)?.split(',').orEmpty()
        val ids = saved.mapNotNull { it.toLongOrNull() }
        if (ids.isEmpty()) return
        val version = queueVersion
        if (ids.any { it >= 0 }) {
            // A big library takes a while to scan on a cold start; restoring before it's read would drop the whole queue.
            withTimeoutOrNull(30_000) { repo.loaded.first { it } }
            if (repo.rawSongs.value.isNotEmpty()) withTimeoutOrNull(5_000) { repo.library.first { !it.isEmpty } }
        }
        if (ids.any { it < 0 && !isLegacyStreamId(it) && resolve(it) == null }) withTimeoutOrNull(3_000) { podcasts.episodeSongs.first { it.isNotEmpty() } }
        // Something started playing meanwhile (a tap in the app, the car, a headset button): keep it.
        if (controller !== c || c.mediaItemCount > 0 || queueVersion != version) return
        val manual = prefs.getString(KEY_MANUAL, null)?.split(',')?.mapNotNull { it.toIntOrNull() }.orEmpty().toSet()
        val autoplayItems = prefs.getString(KEY_AUTOPLAY_ITEMS, null)?.split(',')?.mapNotNull { it.toIntOrNull() }.orEmpty().toSet()
        val restored = QueueOrder.restore(saved, prefs.getInt(KEY_INDEX, 0), resolve) ?: return
        sourceSongs = restored.items.filter { it.first !in autoplayItems && it.first !in manual }.map { it.second }
        // The shuffle "off" order may name songs that are gone; they're simply skipped when it's applied.
        c.setMediaItems(
            restored.items.map { (i, song) -> song.toMediaItem().let { if (i in manual) it.asManualQueueItem() else if (i in autoplayItems) it.asAutoplayItem() else it } },
            restored.startIndex, if (restored.keepPosition) prefs.getLong(KEY_POSITION, 0) else 0,
        )
        c.repeatMode = prefs.getInt(KEY_REPEAT, Player.REPEAT_MODE_OFF)
        c.prepare()
    }

    /**
     * The phone has its own shuffle (it rewrites the real queue, keeping songs you added next). A car,
     * watch or headset can still switch on the player's built-in shuffle, which plays the queue in a
     * hidden random order, added songs included: switch that off and use ours instead.
     */
    private fun useOwnShuffle(c: MediaController) {
        c.shuffleModeEnabled = false
        if (!_state.value.shuffle) toggleShuffle()
    }

    companion object {
        private const val TICK_MS = 250L
        private const val FADE_MS = 10_000L
        private const val KEY_SHUFFLE = "shuffle"
        private const val KEY_SKIP_SILENCE = "skip_silence"
        private const val KEY_QUEUE = "queue"
        private const val KEY_AUTOPLAY_ITEMS = "autoplay_indices"
        private const val KEY_MANUAL = "manual_queue_indices"
        private const val KEY_INDEX = "index"
        private const val KEY_POSITION = "position"
        private const val KEY_REPEAT = "repeat"
        private const val KEY_UNSHUFFLED = "unshuffled"
        private const val KEY_SOURCE = "source"
        private const val KEY_SPEED_MUSIC = "speed_music"
        private const val KEY_SPEED_PODCAST = "speed_podcast"
    }
}

fun Song.toMediaItem(): MediaItem = MediaItem.Builder()
    .setMediaId(id.toString())
    .setUri(uri)
    .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album)
            .setAlbumArtist(albumArtist)
            .setArtworkUri(ArtProvider.uriFor(ArtContext.app, this))
            .setTrackNumber(track)
            .setDiscNumber(disc)
            .setGenre(genre)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(if (isAudiobook) MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER else if (isPodcast) MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE else MediaMetadata.MEDIA_TYPE_MUSIC)
            .build(),
    )
    .build()

/** Podcast episodes and audiobook chapters share spoken-word behaviour. */
fun Int?.isSpoken(): Boolean = this == MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE || this == MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER

/** Application context for building artwork URIs outside of a Context-bearing scope. */
object ArtContext { lateinit var app: android.content.Context }

private const val MANUAL_QUEUE_ITEM = "spitify.manual_queue"
private fun MediaItem.isManualQueueItem() = mediaMetadata.extras?.getBoolean(MANUAL_QUEUE_ITEM) == true
internal fun MediaItem.asManualQueueItem(): MediaItem = buildUpon().setMediaMetadata(
    mediaMetadata.buildUpon().setExtras(Bundle(mediaMetadata.extras ?: Bundle()).apply { putBoolean(MANUAL_QUEUE_ITEM, true) }).build(),
).build()

/** Songs once saved from the removed online catalogue had ids from a hash, far below podcast episode ids. */
internal fun isLegacyStreamId(id: Long) = id <= -(1L shl 62)

private const val AUTOPLAY_ITEM = "spitify.autoplay"
private fun MediaItem.isAutoplayItem() = mediaMetadata.extras?.getBoolean(AUTOPLAY_ITEM) == true
internal fun MediaItem.asAutoplayItem(): MediaItem = buildUpon().setMediaMetadata(
    mediaMetadata.buildUpon().setExtras(Bundle(mediaMetadata.extras ?: Bundle()).apply { putBoolean(AUTOPLAY_ITEM, true) }).build(),
).build()
