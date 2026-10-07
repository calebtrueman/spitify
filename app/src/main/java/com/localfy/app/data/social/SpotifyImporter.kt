package com.localfy.app.data.social

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

/**
 * "Add from Spotify" rules, apart from the platform so they can be tested. A Spotify playlist is only
 * a list of songs: importing it makes (or updates) an ordinary library playlist with its name and
 * cover, holding the songs that matched here in Spotify's order. It is never a shared playlist.
 */
class SpotifyImporter(private val host: Host, private val concurrency: Int = 4) {
    interface Host {
        /** The local song id for [track] (a local copy, else a catalogue stream); null when nothing matched. */
        suspend fun resolve(track: SharedTrack): Long?
        /** The library playlist made from [sourceURL] before, if it still exists. */
        suspend fun existing(sourceURL: String): Long?
        suspend fun remember(sourceURL: String, playlistId: Long)
        suspend fun create(name: String): Long
        suspend fun rename(playlistId: Long, name: String)
        /** Replaces the playlist's songs with [songIds], in this order. */
        suspend fun setSongs(playlistId: Long, songIds: List<Long>)
        /** Downloads [image] into the playlist cover; nothing when null. */
        suspend fun setCover(playlistId: Long, image: String?)
        /** True when this shared playlist went to friends: it can't be quietly turned into a private one. */
        fun sharedWithFriends(playlist: SharedPlaylist): Boolean = false
        suspend fun removeShared(playlist: SharedPlaylist)
    }

    data class Result(val playlistId: Long, val added: Int, val missing: Int, val total: Int)

    /** Matches [playlist]'s songs [concurrency] at a time and saves them as a library playlist; [progress] gets (done, total). */
    suspend fun import(playlist: SharedPlaylist, progress: (Int, Int) -> Unit = { _, _ -> }): Result {
        val tracks = playlist.tracks
        val total = tracks.size
        progress(0, total)
        val limit = Semaphore(concurrency)
        val done = AtomicInteger()
        val ids = coroutineScope {
            tracks.map { track ->
                async {
                    val id = limit.withPermit { try { host.resolve(track) } catch (e: Exception) { if (e is CancellationException) throw e; null } }
                    progress(done.incrementAndGet(), total)
                    id
                }
            }.awaitAll()
        }
        val source = playlist.sourceURL
        val name = playlist.name.trim().ifEmpty { "Spotify playlist" }
        val id = source?.let { host.existing(it) }?.also { host.rename(it, name) } ?: host.create(name)
        source?.let { host.remember(it, id) }
        val songs = ids.filterNotNull()
        host.setSongs(id, songs)
        host.setCover(id, playlist.image)
        return Result(id, songs.size, total - songs.size, total)
    }

    /** Turns your own private Spotify imports, saved as shared playlists by older versions, into library playlists. */
    suspend fun migrate(playlists: Collection<SharedPlaylist>, me: String): List<Result> =
        candidates(playlists, me).map { playlist -> import(playlist).also { host.removeShared(playlist) } }

    fun candidates(playlists: Collection<SharedPlaylist>, me: String) = playlists.filter { migratable(it, me) && !host.sharedWithFriends(it) }

    companion object {
        fun spotifyURL(url: String?): Boolean = url != null && runCatching { URI(url.trim()).host?.lowercase() }.getOrNull().let { it == "open.spotify.com" || it == "spotify.link" }

        /** An import from Spotify that only you have: yours, no editors, not public. */
        fun migratable(playlist: SharedPlaylist, me: String) = playlist.owner == me && playlist.editors.isEmpty() && !playlist.isPublic &&
            playlist.kind == "playlist" && (spotifyURL(playlist.sourceURL) || playlist.sourceName == "Spotify" || playlist.id.startsWith("spotify-"))
    }
}
