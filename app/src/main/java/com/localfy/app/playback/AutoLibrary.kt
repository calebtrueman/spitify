package com.localfy.app.playback

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaConstants
import com.localfy.app.LocalfyApp
import com.localfy.app.data.Song
import com.localfy.app.data.SmartCollection
import com.localfy.app.data.podcast.KIND_AUDIOBOOK
import com.localfy.app.data.podcast.KIND_PODCAST
import com.localfy.app.data.podcast.resumeKey
import com.localfy.app.data.podcast.toSong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.Normalizer

/**
 * The browse tree Android Auto (and Android Automotive, Assistant, Wear, etc.) sees.
 *
 *   root ─ For you ─ Shuffle all · Recently played · On repeat · Daily mixes · All Songs · Recently added
 *        ├ Library ─ Playlists · Albums · Artists · Songs · Genres
 *        ├ Podcasts ─ shows → episodes
 *        └ Books ─ books → chapters
 *
 * Playable items are "<parent>/<songId>" (plus "#<n>" for the n-th repeat of a song in the same
 * list) so a tap can queue the surrounding album/playlist (expanded in [expand]); the queue itself
 * always uses plain song ids like the phone UI.
 */
class AutoLibrary(private val context: Context) {
    private val app get() = context.applicationContext as LocalfyApp

    /** How many tabs the connected car shows (its root hint); extra root children would be hidden by the car anyway. */
    @Volatile var rootChildrenLimit: Int = 4

    // ---------- tree ----------

    fun root(): MediaItem = folder(ROOT, "Spitify", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)

    suspend fun children(parentId: String): List<MediaItem> {
        awaitLibrary()
        val lib = app.library.library.value
        val smart = app.library.smart.value
        fun smartFolder(kind: SmartCollection.Kind, title: String, grid: Boolean) =
            smart[kind]?.songs?.filter { it.inCar }?.takeIf { it.isNotEmpty() }?.let { folder("smart:${kind.name}", title, MediaMetadata.MEDIA_TYPE_PLAYLIST, it.first(), "${it.size} songs", grid = grid) }
        return when {
            parentId == ROOT -> listOf(
                folder(TAB_HOME, "For you", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                folder(TAB_LIBRARY, "Library", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                folder(TAB_PODCASTS, "Podcasts", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS),
                folder(TAB_BOOKS, "Books", MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS),
            ).take(rootChildrenLimit.coerceAtLeast(1))
            // "Recent" root (resumption hint): just the song you were last listening to.
            parentId == RECENT -> resumption()?.let { r ->
                r.items.getOrNull(r.startIndex)?.mediaId?.toLongOrNull()?.let(app::resolve)?.let { listOf(playable(RECENT, it, 0)) }
            }.orEmpty()
            parentId == TAB_HOME -> {
                // Daily mixes come from the taste engine a moment after a cold start.
                if (app.library.mixes.value.isEmpty()) withTimeoutOrNull(3_000) { app.library.mixes.first { it.isNotEmpty() } }
                buildList {
                    val all = lib.songs.count { it.inCar }
                    if (all > 0) add(action(SHUFFLE_ALL, "Shuffle all", "$all songs"))
                    smartFolder(SmartCollection.Kind.RecentlyPlayed, "Recently played", grid = true)?.let(::add)
                    smartFolder(SmartCollection.Kind.MostPlayed, "On repeat", grid = true)?.let(::add)
                    app.library.mixes.value.forEach { m ->
                        val songs = m.songs.filter { it.inCar }
                        if (songs.isNotEmpty()) add(folder("mix:${m.key}", m.title, MediaMetadata.MEDIA_TYPE_PLAYLIST, m.cover.takeIf { it.inCar } ?: songs.first(), m.description, grid = true))
                    }
                    smartFolder(SmartCollection.Kind.AllSongs, "All Songs", grid = true)?.let(::add)
                    smartFolder(SmartCollection.Kind.RecentlyAdded, "Recently added", grid = true)?.let(::add)
                }
            }
            parentId == TAB_LIBRARY -> listOf(
                folder(LIB_PLAYLISTS, "Playlists", MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                folder(LIB_ALBUMS, "Albums", MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS, childGrid = true),
                folder(LIB_ARTISTS, "Artists", MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS, childGrid = true),
                folder(LIB_SONGS, "Songs", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                folder(LIB_GENRES, "Genres", MediaMetadata.MEDIA_TYPE_FOLDER_GENRES),
            )
            parentId == LIB_PLAYLISTS -> buildList {
                smartFolder(SmartCollection.Kind.AllSongs, "All Songs", grid = false)?.let(::add)
                app.library.playlists.value.forEach { p ->
                    val songs = p.songs.filter { it.inCar }
                    if (songs.isNotEmpty()) add(folder("playlist:${p.id}", p.name, MediaMetadata.MEDIA_TYPE_PLAYLIST, songs.first(), "${songs.size} songs"))
                }
            }
            parentId == LIB_ALBUMS -> lib.albums.mapNotNull { a -> a.songs.firstOrNull { it.inCar }?.let { cover -> folder("album:${a.id}", a.title, MediaMetadata.MEDIA_TYPE_ALBUM, cover, a.artist) } }
            parentId == LIB_ARTISTS -> lib.artists.mapNotNull { a ->
                val songs = a.songs.filter { it.inCar }
                if (songs.isEmpty()) null else folder("artist:${a.name}", a.name, MediaMetadata.MEDIA_TYPE_ARTIST, a.ownCover?.takeIf { it.inCar } ?: songs.first(), "${songs.size} songs")
            }
            parentId == LIB_GENRES -> lib.genres.mapNotNull { g ->
                val songs = g.songs.filter { it.inCar }
                if (songs.isEmpty()) null else folder("genre:${g.name}", g.name, MediaMetadata.MEDIA_TYPE_GENRE, songs.first(), "${songs.size} songs")
            }
            parentId == TAB_PODCASTS -> buildList {
                app.podcasts.shows.value.filter { it.podcast.kind == KIND_PODCAST && it.podcast.subscribedAt > 0L }.forEach { s ->
                    add(folder("show:${s.id}", s.podcast.title, MediaMetadata.MEDIA_TYPE_PODCAST, null, s.podcast.author, artUrl = s.podcast.artworkUrl, grid = true))
                }
                if (app.library.localPodcasts.value.isNotEmpty()) add(folder(LOCAL_PODCASTS, "On this device", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS))
            }
            parentId == TAB_BOOKS -> buildList {
                app.podcasts.shows.value.filter { it.podcast.kind == KIND_AUDIOBOOK }.forEach { s ->
                    add(folder("book:lv${s.id}", s.podcast.title, MediaMetadata.MEDIA_TYPE_AUDIO_BOOK, null, s.podcast.author, artUrl = s.podcast.artworkUrl, grid = true))
                }
                app.library.localBooks.value.groupBy { it.albumId }.forEach { (id, ch) ->
                    add(folder("book:lb$id", ch.first().album, MediaMetadata.MEDIA_TYPE_AUDIO_BOOK, ch.first(), ch.first().albumArtist, grid = true))
                }
            }
            else -> playables(parentId, songsFor(parentId))
        }
    }

    suspend fun item(id: String): MediaItem? {
        if (id == ROOT) return root()
        val ref = parse(id) ?: return null
        val songs = songsFor(ref.parent)
        return playables(ref.parent, songs).firstOrNull { it.mediaId == id }
    }

    /** Song lists behind every browsable node (also used to expand a tap into a queue). Only songs a car can play. */
    suspend fun songsFor(parent: String): List<Song> {
        awaitLibrary()
        val lib = app.library.library.value
        val (kind, arg) = parent.substringBefore(':') to parent.substringAfter(':', "")
        val songs = when (kind) {
            "smart" -> runCatching { app.library.smart.value[SmartCollection.Kind.valueOf(arg)]?.songs }.getOrNull().orEmpty()
            "mix" -> app.library.mixes.value.firstOrNull { it.key == arg }?.songs.orEmpty()
            "playlist" -> app.library.playlists.value.firstOrNull { it.id.toString() == arg }?.songs.orEmpty()
            "album" -> lib.albumById[arg.toLongOrNull()]?.songs.orEmpty()
            "artist" -> lib.artistByName[arg]?.songs.orEmpty()
            "genre" -> lib.genres.firstOrNull { it.name == arg }?.songs.orEmpty()
            "songs" -> lib.songs
            "show" -> app.podcasts.shows.value.firstOrNull { it.id.toString() == arg }?.let { s -> s.episodes.map { it.toSong(s.podcast) } }.orEmpty()
            "localpodcasts" -> app.library.localPodcasts.value
            "book" -> if (arg.startsWith("lv")) {
                app.podcasts.shows.value.firstOrNull { "lv${it.id}" == arg }?.let { s -> s.episodes.sortedBy { it.position }.map { it.toSong(s.podcast) } }.orEmpty()
            } else {
                app.library.localBooks.value.filter { "lb${it.albumId}" == arg }
                    .sortedWith(compareBy<Song>({ it.disc }, { it.track }).thenBy { it.fileName })
            }
            "search" -> search(arg)
            else -> emptyList()
        }
        return songs.filter { it.inCar }
    }

    /** What the "Playing from" line and the car's queue title show for a browse node. */
    private fun titleFor(parent: String): String? {
        val lib = app.library.library.value
        val (kind, arg) = parent.substringBefore(':') to parent.substringAfter(':', "")
        return when (kind) {
            "smart" -> runCatching { SmartCollection.Kind.valueOf(arg).title }.getOrNull()
            "mix" -> app.library.mixes.value.firstOrNull { it.key == arg }?.title
            "playlist" -> app.library.playlists.value.firstOrNull { it.id.toString() == arg }?.name
            "album" -> lib.albumById[arg.toLongOrNull()]?.title
            "artist", "genre" -> arg
            "songs" -> "All Songs"
            "show" -> app.podcasts.shows.value.firstOrNull { it.id.toString() == arg }?.podcast?.title
            "localpodcasts" -> "Podcasts"
            "book" -> null
            "search" -> "Search: $arg"
            else -> null
        }
    }

    // ---------- playback requests ----------

    /**
     * A queue built for a car / voice / other controller request. [songs] is the collection in its
     * natural order (null when the request already was a plain queue, e.g. from the phone UI).
     */
    class Request(
        val items: List<MediaItem>,
        val startIndex: Int,
        val startPositionMs: Long,
        val songs: List<Song>? = null,
        val shuffled: Boolean = false,
        val source: String? = null,
    )

    class NothingToPlay(message: String) : Exception(message)

    /** Turns what a car/voice controller asked for into a real queue (+ start index/position). */
    suspend fun expand(items: List<MediaItem>, startIndex: Int, startPositionMs: Long, shuffleOn: Boolean): Request {
        val first = items.firstOrNull() ?: throw NothingToPlay("Nothing to play")
        // Voice: "play <query> on Spitify" (empty query = just play something).
        first.requestMetadata.searchQuery?.let { q ->
            awaitLibrary()
            val request = voiceRequest(q, first.requestMetadata.extras)
            if (request.empty) resumption()?.let { return it }
            val selected = voice(request)
            if (selected.songs.isEmpty()) throw NothingToPlay(if (request.empty) "Your Spitify library is empty" else "Nothing in your Spitify library matches “${q.ifBlank { request.title ?: request.artist ?: request.album ?: "" }}”")
            val spoken = selected.songs.first().isPodcast
            val songs = if (spoken && !selected.songs.first().isAudiobook) selected.songs.take(1) else selected.songs
            val position = if (spoken) app.podcasts.resumePosition(songs.first().resumeKey) else 0L
            val shuffle = !spoken && songs.size > 1 && (request.empty || shuffleOn)
            val ordered = when {
                !shuffle -> songs
                request.empty -> songs.shuffled()
                else -> listOf(songs.first()) + songs.drop(1).shuffled()
            }
            return Request(ordered.map { it.toMediaItem() }, 0, position, songs, shuffle, selected.source)
        }
        if (first.mediaId == SHUFFLE_ALL) {
            awaitLibrary()
            val songs = app.library.library.value.songs.filter { it.inCar }
            if (songs.isEmpty()) throw NothingToPlay("Your Spitify library is empty")
            return Request(songs.shuffled().map { it.toMediaItem() }, 0, 0, songs, shuffled = true, source = "All Songs")
        }
        val ref = parse(first.mediaId)
        if (items.size == 1 && ref != null) {
            if (ref.parent == RECENT) return resumption() ?: throw NothingToPlay("Nothing to resume")
            var songs = songsFor(ref.parent)
            var idx = indexOf(songs, ref)
            if (idx < 0) {
                // The list changed since the car loaded it (e.g. a rescan): still play the song that was tapped.
                val song = app.resolve(ref.songId)?.takeIf { it.inCar } ?: throw NothingToPlay("This song is no longer in your library")
                songs = listOf(song); idx = 0
            }
            val picked = songs[idx]
            // Search results mix music and spoken word; queue only the same kind as the tapped item.
            if (ref.parent.startsWith("search:")) {
                songs = songs.filter { it.isPodcast == picked.isPodcast }
                idx = songs.indexOf(picked)
            }
            val source = titleFor(ref.parent)
            return when {
                // Podcasts: just that episode, from where you left off.
                picked.isPodcast && !picked.isAudiobook -> Request(listOf(picked.toMediaItem()), 0, app.podcasts.resumePosition(picked.resumeKey), listOf(picked), false, picked.album)
                // Books: that chapter onward, resumed.
                picked.isAudiobook -> Request(songs.map { it.toMediaItem() }, idx, app.podcasts.resumePosition(picked.resumeKey), songs, false, source ?: picked.album)
                // Music with shuffle on: the tapped song first, then the rest shuffled (like the phone).
                shuffleOn && songs.size > 1 -> Request((listOf(picked) + songs.filterIndexed { i, _ -> i != idx }.shuffled()).map { it.toMediaItem() }, 0, 0, songs, true, source)
                // Music: the whole album/playlist from the tapped song.
                else -> Request(songs.map { it.toMediaItem() }, idx, 0, songs, false, source)
            }
        }
        // Several items, or plain song ids (our own UI sends complete queues). Items from other
        // controllers may carry only an id: give each its real file and details.
        val external = items.any { parse(it.mediaId) != null }
        val resolved = items.mapNotNull { item ->
            val ref2 = parse(item.mediaId)
            when {
                ref2 != null -> app.resolve(ref2.songId)?.takeIf { it.inCar }?.toMediaItem()
                else -> item
            }
        }
        if (resolved.isEmpty()) throw NothingToPlay("Nothing to play")
        return Request(resolved, if (external) 0 else startIndex, if (external) 0 else startPositionMs,
            songs = if (external) resolved.mapNotNull { songId(it.mediaId)?.let(app::resolve) } else null)
    }

    /** Last queue, for "resume" when the car connects / the play button is pressed cold. */
    suspend fun resumption(): Request? {
        awaitLibrary()
        val prefs = context.getSharedPreferences(PlayerPrefs.FILE, Context.MODE_PRIVATE)
        val saved = prefs.getString("queue", null)?.split(',').orEmpty()
        val ids = saved.mapNotNull { it.toLongOrNull() }
        if (ids.isEmpty()) return null
        if (ids.any { it < 0 && app.resolve(it) == null }) withTimeoutOrNull(3_000) { app.podcasts.episodeSongs.first { it.isNotEmpty() } }
        val manual = prefs.getString("manual_queue_indices", null)?.split(',')?.mapNotNull { it.toIntOrNull() }.orEmpty().toSet()
        val autoplay = prefs.getString("autoplay_indices", null)?.split(',')?.mapNotNull { it.toIntOrNull() }.orEmpty().toSet()
        // Songs that are gone (deleted files, streams) drop out; start on the saved song or the next that exists.
        val restored = QueueOrder.restore(saved, prefs.getInt("index", 0)) { id -> app.resolve(id)?.takeIf { it.inCar } } ?: return null
        val items = restored.items.map { (i, song) ->
            song.toMediaItem().let { if (i in manual) it.asManualQueueItem() else if (i in autoplay) it.asAutoplayItem() else it }
        }
        return Request(items, restored.startIndex, if (restored.keepPosition) prefs.getLong("position", 0) else 0L)
    }

    // ---------- search ----------

    suspend fun voice(request: VoiceRequest): VoiceSelection {
        awaitLibrary()
        app.podcasts.start()
        val music = app.library.library.value.songs.filter { it.inCar }
        val playlists = app.library.playlists.value.map { it.name to it.songs.filter { s -> s.inCar } } +
            listOf("All songs" to music)
        val shows = app.podcasts.shows.value.filter { it.podcast.subscribedAt > 0 || it.podcast.kind == KIND_AUDIOBOOK }.map { show ->
            show.podcast.title to show.episodes.sortedWith(compareBy({ if (show.podcast.kind == KIND_AUDIOBOOK) it.position else 0 }, { -it.pubDate })).map { it.toSong(show.podcast) }
        } + (app.library.localBooks.value + app.library.localPodcasts.value).groupBy { it.album }.map { (name, songs) ->
            name to songs.sortedWith(compareBy({ it.disc }, { it.track }))
        }
        // Matching normalises every title; on a big library that would freeze the main thread (and the car).
        return withContext(Dispatchers.Default) { VoiceSearch.select(request, music, playlists, shows) }
    }

    suspend fun search(query: String): List<Song> {
        awaitLibrary()
        val words = fold(query).split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        val all = app.library.library.value.songs + app.library.localBooks.value + app.library.localPodcasts.value + app.podcasts.episodeSongs.value.values
        fun score(s: Song): Int {
            val title = fold(s.title); val artist = fold(s.artist); val album = fold(s.album)
            val hay = "$title $artist $album"
            if (!words.all { hay.contains(it) }) return -1
            return (if (words.all { artist.contains(it) }) 3 else 0) + (if (words.all { title.contains(it) }) 2 else 0) + (if (words.all { album.contains(it) }) 1 else 0)
        }
        return withContext(Dispatchers.Default) {
            all.filter { it.inCar }.map { it to score(it) }.filter { it.second >= 0 }.sortedByDescending { it.second }.map { it.first }.take(100)
        }
    }

    fun searchResults(query: String, songs: List<Song>): List<MediaItem> = playables("search:$query", songs)

    // ---------- item builders ----------

    private fun folder(
        id: String, title: String, type: Int, cover: Song? = null, subtitle: String? = null,
        artUrl: String? = null, grid: Boolean = false, childGrid: Boolean = false,
    ): MediaItem {
        val extras = Bundle().apply {
            if (childGrid) putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
            if (grid) putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
        }
        val art = artUrl?.let { ArtProvider.remote(context, it) } ?: cover?.let { ArtProvider.uriFor(context, it) }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setArtworkUri(art)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(type)
                    .setExtras(extras)
                    .build(),
            )
            .build()
    }

    private fun action(id: String, title: String, subtitle: String) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle).setIsBrowsable(false).setIsPlayable(true)
                .setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST).build(),
        )
        .build()

    /** Playable rows for a list; a song listed twice gets its own id each time, so the car can tell them apart. */
    private fun playables(parent: String, songs: List<Song>): List<MediaItem> {
        val seen = HashMap<Long, Int>()
        return songs.map { song ->
            val n = seen.merge(song.id, 1, Int::plus)!! - 1
            playable(parent, song, n)
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun playable(parent: String, song: Song, occurrence: Int): MediaItem {
        val base = song.toMediaItem()
        val extras = Bundle()
        if (song.isPodcast) {
            app.podcasts.resume.value[song.resumeKey].let { r ->
                val status = when {
                    r == null -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
                    r.played -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
                    else -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
                }
                extras.putInt(MediaConstants.EXTRAS_KEY_COMPLETION_STATUS, status)
                if (r != null && !r.played && r.durationMs > 0) extras.putDouble(MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE, r.positionMs / r.durationMs.toDouble())
            }
        }
        return base.buildUpon()
            .setMediaId(playableId(parent, song.id, occurrence))
            .setMediaMetadata(
                base.mediaMetadata.buildUpon()
                    .setSubtitle(if (song.isPodcast) song.album else song.artist)
                    .setDurationMs(song.durationMs.takeIf { it > 0 })
                    .setExtras(extras)
                    .build(),
            )
            .build()
    }

    private fun indexOf(songs: List<Song>, ref: PlayableRef): Int {
        var seen = 0
        songs.forEachIndexed { i, s -> if (s.id == ref.songId) { if (seen == ref.occurrence) return i; seen++ } }
        // Fewer repeats than when the car loaded the list: fall back to the first one.
        return songs.indexOfFirst { it.id == ref.songId }
    }

    private suspend fun awaitLibrary() {
        app.library.ensureStarted()
        if (!hasAudioPermission(context)) return
        // The first scan of a big library can take a while on a cold start from the car.
        withTimeoutOrNull(20_000) { app.library.loaded.first { it } }
        withTimeoutOrNull(3_000) { app.library.library.first { !it.isEmpty } }
    }

    private fun fold(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "").lowercase()

    data class PlayableRef(val parent: String, val songId: Long, val occurrence: Int)

    companion object {
        fun voiceRequest(query: String, extras: Bundle?) = VoiceRequest(
            query, extras?.getString(android.provider.MediaStore.EXTRA_MEDIA_TITLE),
            extras?.getString(android.provider.MediaStore.EXTRA_MEDIA_ARTIST),
            extras?.getString(android.provider.MediaStore.EXTRA_MEDIA_ALBUM),
            extras?.getString(android.provider.MediaStore.EXTRA_MEDIA_GENRE),
            extras?.getString(android.provider.MediaStore.EXTRA_MEDIA_PLAYLIST),
        )

        /** Spitify can only show your library in the car once music access was granted on the phone. */
        fun hasAudioPermission(context: Context): Boolean =
            context.checkSelfPermission(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

        /** Songs the car can play: supported formats from the library (no online streams). */
        val Song.inCar: Boolean get() = playable && !isStream

        fun playableId(parent: String, songId: Long, occurrence: Int = 0) = "$parent/$songId" + if (occurrence > 0) "#$occurrence" else ""

        /** "<parent>/<songId>[#n]" → its parts; null for folders, actions and plain queue ids. */
        fun parse(mediaId: String): PlayableRef? {
            val slash = mediaId.lastIndexOf('/')
            if (slash <= 0) return null
            val tail = mediaId.substring(slash + 1)
            val id = tail.substringBefore('#').toLongOrNull() ?: return null
            val n = if ('#' in tail) tail.substringAfter('#').toIntOrNull() ?: return null else 0
            return PlayableRef(mediaId.substring(0, slash), id, n)
        }

        /** The song id behind any media id the session may receive (plain queue id or a car browse id). */
        fun songId(mediaId: String): Long? = mediaId.toLongOrNull() ?: parse(mediaId)?.songId

        const val ROOT = "root"
        const val RECENT = "recent"
        const val TAB_HOME = "tab:home"
        const val TAB_LIBRARY = "tab:library"
        const val TAB_PODCASTS = "tab:podcasts"
        const val TAB_BOOKS = "tab:books"
        const val LIB_PLAYLISTS = "lib:playlists"
        const val LIB_ALBUMS = "lib:albums"
        const val LIB_ARTISTS = "lib:artists"
        const val LIB_SONGS = "songs:all"
        const val LIB_GENRES = "lib:genres"
        const val LOCAL_PODCASTS = "localpodcasts:"
        const val SHUFFLE_ALL = "action:shuffle_all"
    }
}
