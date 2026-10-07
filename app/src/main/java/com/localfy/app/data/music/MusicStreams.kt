package com.localfy.app.data.music

import com.localfy.app.data.uri

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.*
import androidx.media3.datasource.cache.*
import com.localfy.app.data.Song
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Library membership is small saved data. Listening bytes live in a separate, disposable cache. */
class MusicStreams(private val context: Context, storageName: String = "music_streams") {
    private val prefs = context.getSharedPreferences(storageName, Context.MODE_PRIVATE)
    private val tracks = linkedMapOf<String, OnlineTrack>()
    private val tracksBySongId = mutableMapOf<Long, OnlineTrack>()
    private val savedIds = prefs.getStringSet("saved", emptySet())!!.toMutableSet()
    /** Built Songs, so lookups from the UI and the player return the same instance instead of rebuilding one. */
    private val songs = HashMap<String, Song>()
    /**
     * Every track ever seen (search pages, radios, imported playlists) lives in its own JSON files,
     * not SharedPreferences: Android rewrites a whole prefs file on every change, and this used to
     * rewrite megabytes each time a stream started. Writes are coalesced on a background thread.
     */
    private val tracksFile = File(context.filesDir, "$storageName-tracks.json")
    private val sourcesFile = File(context.filesDir, "$storageName-sources.json")
    /** The source that last worked for each track, so a replay skips the fallback search. */
    private val sources = HashMap<String, String>()
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var writePending = false
    private var sourcesPending = false
    private val _saved = MutableStateFlow<List<Song>>(emptyList())
    val saved = _saved.asStateFlow()
    init {
        // Older versions kept these in prefs; move them out once.
        val legacy = prefs.getString("tracks", null)
        runCatching {
            val entries = JSONArray(if (tracksFile.isFile) tracksFile.readText() else legacy ?: "[]")
            for (i in 0 until entries.length()) Monochrome.parseTrack(entries.getJSONObject(i))?.let { tracks[it.id] = it }
        }
        runCatching {
            if (sourcesFile.isFile) JSONObject(sourcesFile.readText()).let { o -> o.keys().forEach { sources[it] = o.getString(it) } }
        }
        val legacySources = prefs.all.filterKeys { it.startsWith("source:") }
        legacySources.forEach { (key, value) -> (value as? String)?.let { sources.putIfAbsent(key.removePrefix("source:"), it) } }
        if (legacy != null || legacySources.isNotEmpty()) {
            writer.execute {
                writeTracks(); writeSources()
                prefs.edit().apply { remove("tracks"); legacySources.keys.forEach(::remove) }.apply()
            }
        }
        tracks.values.forEach { tracksBySongId[streamId(it.id)] = it }
        publish()
    }
    @Synchronized fun register(incoming: OnlineTrack): Song {
        val previous = tracks[incoming.id]
        // The newer details win, but a sparse registration (a bare id from another device) never erases known ones.
        val numbered = incoming.track > 0 || previous?.track == 0
        val track = if (previous == null) incoming else incoming.copy(
            track = if (numbered) incoming.track else previous.track,
            disc = if (numbered) incoming.disc else previous.disc,
            durationMs = incoming.durationMs.takeIf { it > 0 } ?: previous.durationMs,
            explicit = incoming.explicit ?: previous.explicit,
            album = incoming.album.ifBlank { previous.album },
            releaseId = incoming.releaseId.ifBlank { previous.releaseId },
            albumArtist = incoming.albumArtist ?: previous.albumArtist,
            artistNames = incoming.artistNames ?: previous.artistNames,
            artwork = incoming.artwork ?: previous.artwork,
        )
        if (tracks[track.id] != track) {
            tracks[track.id] = track
            tracksBySongId[streamId(track.id)] = track
            songs.remove(track.id)
            persistTracks()
        }
        return cachedSong(track)
    }
    /** Registers full details for many tracks at once; saved ones are republished once, so the library picks them up. */
    @Synchronized fun update(items: List<OnlineTrack>): List<Song> {
        val result = items.map(::register)
        if (items.any { it.id in savedIds }) publish()
        return result
    }
    private fun persistTracks() {
        if (writePending) return
        writePending = true
        writer.execute {
            Thread.sleep(500) // a search page or radio refill registers dozens of tracks at once
            synchronized(this) { writePending = false }
            writeTracks()
        }
    }
    /** Copies under the lock (cheap), builds JSON outside it so lookups from the UI never wait on it. */
    private fun writeTracks() {
        val snapshot = synchronized(this) { tracks.values.toList() }
        atomicWrite(tracksFile, JSONArray().apply { snapshot.forEach { put(JSONObject(it.json())) } }.toString())
    }
    private fun writeSources() {
        val snapshot = synchronized(this) { HashMap(sources) }
        atomicWrite(sourcesFile, JSONObject(snapshot as Map<*, *>).toString())
    }
    private fun atomicWrite(file: File, text: String) = runCatching {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(text)
        tmp.renameTo(file)
    }
    private fun cachedSong(track: OnlineTrack): Song = songs.getOrPut(track.id) { song(track) }
    @Synchronized fun knownTracks(): List<OnlineTrack> = tracks.values.toList()
    @Synchronized fun track(id: String): OnlineTrack? = tracks[id]
    @Synchronized fun track(song: Song): OnlineTrack? = song.sourceUri?.takeIf { song.isStream }?.substringAfterLast('/')?.let(tracks::get)
    @Synchronized fun lookup(id: Long): Song? = tracksBySongId[id]?.let(::cachedSong)
    @Synchronized fun contains(track: OnlineTrack) = track.id in savedIds
    /** One prefs edit for the whole batch: library sync can save thousands of songs at once. */
    @Synchronized fun save(items: List<OnlineTrack>) {
        val edit = prefs.edit(); val now = System.currentTimeMillis() / 1000
        items.forEach { register(it); if (savedIds.add(it.id)) { edit.putLong("added:${it.id}", now); songs.remove(it.id) } }
        edit.apply(); persistSaved()
    }
    @Synchronized fun remove(items: List<OnlineTrack>) { items.forEach { savedIds.remove(it.id) }; persistSaved() }
    private fun persistSaved() { prefs.edit().putStringSet("saved", savedIds.toSet()).apply(); publish() }
    private fun publish() { _saved.value = savedIds.mapNotNull(tracks::get).map(::cachedSong) }
    fun song(track: OnlineTrack) = Song(
        id = streamId(track.id), title = track.title, artist = track.artist, album = track.album,
        albumId = streamId("album:" + track.releaseId), albumArtist = track.albumArtist ?: track.primaryArtist,
        durationMs = track.durationMs, track = track.track, disc = track.disc, year = 0, genre = null,
        folder = "", dateAddedSec = prefs.getLong("added:${track.id}", 0), sizeBytes = 0, mimeType = null,
        sourceUri = "spitify://music/${track.id}", artUrl = track.artwork, explicit = track.explicit, artistNames = track.artistNames,
    )
    internal fun lastSource(track: OnlineTrack): OnlineTrack = synchronized(this) { sources[track.id] }?.let {
        runCatching { Monochrome.parseTrack(JSONObject(it)) }.getOrNull()
    } ?: track
    /** Called on every stream start; only writes when the working source actually changed. */
    internal fun rememberSource(track: OnlineTrack) {
        val json = track.json()
        synchronized(this) {
            if (sources[track.id] == json) return
            sources[track.id] = json
            if (sourcesPending) return
            sourcesPending = true
        }
        writer.execute {
            Thread.sleep(500)
            synchronized(this) { sourcesPending = false }
            writeSources()
        }
    }
    companion object {
        const val CACHE_LIMIT = 1024L * 1024 * 1024
        fun streamId(id: String): Long {
            val bytes = MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
            val value = java.nio.ByteBuffer.wrap(bytes).long and 0x0fffffffffffffffL
            return -(1L shl 62) - value
        }
    }
}

/** One cache owner for all music players. Cached streams never enter MediaStore. */
@UnstableApi
object ListeningCache {
    private var instance: SimpleCache? = null
    @Synchronized fun get(context: Context): SimpleCache = instance ?: SimpleCache(
        File(context.cacheDir, "listening"), LeastRecentlyUsedCacheEvictor(MusicStreams.CACHE_LIMIT),
        StandaloneDatabaseProvider(context.applicationContext),
    ).also { instance = it }
    fun clear(context: Context) { val cache = get(context); cache.keys.toList().forEach { key -> runCatching { cache.removeResource(key) } } }
    fun factory(context: Context): DataSource.Factory = DataSource.Factory { MusicStreamDataSource(context.applicationContext) }
}

/** Source changes happen only before any bytes are consumed; byte offsets from different files must never mix. */
@UnstableApi
internal class MusicStreamDataSource(private val context: Context,
    private val sourceURL: (OnlineTrack) -> String = { it.audioURL?.takeIf(AudioFallback::validAudioURL) ?: Monochrome.audioUrl(it.id) },
    private val alternate: suspend (OnlineTrack) -> OnlineTrack? = AudioFallback::resolve,
    private val upstreamFactory: DataSource.Factory = DefaultHttpDataSource.Factory().setConnectTimeoutMs(6_000).setReadTimeoutMs(12_000).setAllowCrossProtocolRedirects(true),
) : DataSource {
    private val streams get() = (context as com.localfy.app.LocalfyApp).musicStreams
    private var source: DataSource? = null
    private var prefix = ByteArray(0)
    private var prefixOffset = 0
    private val listeners = mutableListOf<TransferListener>()
    override fun addTransferListener(listener: TransferListener) { listeners += listener; source?.addTransferListener(listener) }
    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.uri.scheme != "spitify") return openSource(DefaultDataSource.Factory(context, plainHttp).createDataSource(), dataSpec)
        val track = streams.track(dataSpec.uri.lastPathSegment.orEmpty()) ?: throw IOException("Song is no longer available")
        val local = localCopy(track)
        if (local != null) return openSource(DefaultDataSource.Factory(context).createDataSource(), dataSpec.withUri(local))
        var candidate = streams.lastSource(track)
        var lastError: IOException? = null
        repeat(4) {
            val url = sourceURL(candidate)
            val cached = CacheDataSource.Factory().setCache(ListeningCache.get(context))
                .setUpstreamDataSourceFactory(upstreamFactory).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR).createDataSource()
            try {
                val length = openSource(cached, dataSpec.buildUpon().setUri(url).setKey(url).build())
                if (dataSpec.position == 0L) {
                    val first = ByteArray(12)
                    var count = 0
                    while (count < first.size) {
                        val n = cached.read(first, count, first.size - count)
                        if (n < 0) break
                        count += n
                    }
                    if (count < 12 || !audioHeader(first)) {
                        close(); ListeningCache.get(context).removeResource(url)
                        throw IOException("The source did not return audio")
                    }
                    prefix = first.copyOf(count); prefixOffset = 0
                }
                streams.rememberSource(candidate)
                return length
            } catch (e: IOException) {
                close(); lastError = e
                if (dataSpec.position != 0L) throw e
                candidate = runBlocking { alternate(candidate) } ?: throw e
            }
        }
        throw lastError ?: IOException("Could not play this song")
    }
    private fun openSource(next: DataSource, spec: DataSpec): Long {
        source = next; listeners.forEach(next::addTransferListener); return next.open(spec)
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (prefixOffset < prefix.size) {
            val count = minOf(length, prefix.size - prefixOffset)
            prefix.copyInto(buffer, offset, prefixOffset, prefixOffset + count); prefixOffset += count; return count
        }
        return source?.read(buffer, offset, length) ?: throw IOException("Stream is closed")
    }
    override fun getUri(): Uri? = source?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = source?.responseHeaders ?: emptyMap()
    override fun close() { try { source?.close() } finally { source = null; prefix = ByteArray(0); prefixOffset = 0 } }
    private fun audioHeader(bytes: ByteArray): Boolean = AudioContainer.detect(bytes) != null

    /**
     * A downloaded copy of the same song plays from disk. Matching walks the whole library, and
     * ExoPlayer reopens the source on every seek and retry, so the answer is remembered per track.
     */
    private fun localCopy(track: OnlineTrack): Uri? {
        val songs = (context as com.localfy.app.LocalfyApp).library.rawSongs.value
        synchronized(localMatches) {
            if (localMatchesFor !== songs) { localMatches.clear(); localMatchesFor = songs }
            if (track.id in localMatches) return localMatches[track.id]
        }
        val match = songs.firstOrNull {
            SearchMatch.sameSong(it.title, it.artist, it.durationMs, track.title, track.artist, track.durationMs) && AudioFallback.sameRelease(it.album, track.album)
        }?.uri
        synchronized(localMatches) { if (localMatchesFor === songs) localMatches[track.id] = match }
        return match
    }

    private companion object {
        val plainHttp: DataSource.Factory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true) // podcast hosts and analytics prefixes redirect http -> https
            .setUserAgent("Spitify/1.0 (Android)")
        val localMatches = HashMap<String, Uri?>()
        var localMatchesFor: Any? = null
    }
}
