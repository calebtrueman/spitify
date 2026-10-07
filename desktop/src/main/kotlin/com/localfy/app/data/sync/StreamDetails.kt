package com.localfy.app.data.sync

import com.localfy.app.data.music.Monochrome
import com.localfy.app.data.music.OnlineTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

/**
 * Full details for synced streams (docs/library-sync.md, "Full details for synced streams"). A song
 * from another device often arrives as just a catalogue id with its title and artist, so it shows as
 * "Unknown album" with no cover. [enrich] looks the full catalogue track up in the background (the
 * album by `releaseId`, remembered for the session so one lookup serves all its songs; else a search
 * matched by id) and hands it to [register], which merges it into the stream.
 *
 * At most four lookups run at a time; a track whose lookup failed isn't tried again for an hour.
 */
class StreamDetails(
    scope: CoroutineScope,
    /** Saves the full track (the app passes `MusicStreams.register`). [old] is the sparse copy it replaces. */
    private val register: suspend (old: OnlineTrack, full: OnlineTrack) -> Unit,
    private val album: suspend (String) -> List<OnlineTrack> = Monochrome::album,
    private val search: suspend (String) -> List<OnlineTrack> = Monochrome::search,
    private val now: () -> Long = System::currentTimeMillis,
    private val retryAfter: Long = RETRY_AFTER,
) {
    private val work = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.IO)
    private val slots = Semaphore(4)
    private val albums = ConcurrentHashMap<String, Deferred<List<OnlineTrack>?>>()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val running = ConcurrentHashMap.newKeySet<String>()
    /** Looked up this session (even if the catalogue had no cover either): not looked up again. */
    private val done = ConcurrentHashMap.newKeySet<String>()

    /** Starts a lookup for [track] when it lacks a cover or an album. Cheap to call often. */
    fun enrich(track: OnlineTrack?) {
        if (track == null || !needs(track) || track.id in done) return
        failedAt[track.id]?.let { if (now() - it < retryAfter) return }
        if (!running.add(track.id)) return
        work.launch {
            try {
                val full = lookup(track)
                if (full == null) failedAt[track.id] = now()
                else { register(track, full); done += track.id; failedAt.remove(track.id) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failedAt[track.id] = now()
            } finally { running.remove(track.id) }
        }
    }

    private suspend fun lookup(track: OnlineTrack): OnlineTrack? {
        track.releaseId.takeIf(Monochrome::validId)?.let { release ->
            albumTracks(release)?.firstOrNull { it.id == track.id }?.let { return it }
        }
        val found = try { slots.withPermit { search("${track.title} ${track.artist}") } } catch (e: Exception) { if (e is CancellationException) throw e; null }
        return found?.firstOrNull { it.id == track.id }
    }

    /** One lookup per album for the session; a failed one is forgotten so a later song can try again. */
    private suspend fun albumTracks(release: String): List<OnlineTrack>? {
        val task = albums.computeIfAbsent(release) {
            work.async(start = CoroutineStart.LAZY) {
                try { slots.withPermit { album(release) } } catch (e: Exception) { if (e is CancellationException) throw e; null }
            }
        }
        val result = task.await()
        if (result == null) albums.remove(release, task)
        return result
    }

    companion object {
        const val RETRY_AFTER = 3_600_000L

        /** A stream that lacks a cover or an album (only catalogue ids can be looked up). */
        fun needs(track: OnlineTrack) = Monochrome.validId(track.id) &&
            (track.artwork == null || track.album.isBlank() || track.album == "Unknown album")
    }
}
