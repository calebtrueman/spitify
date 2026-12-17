package com.localfy.app

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import com.localfy.app.data.LibraryRepository
import com.localfy.app.data.db.LocalfyDatabase
import com.localfy.app.data.lyrics.LyricsRepository
import com.localfy.app.playback.PlayerConnection
import com.localfy.app.ui.art.ArtFetcher
import com.localfy.app.ui.art.ArtKeyer
import com.localfy.app.ui.theme.ThemeRepository
import com.localfy.app.data.art.OnlineArtRepository
import com.localfy.app.data.podcast.PodcastRepository
import com.localfy.app.data.meta.MetadataRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class LocalfyApp : Application(), SingletonImageLoader.Factory {

    override fun onCreate() {
        super.onCreate()
        CrashReport.install(this)
        StallWatch.start(this)
        com.localfy.app.widgets.MusicWidgetProvider.observe(this)
        appScope.launch { profiles.profile.collect { social.syncProfile() } }
        appScope.launch { devices }
        android.app.backup.BackupManager(this).dataChanged()
        com.localfy.app.playback.EqStore.init(this)
        com.localfy.app.playback.ArtContext.app = this
        appScope.launch {
            try { lockScreenArt.restore() } finally { lockScreenArtReady.complete(Unit) }
            com.localfy.app.data.meta.FileTags.recover(this@LocalfyApp)
        }
        // Online streaming was removed: free the up-to-1 GB listening cache it left behind.
        appScope.launch(Dispatchers.IO) { runCatching { java.io.File(cacheDir, "listening").takeIf { it.exists() }?.deleteRecursively() } }
        // Spotify imports kept as shared playlists by older versions become library playlists (once).
        spotifyImports.migrateOnce()
    }

    val incomingSocialLink = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val database by lazy { LocalfyDatabase.create(this) }
    val metadata: MetadataRepository by lazy { MetadataRepository(this, database, appScope) }
    val library: LibraryRepository by lazy {
        LibraryRepository(this, database, appScope, metadata).also { repo ->
            repo.onScanned = { music, books ->
                metadata.autoFixAll(music + books)
            }
        }
    }
    val lockScreenArtReady = kotlinx.coroutines.CompletableDeferred<Unit>()
    val lockScreenArt by lazy { com.localfy.app.playback.LockScreenArt(this) }
    val player by lazy { PlayerConnection(this, library, appScope, ::resolve, podcasts) { taste.record(it); librarySyncIfStarted?.played(it) } }
    val lyrics by lazy { LyricsRepository(this, database, appScope) }
    val theme by lazy { ThemeRepository(this) }
    val onlineArt: OnlineArtRepository by lazy { OnlineArtRepository(this).also { it.onDownloaded = { albumId, file -> metadata.embedArt(albumId, file) } } }
    val profiles by lazy { com.localfy.app.data.taste.ProfileRepository(this, appScope) }
    val taste by lazy { com.localfy.app.data.taste.TasteRepository(this, database, appScope, library, profiles).also { it.start() } }
    val podcasts by lazy { PodcastRepository(this, database, appScope) }
    val rooms by lazy { com.localfy.app.data.social.ListeningRooms(this) }
    val social by lazy { com.localfy.app.data.social.SocialRepository(this, appScope) }
    /** "Add from Spotify": Spotify playlists rebuilt as library playlists. */
    val spotifyImports by lazy { com.localfy.app.data.social.SpotifyImports(this) }
    private val linkedDevices by lazy { com.localfy.app.data.social.AndroidDevices(this) }
    /** Your other devices: "Playing on …", remote control and continue where you left off. */
    val devices get() = linkedDevices.sync
    @Volatile private var librarySyncCreated: com.localfy.app.data.sync.AndroidLibrarySync? = null
    /** The same library on every linked device (docs/library-sync.md). Created and started once a device is linked. */
    val librarySync by lazy { com.localfy.app.data.sync.AndroidLibrarySync(this).also { librarySyncCreated = it } }
    val librarySyncIfStarted get() = librarySyncCreated
    val flacConversion by lazy { com.localfy.app.data.music.FlacConversion(this, database, appScope) }

    /**
     * Resolves any queue id: MediaStore songs, local podcast files, or podcast episodes (negative ids).
     * Songs once saved from the removed online catalogue resolve to nothing, so they drop out everywhere.
     */
    fun resolve(id: Long): com.localfy.app.data.Song? =
        if (id < 0) podcasts.episodeSongs.value[id]
        else library.library.value.songById[id] ?: library.localPodcasts.value.firstOrNull { it.id == id }
            ?: library.localBooks.value.firstOrNull { it.id == id }

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(ArtFetcher.Factory(this@LocalfyApp))
                add(ArtKeyer())
            }
            .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.2).build() }
            .build()
}
