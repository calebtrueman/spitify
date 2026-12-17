package com.localfy.app.data.social

import com.localfy.app.data.Song
import com.localfy.app.data.music.SearchMatch
import com.localfy.app.desktop.AppPaths
import com.localfy.app.desktop.JsonStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Finds this computer's copy of each shared / Spotify track: the copy the user chose, else a
 * library song with the same title, artist and length. Tracks with no copy here are reported as
 * not found (and listed under "Failed matches"); nothing is streamed or downloaded.
 *
 * [librarySongs] is called from a background thread and must be thread safe (e.g. read a StateFlow's value).
 */
class PlaylistMatches(
    private val scope: CoroutineScope,
    private val librarySongs: () -> List<Song>,
    file: File = AppPaths.data("playlist_matches.json"),
) {
    val failed = MutableStateFlow<Set<String>>(emptySet())
    private val store = JsonStore(file)
    private val chosen = mutableMapOf<String, Long>()
    /** One logical thread for the match tables; awaiting work does not hold it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val confined = Dispatchers.Default.limitedParallelism(1)
    private val warming = mutableSetOf<String>()

    init {
        store.readObject()?.let { o ->
            o.optJSONObject("chosen")?.let { c -> c.keys().forEach { k -> c.optLong(k, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }?.let { chosen[k] = it } } }
            failed.value = o.strings("failed").toSet()
        }
    }

    private fun save() {
        val text = JSONObject().put("chosen", JSONObject(chosen.toMap())).put("failed", JSONArray(failed.value.toList())).toString()
        store.save { text }
    }

    /** Remembers [song] as the copy to play for [track]. */
    fun choose(track: SharedTrack, song: Song) { scope.launch(confined) { chosen[key(track)] = song.id; failed.value = failed.value - key(track); save() } }

    /** Lets the next [resolve] of these tracks search again after a failure (library sync's Retry). */
    fun forget(tracks: List<SharedTrack>) { scope.launch(confined) { failed.value = failed.value - tracks.map(::key).toSet(); save() } }

    fun retry(playlist: SharedPlaylist) { scope.launch(confined) { failed.value = failed.value - playlist.tracks.map(::key).toSet(); save(); prepare(playlist) } }

    /** Starts matching every track in the background, four at a time. */
    fun prepare(playlist: SharedPlaylist) {
        scope.launch(confined) {
            val key = "${playlist.key}:${playlist.revision}"
            if (!warming.add(key)) return@launch
            try {
                for (batch in playlist.tracks.chunked(4)) coroutineScope {
                    batch.map { track -> async { try { resolve(track) } catch (e: Exception) { if (e is CancellationException) throw e; null } } }.awaitAll()
                }
            } finally { warming.remove(key) }
        }
    }

    /** A playable song for [track]; throws a user-readable error when none is found. */
    suspend fun resolve(track: SharedTrack): Song = withContext(confined) {
        try { resolveCopy(track).also { if (key(track) in failed.value) { failed.value = failed.value - key(track); save() } } }
        catch (e: Exception) { if (e !is CancellationException) { failed.value = failed.value + key(track); save() }; throw e }
    }

    private fun resolveCopy(track: SharedTrack): Song {
        val library = librarySongs()
        chosen[key(track)]?.let { id -> library.firstOrNull { it.id == id }?.let { return it } }
        fun same(title: String, artist: String, duration: Long) = SearchMatch.fold(title) == SearchMatch.fold(track.title) && SearchMatch.fold(artist) == SearchMatch.fold(track.artist) && (track.durationMs == 0L || kotlin.math.abs(duration - track.durationMs) < 5000)
        library.firstOrNull { same(it.title, it.artist, it.durationMs) }?.let { return it }
        error("“${track.title}” isn't on this computer.")
    }

    companion object {
        fun key(track: SharedTrack) = "${track.recordingKey}|${track.durationMs}"
    }
}
