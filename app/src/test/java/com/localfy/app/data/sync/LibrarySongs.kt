package com.localfy.app.data.sync

import com.localfy.app.data.social.SharedTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Test fixture: the stream-saving `songs` rules other platforms follow, kept to exercise the sync
 * engine's waiting/queued passes. The Android app itself has no catalogue (see AndroidLibrarySync.applySongs).
 *
 * The `songs` collection's rules (docs/library-sync.md, "Library songs"), apart from the platform so
 * they can be tested. Every song in another device's library shows up here: a local copy counts as
 * already there, otherwise the stream is added to the saved streams. Removals only ever take away a
 * saved stream; a file or download here is never touched, and its removal is not marked applied.
 * Incoming `savedTracks` (from 1.0.26) is applied the same way.
 *
 * A first link can bring thousands of songs. `sourceID` registers a stream without a search; the rest
 * are searched [searches] at a time, at most [perPass] per call (the rest wait for the next pass, see
 * [waiting]), and a song whose search failed isn't searched again for [retryAfter].
 */
class LibrarySongs<S : Any>(
    private val shelf: Shelf<S>,
    private val clock: () -> Long,
    private val searches: Int = 4,
    private val perPass: Int = 40,
    private val retryAfter: Long = 60 * 60_000L,
) {
    /** What a search found: a local copy after all, or a stream to save. */
    sealed interface Found<out S> {
        data object Local : Found<Nothing>
        data class Stream<S>(val stream: S) : Found<S>
    }

    /** This device's library as the rules see it, taken once per [apply]: keys of local files and downloads, and saved streams by key. */
    class View<S>(val local: Set<String>, val saved: Map<String, List<S>>)

    interface Shelf<S> {
        suspend fun view(): View<S>
        /** The catalogue stream for [track]'s `sourceID`, registered without a search; null when it has none. */
        suspend fun byId(key: String, track: SharedTrack): S?
        /** Searches the catalogue (the shared-track resolver); null when nothing was found. */
        suspend fun search(key: String, track: SharedTrack): Found<S>?
        suspend fun save(streams: List<S>)
        suspend fun unsave(streams: List<S>)
    }

    private val tried = HashMap<String, Long>()
    private val deferred = HashSet<String>()

    /** True when [key] is waiting for its search (more songs came than one pass searches), as opposed to not found. */
    fun waiting(key: String): Boolean = synchronized(this) { key in deferred }

    /** Retry pressed, or the network came back: search these again now (null: all of them). */
    fun forget(keys: Collection<String>? = null) = synchronized(this) { if (keys == null) tried.clear() else tried.keys.removeAll(keys.toSet()) }

    /** Makes [changes] (of `songs` or `savedTracks`) true here; returns the ones done. The rest stay pending. */
    suspend fun apply(changes: List<SyncChange>): List<SyncChange> {
        if (changes.isEmpty()) return emptyList()
        val view = shelf.view()
        val done = ArrayList<SyncChange>()
        val save = ArrayList<S>(); val unsave = ArrayList<S>()
        val toSearch = ArrayList<Pair<SyncChange, SharedTrack>>()
        for (change in changes) {
            val key = change.key
            if (!change.present) {
                // A file is never deleted from another device: it stays, and the removal stays remembered (not applied).
                if (key in view.local) continue
                view.saved[key]?.let(unsave::addAll)
                done += change; continue
            }
            if (key in view.local || !view.saved[key].isNullOrEmpty()) { done += change; continue }
            val track = LibrarySync.track(change.value) ?: continue
            val stream = try { shelf.byId(key, track) } catch (e: Exception) { if (e is CancellationException) throw e; null }
            if (stream != null) { save += stream; done += change; continue }
            toSearch += change to track
        }
        val now = clock()
        val batch = synchronized(this) {
            deferred.removeAll(changes.map { it.key }.toSet())
            val due = toSearch.filter { (change, _) -> tried[change.key]?.let { now - it >= retryAfter } ?: true }
            due.drop(perPass).forEach { deferred += it.first.key }
            due.take(perPass).onEach { tried[it.first.key] = now }
        }
        val limit = Semaphore(searches)
        val found = coroutineScope {
            batch.map { (change, track) ->
                async {
                    val result = limit.withPermit { try { shelf.search(change.key, track) } catch (e: Exception) { if (e is CancellationException) throw e; null } }
                    change to result
                }
            }.awaitAll()
        }
        found.forEach { (change, result) ->
            when (result) {
                null -> {}
                is Found.Local -> done += change
                is Found.Stream -> { save += result.stream; done += change }
            }
            if (result != null) synchronized(this) { tried.remove(change.key) }
        }
        if (unsave.isNotEmpty()) shelf.unsave(unsave)
        if (save.isNotEmpty()) shelf.save(save.distinct())
        return done
    }
}
