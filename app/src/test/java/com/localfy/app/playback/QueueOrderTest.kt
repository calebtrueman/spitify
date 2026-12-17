package com.localfy.app.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The queue as a list of (id, kind) items, changed with the same arithmetic [PlayerConnection]
 * applies to the player, so whole scenarios (Play next twice, shuffle on and off, restart) can be checked.
 */
class QueueOrderTest {
    private enum class Kind { List, Manual, Autoplay }
    private data class Item(val id: Long, val kind: Kind = Kind.List)

    private class Queue(ids: List<Long>, var current: Int = 0) {
        val items = ids.map { Item(it) }.toMutableList()
        var unshuffled: List<Long>? = null
        val ids get() = items.map { it.id }
        val upNext get() = items.drop(current + 1).map { it.id }

        fun playNext(vararg ids: Long) { items.addAll(current + 1, ids.map { Item(it, Kind.Manual) }) }
        fun addToQueue(vararg ids: Long) {
            items.addAll(QueueOrder.addToQueueIndex(current, items.map { it.kind == Kind.Manual }), ids.map { Item(it, Kind.Manual) })
        }
        fun appendFromSource(vararg ids: Long) {
            items.addAll(QueueOrder.appendFromSourceIndex(current, items.map { it.kind == Kind.Autoplay }), ids.map { Item(it) })
        }
        fun autoplay(vararg ids: Long) { items.addAll(ids.map { Item(it, Kind.Autoplay) }) }
        fun next() { current++ }
        /** Like toggleShuffle: autoplay picks after the playing song go first, then the list is rewritten around it. */
        fun shuffle(enable: Boolean, order: (List<Int>) -> List<Int> = { it.reversed() }) {
            for (i in items.lastIndex downTo current + 1) if (items[i].kind == Kind.Autoplay) items.removeAt(i)
            val plan = QueueOrder.reorder(ids, current, kindAt(Kind.Manual), kindAt(Kind.Autoplay), enable, unshuffled, order)
            val playing = items[current]
            val rebuilt = plan.before.map(items::get) + playing + plan.after.map(items::get)
            items.clear(); items += rebuilt
            current = plan.before.size
            unshuffled = plan.unshuffled
        }
        private fun kindAt(kind: Kind) = items.indices.filter { items[it].kind == kind }.toSet()
    }

    @Test fun playNextTwicePlaysTheLatestFirstAndBothBeforeQueuedSongs() {
        val q = Queue(listOf(1, 2, 3))
        q.addToQueue(10)
        q.playNext(20)
        q.playNext(21)
        assertEquals(listOf(21L, 20L, 10L, 2L, 3L), q.upNext)
    }

    @Test fun addToQueueKeepsTheOrderSongsWereAdded() {
        val q = Queue(listOf(1, 2, 3))
        q.addToQueue(10); q.addToQueue(11, 12); q.addToQueue(13)
        assertEquals(listOf(10L, 11L, 12L, 13L, 2L, 3L), q.upNext)
        // Once the added songs have played, new ones go straight after the playing song again.
        repeat(4) { q.next() }
        q.addToQueue(14)
        assertEquals(listOf(14L, 2L, 3L), q.upNext)
    }

    @Test fun addedSongsGoAheadOfAutoplayAndMoreOfTheListGoesBeforeAutoplay() {
        val q = Queue(listOf(1))
        q.autoplay(50, 51)
        q.addToQueue(10)
        q.appendFromSource(2)
        assertEquals(listOf(10L, 2L, 50L, 51L), q.upNext)
    }

    @Test fun shuffleKeepsAddedSongsNextAndOffRestoresTheList() {
        val q = Queue(listOf(1, 2, 3, 4, 5), current = 1)
        q.addToQueue(10, 11)
        q.shuffle(true)
        assertEquals(2L, q.items[q.current].id)
        // The songs you added stay next, in order; the list (heard songs too) is shuffled after them.
        assertEquals(listOf(10L, 11L), q.upNext.take(2))
        assertEquals(setOf(1L, 3L, 4L, 5L), q.upNext.drop(2).toSet())
        // Added while shuffled: still next.
        q.addToQueue(12)
        assertEquals(listOf(10L, 11L, 12L), q.upNext.take(3))
        q.shuffle(false)
        assertEquals(listOf(1L, 2L, 10L, 11L, 12L, 3L, 4L, 5L), q.ids)
        assertEquals(1, q.current)
        assertNull(q.unshuffled)
    }

    @Test fun shuffleOffAfterPlayingOnContinuesFromTheSongThatsPlaying() {
        val q = Queue(listOf(1, 2, 3, 4, 5))
        q.shuffle(true) // 1 | 5 4 3 2
        q.next(); q.next() // playing 4
        q.shuffle(false)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), q.ids)
        assertEquals(3, q.current)
    }

    @Test fun shuffleDropsHeardAutoplayAndHeardAddedSongs() {
        val q = Queue(listOf(1, 2))
        q.addToQueue(10)
        q.autoplay(50)
        repeat(3) { q.next() } // playing autoplay pick 50
        q.autoplay(51)
        q.shuffle(true)
        // 10 (added, heard) and 51 (autoplay) are gone; the list comes back after the playing pick.
        assertEquals(50L, q.items[q.current].id)
        assertEquals(setOf(1L, 2L), q.upNext.toSet())
        assertEquals(listOf(1L, 2L), q.unshuffled)
    }

    @Test fun shuffleOffWithRepeatedSongsKeepsEveryCopy() {
        val q = Queue(listOf(1, 2, 1, 3))
        q.shuffle(true)
        q.shuffle(false)
        assertEquals(listOf(1L, 2L, 1L, 3L), q.ids)
    }

    @Test fun restoreSkipsSongsThatAreGoneAndKeepsTheCurrentOne() {
        val known = setOf(1L, 3L, 4L)
        val saved = listOf("1", "2", "3", "x", "4")
        val r = QueueOrder.restore(saved, 2) { id -> id.takeIf { it in known } }!!
        assertEquals(listOf(0 to 1L, 2 to 3L, 4 to 4L), r.items)
        assertEquals(1, r.startIndex)
        assertTrue(r.keepPosition)
    }

    @Test fun restoreMovesOnWhenThePlayingSongIsGone() {
        val r = QueueOrder.restore(listOf("1", "2", "3"), 1) { id -> id.takeIf { it != 2L } }!!
        assertEquals(3L, r.items[r.startIndex].second)
        assertFalse(r.keepPosition)
        val last = QueueOrder.restore(listOf("1", "2", "3"), 2) { id -> id.takeIf { it != 3L } }!!
        assertEquals(2L, last.items[last.startIndex].second)
        assertNull(QueueOrder.restore(listOf("7"), 0) { null })
        assertNull(QueueOrder.restore(listOf(""), 0) { it })
    }

    @Test fun idsKeepTheirPlaceAndRowsFindTheirSongAfterTheQueueMoves() {
        val ids = QueueOrder.ids(listOf("5", "album/2", "6", "5"))
        assertEquals(listOf(5L, QueueOrder.UNKNOWN_ID, 6L, 5L), ids)
        assertEquals(2, QueueOrder.locate(ids, 2, 6L))
        // History was trimmed: the row drawn at 4 now sits at 2.
        assertEquals(2, QueueOrder.locate(ids, 4, 6L))
        // With two copies, the nearest one.
        assertEquals(3, QueueOrder.locate(ids, 3, 5L))
        assertEquals(0, QueueOrder.locate(ids, 1, 5L))
        assertNull(QueueOrder.locate(ids, 2, 9L))
        assertNull(QueueOrder.locate(ids, 9, null))
    }
}
