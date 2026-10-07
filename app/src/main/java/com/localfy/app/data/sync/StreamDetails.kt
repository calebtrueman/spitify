package com.localfy.app.data.sync

import com.localfy.app.data.music.Monochrome
import com.localfy.app.data.music.OnlineTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Full catalogue details for synced streams (docs/library-sync.md, "Full details for synced streams").
 * A song from another device often arrives as a bare catalogue id or file tags: this looks up its
 * album (one lookup per release for the session), else searches and takes the result with the same
 * id, and hands the full tracks to [register] in batches. At most [concurrency] lookups run at once,
 * streams that already have a cover and an album are skipped, and a failed lookup isn't repeated for
 * [retryAfter].
 */
class StreamDetails(
    private val catalogue: Catalogue,
    private val register: suspend (List<OnlineTrack>) -> Unit,
    private val clock: () -> Long,
    private val concurrency: Int = 4,
    private val retryAfter: Long = 60 * 60_000L,
    private val batch: Int = 40,
) {
    interface Catalogue {
        suspend fun album(releaseId: String): List<OnlineTrack>
        suspend fun search(query: String): List<OnlineTrack>
    }

    private val limit = Semaphore(concurrency)
    private val albums = HashMap<String, CompletableDeferred<List<OnlineTrack>?>>()
    private val failed = HashMap<String, Long>()
    private val working = HashSet<String>()

    /** True when [track] lacks a cover or an album. */
    fun sparse(track: OnlineTrack) = track.artwork.isNullOrBlank() || track.album.isBlank()

    /** Looks up the sparse ones of [tracks] and registers what was found; returns the full tracks. */
    suspend fun fill(tracks: Collection<OnlineTrack>): List<OnlineTrack> {
        val now = clock()
        val todo = synchronized(this) {
            tracks.filter { Monochrome.validId(it.id) && sparse(it) && it.id !in working && failed[it.id]?.let { at -> now - at >= retryAfter } != false }
                .distinctBy { it.id }.onEach { working += it.id }
        }
        val out = ArrayList<OnlineTrack>()
        try {
            for (chunk in todo.chunked(batch)) {
                val found = coroutineScope { chunk.map { track -> async { track.id to full(track) } }.awaitAll() }
                val full = found.mapNotNull { it.second }
                synchronized(this) {
                    found.forEach { (id, result) -> if (result == null) failed[id] = clock() else failed.remove(id) }
                    chunk.forEach { working -= it.id }
                }
                if (full.isNotEmpty()) { register(full); out += full }
            }
        } finally { synchronized(this) { todo.forEach { working -= it.id } } }
        return out
    }

    private suspend fun full(track: OnlineTrack): OnlineTrack? {
        track.releaseId.takeIf(Monochrome::validId)?.let { release ->
            album(release)?.firstOrNull { it.id == track.id }?.let { return it }
        }
        val query = "${track.title} ${track.artist}".trim()
        if (query.isEmpty()) return null
        return lookup { catalogue.search(query) }?.firstOrNull { it.id == track.id }
    }

    /** One lookup per release: songs of the same album wait for the first one's answer. */
    private suspend fun album(release: String): List<OnlineTrack>? {
        val (deferred, mine) = synchronized(this) {
            albums[release]?.let { it to false } ?: CompletableDeferred<List<OnlineTrack>?>().also { albums[release] = it }.let { it to true }
        }
        if (!mine) return deferred.await()
        val result = try { lookup { catalogue.album(release) } } catch (e: CancellationException) { synchronized(this) { albums.remove(release) }; deferred.complete(null); throw e }
        // Only a found album is remembered; a failed one is asked again later.
        if (result == null) synchronized(this) { albums.remove(release) }
        deferred.complete(result)
        return result
    }

    private suspend fun lookup(block: suspend () -> List<OnlineTrack>): List<OnlineTrack>? = limit.withPermit {
        try { block() } catch (e: Exception) { if (e is CancellationException) throw e; null }
    }
}
