package com.localfy.app.data.social

import com.localfy.app.data.LibraryRepository
import com.localfy.app.data.Song
import com.localfy.app.data.music.HttpGet
import com.localfy.app.desktop.AppPaths
import com.localfy.app.desktop.JsonStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * "Add from Spotify": Spotify only supplies the list of songs. The playlist is rebuilt as an ordinary
 * Spitify playlist in Your Library (so library sync carries it like any other), with Spotify's name
 * and cover; each Spotify track becomes the song [resolve] finds for it (a local copy, else a
 * catalogue stream), in Spotify's order. Tracks that can't be found are left out and counted.
 *
 * Importing the same Spotify playlist again updates the playlist it made before (Spotify link →
 * playlist id is remembered), rather than adding a second one.
 *
 * [migrate] converts the Spotify imports older versions kept as shared playlists.
 */
class SpotifyLibraryImport(
    private val scope: CoroutineScope,
    private val library: LibraryRepository,
    /** A playable song for a Spotify track (the app passes `playlistMatches.resolve`); throws when none is found. */
    private val resolve: suspend (SharedTrack) -> Song,
    /** Lets [resolve] search again for tracks it failed on before (a re-import tries them again). */
    private val forget: (List<SharedTrack>) -> Unit = {},
    /** Downloads a cover image to a temporary file (deleted after use); null when it can't be fetched. */
    private val downloadCover: suspend (String) -> File? = ::download,
    file: File = AppPaths.data("spotify_imports.json"),
) {
    /** One import's progress: [matched] of [total] tracks looked at; [result] once it's done. */
    data class Progress(val name: String, val matched: Int, val total: Int, val result: Result? = null, val error: String? = null) {
        val running get() = result == null && error == null
    }

    data class Result(val playlistId: Long, val added: Int, val missing: List<SharedTrack>, val updated: Boolean)

    private val store = JsonStore(file)
    /** Spotify link (or the import's id when it has none) → playlist id. */
    private val playlists = HashMap<String, Long>()
    @Volatile var migrated = false; private set
    private val jobs = HashMap<String, Job>()
    /** Two imports of one playlist at once (the migration and the user) must not make two playlists. */
    private val saving = Mutex()

    private val _progress = MutableStateFlow<Map<String, Progress>>(emptyMap())
    /** Imports by [sourceKey], running or finished this session. */
    val progress: StateFlow<Map<String, Progress>> = _progress.asStateFlow()

    init {
        store.readObject()?.let { o ->
            o.optJSONObject("playlists")?.let { p -> p.keys().forEach { k -> playlists[k] = p.optLong(k) } }
            migrated = o.optBoolean("migrated")
        }
    }

    private fun save() {
        val text = synchronized(playlists) { JSONObject().put("playlists", JSONObject(playlists as Map<*, *>)).put("migrated", migrated).toString() }
        store.save { text }
    }

    /** The library playlist made from this Spotify playlist, if it still exists. */
    fun playlistFor(playlist: SharedPlaylist): Long? {
        val id = synchronized(playlists) { playlists[sourceKey(playlist)] } ?: return null
        return id.takeIf { library.playlistDb.value.playlists.any { it.id == id } }
    }

    /** Starts [import] in the background (once at a time per playlist); follow it in [progress]. */
    fun start(playlist: SharedPlaylist) {
        val key = sourceKey(playlist)
        synchronized(jobs) {
            if (jobs[key]?.isActive == true) return
            _progress.update { it + (key to Progress(playlist.name, 0, playlist.tracks.size)) }
            jobs[key] = scope.launch {
                try { import(playlist) }
                catch (e: Exception) {
                    if (e is CancellationException) throw e
                    _progress.update { it + (key to Progress(playlist.name, 0, playlist.tracks.size, error = e.message ?: "This playlist couldn't be added.")) }
                }
            }
        }
    }

    /**
     * Rebuilds [playlist] as a library playlist: finds every track (four at a time), then saves the
     * found songs in Spotify's order with Spotify's name and cover. Re-importing updates the same one.
     */
    suspend fun import(playlist: SharedPlaylist): Result {
        val key = sourceKey(playlist)
        val total = playlist.tracks.size
        _progress.update { it + (key to Progress(playlist.name, 0, total)) }
        forget(playlist.tracks)
        val done = AtomicInteger()
        val slots = Semaphore(4)
        val songs: List<Song?> = coroutineScope {
            playlist.tracks.map { track ->
                async(Dispatchers.Default) {
                    val song = slots.withPermit {
                        try { resolve(track) } catch (e: Exception) { if (e is CancellationException) throw e; null }
                    }
                    val n = done.incrementAndGet()
                    _progress.update { it + (key to Progress(playlist.name, n, total)) }
                    song
                }
            }.awaitAll()
        }
        val ids = songs.mapNotNull { it?.id }
        val missing = playlist.tracks.filterIndexed { i, _ -> songs[i] == null }
        val name = playlist.name.trim().ifEmpty { "Spotify playlist" }
        val (id, existing) = saving.withLock {
            val existing = playlistFor(playlist)
            if (existing != null) { library.replacePlaylist(existing, name, ids); existing to existing }
            else library.createPlaylist(name, ids).also { synchronized(playlists) { playlists[key] = it }; save() } to null
        }
        val cover = playlist.image ?: playlist.tracks.firstNotNullOfOrNull { it.artwork }
        if (cover != null) {
            val file = try { downloadCover(cover) } catch (e: Exception) { if (e is CancellationException) throw e; null }
            if (file != null) try { library.setPlaylistCover(id, file) } finally { withContext(Dispatchers.IO) { file.delete() } }
        }
        val result = Result(id, ids.size, missing, existing != null)
        _progress.update { it + (key to Progress(playlist.name, total, total, result)) }
        return result
    }

    /**
     * Once: Spotify imports kept as shared playlists by older versions become library playlists, then
     * the shared copies are removed. Ones shared with friends (public, private recipients or editors)
     * are left as they are. [candidates] are this device's shared playlists; [shared] says whether one
     * was sent to anyone; [remove] deletes the shared copy (UI thread).
     */
    suspend fun migrate(candidates: List<SharedPlaylist>, shared: (SharedPlaylist) -> Boolean, remove: suspend (SharedPlaylist) -> Unit): Int {
        if (migrated) return 0
        var count = 0
        for (playlist in candidates.filter { fromSpotify(it) && it.editors.isEmpty() && !it.isPublic && !shared(it) }) {
            import(playlist)
            remove(playlist)
            count++
        }
        migrated = true; save()
        return count
    }

    /** Writes pending changes now (app exit). */
    fun flush() = store.flush()

    companion object {
        /** A Spotify import: its link, its id ("spotify-…") or its source say so. */
        fun fromSpotify(playlist: SharedPlaylist) = playlist.id.startsWith("spotify-") || playlist.sourceName == "Spotify" ||
            playlist.sourceURL?.let { SpotifyPlaylists.accepts(it) } == true

        fun sourceKey(playlist: SharedPlaylist) = playlist.sourceURL ?: playlist.id

        private suspend fun download(url: String): File? = withContext(Dispatchers.IO) {
            runCatching {
                val conn = HttpGet.open(url)
                try {
                    if (conn.responseCode !in 200..299) return@runCatching null
                    val bytes = conn.inputStream.use { it.readNBytes(8 * 1024 * 1024) }
                    File.createTempFile("spotify-cover", ".img").apply { writeBytes(bytes) }
                } finally { conn.disconnect() }
            }.getOrNull()
        }
    }
}
