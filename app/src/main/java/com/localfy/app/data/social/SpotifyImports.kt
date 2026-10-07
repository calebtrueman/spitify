package com.localfy.app.data.social

import com.localfy.app.LocalfyApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * "Add from Spotify" on this phone: the playlist becomes an ordinary library playlist (Room), which
 * library sync then shares like any other. Matching and downloads run off the main thread; imports
 * live in the app scope, so leaving the screen doesn't stop one.
 */
class SpotifyImports(private val app: LocalfyApp) {
    private val prefs by lazy { app.getSharedPreferences("spotify_imports", 0) }
    private val db get() = app.database

    /** One import's progress, by the Spotify link. */
    data class Status(val name: String, val done: Int, val total: Int, val result: SpotifyImporter.Result? = null, val error: String? = null) {
        val running get() = result == null && error == null
        val message: String get() = when {
            error != null -> error
            result != null -> "Added “$name” to Your Library." + when (result.missing) {
                0 -> ""
                1 -> " 1 song couldn't be found."
                else -> " ${result.missing} songs couldn't be found."
            }
            done == 0 && total > 0 -> "Matching songs…"
            else -> "Matching $done of $total…"
        }
    }

    private val _status = MutableStateFlow<Map<String, Status>>(emptyMap())
    val status = _status.asStateFlow()

    private val host = object : SpotifyImporter.Host {
        override suspend fun resolve(track: SharedTrack): Long? = try { PlaylistMatches.resolve(track, app).id }
            catch (e: Exception) { if (e is CancellationException) throw e; null }

        override suspend fun existing(sourceURL: String): Long? = withContext(Dispatchers.IO) {
            playlistFor(sourceURL)?.takeIf { db.playlists().playlist(it) != null }
        }

        override suspend fun remember(sourceURL: String, playlistId: Long) = withContext(Dispatchers.IO) {
            synchronized(this@SpotifyImports) {
                val map = links().put(key(sourceURL), playlistId)
                prefs.edit().putString("links", map.toString()).apply()
            }
        }

        override suspend fun create(name: String): Long = app.library.createPlaylist(name.take(200))

        override suspend fun rename(playlistId: Long, name: String) {
            if (db.playlists().playlist(playlistId)?.name != name.take(200)) db.playlists().rename(playlistId, name.take(200), System.currentTimeMillis())
        }

        override suspend fun setSongs(playlistId: Long, songIds: List<Long>) {
            // A stream in a playlist is in the library too, as when you add one by hand.
            val streams = withContext(Dispatchers.Default) { songIds.filter { it < 0 }.distinct().mapNotNull { id -> app.musicStreams.lookup(id)?.let(app.musicStreams::track) } }
            if (streams.isNotEmpty()) withContext(Dispatchers.IO) { app.musicStreams.save(streams) }
            val current = db.playlists().entries(playlistId).map { it.songId }
            if (current != songIds) db.playlists().reorder(playlistId, songIds, System.currentTimeMillis())
        }

        override suspend fun setCover(playlistId: Long, image: String?) {
            image?.takeIf(SocialRules::publicURL) ?: return
            val bytes = withContext(Dispatchers.IO) { runCatching { java.net.URL(image).openStream().use { it.readNBytes(4_000_000) } }.getOrNull() } ?: return
            app.library.setPlaylistCoverBytes(playlistId, bytes)
        }

        override fun sharedWithFriends(playlist: SharedPlaylist) = !app.social.state.recipients[playlist.key].isNullOrEmpty()

        override suspend fun removeShared(playlist: SharedPlaylist) = withContext(Dispatchers.Main.immediate) { app.social.remove(playlist) }
    }

    private val importer = SpotifyImporter(host)

    private fun key(sourceURL: String) = SpotifyPlaylists.playlistID(sourceURL) ?: sourceURL.trim()
    private fun links(): JSONObject = runCatching { JSONObject(prefs.getString("links", "{}")!!) }.getOrElse { JSONObject() }

    /** The library playlist made from this Spotify link, if any (it may have been deleted since). */
    fun playlistFor(sourceURL: String): Long? = synchronized(this) { links().optLong(key(sourceURL), 0L).takeIf { it != 0L } }

    /** Imports [playlist] (a Spotify preview), or updates the playlist made from the same link. */
    fun start(playlist: SharedPlaylist) {
        val source = playlist.sourceURL ?: playlist.key
        if (_status.value[source]?.running == true) return
        _status.update { it + (source to Status(playlist.name, 0, playlist.tracks.size)) }
        app.appScope.launch {
            try {
                // Songs that failed to match before are searched again.
                PlaylistMatches.forget(playlist.tracks, app)
                val result = importer.import(playlist) { done, total -> _status.update { it + (source to Status(playlist.name, done, total)) } }
                _status.update { it + (source to Status(playlist.name, result.total, result.total, result)) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _status.update { it + (source to Status(playlist.name, 0, playlist.tracks.size, error = e.message ?: "Couldn't add this playlist.")) }
            }
        }
    }

    /**
     * Once: Spotify imports that older versions kept as shared playlists (yours, private, no editors)
     * become library playlists, and the shared copies are removed. Waits for the library and a network.
     */
    fun migrateOnce() {
        app.appScope.launch {
            if (withContext(Dispatchers.IO) { prefs.getBoolean("migrated", false) }) return@launch
            withTimeoutOrNull(120_000) { app.library.loaded.first { it } } ?: return@launch
            val me = app.social.publicKey
            val candidates = importer.candidates(app.social.state.playlists.values.toList(), me)
            if (candidates.isNotEmpty()) {
                // Matching offline would drop every song that isn't on this phone.
                while (!online()) delay(30_000)
                // The library's songs are in (or there are none), so local copies are found.
                withTimeoutOrNull(60_000) { app.library.library.first { lib -> app.library.rawSongs.value.isEmpty() || lib.songs.isNotEmpty() } }
                try {
                    PlaylistMatches.forget(candidates.flatMap { it.tracks }, app)
                    importer.migrate(candidates, me)
                } catch (e: Exception) { if (e is CancellationException) throw e; return@launch }
            }
            withContext(Dispatchers.IO) { prefs.edit().putBoolean("migrated", true).apply() }
        }
    }

    private fun online() = runCatching { app.getSystemService(android.net.ConnectivityManager::class.java)?.activeNetwork != null }.getOrDefault(true)
}
