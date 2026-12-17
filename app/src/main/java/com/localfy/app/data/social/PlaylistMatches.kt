package com.localfy.app.data.social

import com.localfy.app.LocalfyApp
import com.localfy.app.data.Song
import com.localfy.app.data.music.*
import kotlinx.coroutines.*

/** How a song on this device is described to friends, rooms and your other devices. Only files are shared now. */
fun Song.toSharedTrack(): SharedTrack = SharedTrack.from(this, null)

object PlaylistMatches {
    val failed = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    fun key(track: SharedTrack) = "${track.recordingKey}|${track.durationMs}"
    fun choose(track: SharedTrack, song: Song, app: LocalfyApp) {
        app.getSharedPreferences("playlist_matches", 0).edit().putLong(key(track), song.id).apply()
        failed.value = failed.value - key(track); saveFailures(app)
    }

    private var restored = false
    private fun restore(app: LocalfyApp) { if (!restored) { failed.value = app.getSharedPreferences("playlist_matches", 0).getStringSet("failed", emptySet()).orEmpty().toSet(); restored = true } }
    private fun saveFailures(app: LocalfyApp) { app.getSharedPreferences("playlist_matches", 0).edit().putStringSet("failed", failed.value).apply() }
    /** Forgets earlier failed searches for [tracks], so the next resolve searches again. */
    fun forget(tracks: Collection<SharedTrack>, app: LocalfyApp) { restore(app); failed.value = failed.value - tracks.map(::key).toSet(); saveFailures(app) }
    fun retry(playlist: SharedPlaylist, app: LocalfyApp) { restore(app); failed.value = failed.value - playlist.tracks.map(::key).toSet(); saveFailures(app); prepare(playlist, app) }
    private val warming = mutableSetOf<String>()
    fun prepare(playlist: SharedPlaylist, app: LocalfyApp) {
        restore(app)
        val key = "${playlist.key}:${playlist.revision}"
        if (!warming.add(key)) return
        app.appScope.launch {
            try {
                for (batch in playlist.tracks.chunked(4)) coroutineScope {
                    batch.map { track -> async { try { resolve(track, app) } catch (e: Exception) { if (e is CancellationException) throw e; null } } }.awaitAll()
                }
            } finally { warming.remove(key) }
        }
    }
    suspend fun resolve(track: SharedTrack, app: LocalfyApp): Song = withContext(Dispatchers.Main.immediate) {
        restore(app)
        try { resolveCopy(track, app).also { if (key(track) in failed.value) { failed.value = failed.value - key(track); saveFailures(app) } } }
        catch (e: Exception) { if (e !is CancellationException) { failed.value = failed.value + key(track); saveFailures(app) }; throw e }
    }
    /** Your own copy only: the one you chose, else a song in your library with the same title, artist and length. */
    private suspend fun resolveCopy(track: SharedTrack, app: LocalfyApp): Song = withContext(Dispatchers.Main.immediate) {
        val chosen = app.getSharedPreferences("playlist_matches", 0).getLong(key(track), Long.MIN_VALUE)
        val songs = app.library.library.value.songs
        fun same(title: String, artist: String, duration: Long) = SearchMatch.fold(title) == SearchMatch.fold(track.title) && SearchMatch.fold(artist) == SearchMatch.fold(track.artist) && (track.durationMs == 0L || kotlin.math.abs(duration - track.durationMs) < 5000)
        // Folding every title in a big library is real work: never on the main thread (library sync matches hundreds).
        withContext(Dispatchers.Default) { songs.firstOrNull { it.id == chosen } ?: songs.firstOrNull { same(it.title, it.artist, it.durationMs) } }
            ?: error("“${track.title}” isn't on this device.")
    }
}
