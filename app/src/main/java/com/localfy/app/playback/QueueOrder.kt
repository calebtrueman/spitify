package com.localfy.app.playback

import kotlin.math.abs

/**
 * The queue arithmetic behind [PlayerConnection], free of Media3 so it can be unit tested.
 * Positions are indices into the player's real item list; "manual" items were added with
 * Play next / Add to queue, "autoplay" items were picked by autoplay.
 */
internal object QueueOrder {
    /** Stands in for an item whose media id isn't a song id, so every other index still lines up with the player. */
    const val UNKNOWN_ID = Long.MIN_VALUE

    /** Song ids in player order. */
    fun ids(mediaIds: List<String>): List<Long> = mediaIds.map { it.toLongOrNull() ?: UNKNOWN_ID }

    /**
     * Where "Add to queue" goes: after the songs you added earlier (Play next and Add to queue items
     * right after the playing one), ahead of the rest of the list and autoplay.
     */
    fun addToQueueIndex(current: Int, manual: List<Boolean>): Int =
        ((current + 1 until manual.size).lastOrNull { manual[it] } ?: current) + 1

    /** Where more songs of the list that's playing go: after everything except autoplay picks. */
    fun appendFromSourceIndex(current: Int, autoplay: List<Boolean>): Int =
        (current + 1 until autoplay.size).firstOrNull { autoplay[it] } ?: autoplay.size

    /**
     * The player index the UI meant. A row remembers the index it was drawn with; if the queue moved
     * since (older history trimmed, a song removed) the nearest copy of the same song is used, and
     * null means it's gone.
     */
    fun locate(ids: List<Long>, index: Int, id: Long?): Int? {
        if (id == null) return index.takeIf { it in ids.indices }
        if (ids.getOrNull(index) == id) return index
        return ids.indices.filter { ids[it] == id }.minByOrNull { abs(it - index) }
    }

    data class Restored<T>(
        /** (saved position, item) for the items that still exist, in order. */
        val items: List<Pair<Int, T>>,
        /** Index into [items] to start at. */
        val startIndex: Int,
        /** False when the saved song is gone and another one starts: its saved position doesn't apply. */
        val keepPosition: Boolean,
    )

    /**
     * The saved queue with songs that no longer exist (deleted files, removed online songs) left out.
     * Playback continues at the saved song, or at the next one that still exists.
     */
    fun <T : Any> restore(saved: List<String>, savedIndex: Int, resolve: (Long) -> T?): Restored<T>? {
        val items = saved.mapIndexedNotNull { i, raw -> raw.trim().toLongOrNull()?.let(resolve)?.let { i to it } }
        if (items.isEmpty()) return null
        val start = items.indexOfFirst { it.first >= savedIndex }.let { if (it < 0) items.lastIndex else it }
        return Restored(items, start, items[start].first == savedIndex)
    }

    /** What the shuffle button does to the queue: [before] and [after] are old indices placed around the playing item. */
    data class Reorder(val before: List<Int>, val after: List<Int>, val unshuffled: List<Long>?)

    /**
     * Shuffle rewrites the real queue around the playing item. Turning it on shuffles the list (songs
     * already heard included, like Spotify) after the songs you added, which stay next in their
     * order. Turning it off puts the list back in [unshuffled] order around the playing song. Songs you
     * added that already played, and autoplay picks, aren't part of the list and are dropped from it.
     */
    fun reorder(
        ids: List<Long>, current: Int, manual: Set<Int>, autoplay: Set<Int>, enable: Boolean,
        unshuffled: List<Long>?, shuffle: (List<Int>) -> List<Int> = { it.shuffled() },
    ): Reorder {
        val upcomingManual = (current + 1 until ids.size).filter { it in manual }
        fun inList(i: Int) = i !in manual && i !in autoplay
        val background = ids.indices.filter { it != current && inList(it) }
        if (enable) {
            return Reorder(emptyList(), upcomingManual + shuffle(background), ids.indices.filter(::inList).map(ids::get))
        }
        // Take one occurrence at a time: an album or playlist can repeat a song.
        val remaining = (if (inList(current)) background + current else background).toMutableList()
        val restored = unshuffled.orEmpty().mapNotNull { id ->
            val at = remaining.indexOfFirst { ids[it] == id }
            if (at < 0) null else remaining.removeAt(at)
        } + remaining
        val playing = restored.indexOf(current)
        return if (playing < 0) Reorder(emptyList(), upcomingManual + restored, null)
        else Reorder(restored.take(playing), upcomingManual + restored.drop(playing + 1), null)
    }
}
