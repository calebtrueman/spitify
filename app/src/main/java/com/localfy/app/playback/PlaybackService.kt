package com.localfy.app.playback

import android.app.PendingIntent
import android.content.ContentUris
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.media.audiofx.AudioEffect
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.localfy.app.MainActivity
import java.util.concurrent.Executors

/**
 * Playback + media library service. Besides the phone UI it serves Android Auto / Automotive,
 * Assistant, Bluetooth and the lock screen: a browsable library ([AutoLibrary]), search, voice
 * "play X on Spitify", resumption, and car buttons (like / shuffle, or ±10/30 s for spoken word).
 */
class PlaybackService : MediaLibraryService() {

    private var session: MediaLibrarySession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var library: AutoLibrary
    private val app get() = application as com.localfy.app.LocalfyApp
    private lateinit var player: ExoPlayer
    private var crossfader: Crossfader? = null
    private var volume: PlaybackVolume? = null
    private var effects: AudioEffectsEngine? = null

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val attributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        player = buildPlayer(this)
            .setAudioAttributes(attributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .setWakeMode(C.WAKE_MODE_NETWORK) // keeps Wi-Fi up for streamed episodes with the screen off
            .build()
        // Load the start of the next song ahead of time, so skipping to it plays at once.
        player.preloadConfiguration = androidx.media3.exoplayer.ExoPlayer.PreloadConfiguration(5_000_000L)

        volume = PlaybackVolume(player)
        effects = AudioEffectsEngine(this)
        player.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) = publishAudioSession(audioSessionId)

            // Unsupported/corrupt file or dropped stream: move on instead of stalling the queue.
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                app.player.markUnplayable(player.currentMediaItem?.mediaId?.toLongOrNull())
                if (player.hasNextMediaItem()) {
                    player.seekToNextMediaItem()
                    player.prepare()
                    player.play()
                }
            }
        })
        publishAudioSession(player.audioSessionId)
        crossfader = Crossfader(this, player, attributes, ::resolve, checkNotNull(volume)) { app.player.sleepTimer.value != SleepTimer.EndOfTrack }.also { it.start() }

        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        library = AutoLibrary(this)
        val artLoader = MediaStoreBitmapLoader()
        session = MediaLibrarySession.Builder(this, player, SessionCallback())
            .setSessionActivity(openApp)
            .setBitmapLoader(CacheBitmapLoader(artLoader))
            .build()
        AudioSessionHolder.platformToken = session?.platformToken

        // Started by a car/Bluetooth/Assistant with the phone UI closed: bring the rest of the app up
        // so play counts, resume positions and the saved queue keep working.
        app.library.ensureStarted()
        app.podcasts.start()
        app.taste // recommendation engine (Daily Mixes etc. in the car too)
        app.player.connect()
        scope.launch {
            app.lockScreenArtReady.await()
            val loader = artLoader
            var playbackStarted = false
            combine(app.lockScreenArt.enabled, app.lockScreenArt.allowed, app.player.state) { enabled, allowed, state ->
                if (!state.connected || !state.hasMedia || state.playbackState == Player.STATE_ENDED || state.playbackState == Player.STATE_IDLE) playbackStarted = false
                else if (state.isPlaying) playbackStarted = true
                (if (enabled && allowed && playbackStarted && !closing) player.currentMediaItem?.mediaMetadata?.artworkUri else null) to state.isPlaying
            }.distinctUntilChanged().collectLatest { (uri, playing) ->
                if (uri == null) {
                    withContext(NonCancellable) { app.lockScreenArt.restore() }
                } else {
                    delay(400)
                    try {
                        val cover = loader.loadBitmap(uri).await()
                        // Complete each change before a pause/next-song request restores it.
                        withContext(NonCancellable) { app.lockScreenArt.show(cover, uri.toString()) }
                        if (!playing) {
                            delay(10 * 60 * 1000L)
                            withContext(NonCancellable) { app.lockScreenArt.restore() }
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { withContext(NonCancellable) { app.lockScreenArt.restore() } }
                }
            }
        }
        // New/updated mixes: tell connected cars to reload "For you".
        scope.launch { app.library.mixes.collect { session?.notifyChildrenChanged(AutoLibrary.TAB_HOME, it.size + 4, null) } }
        // Only rebuild the buttons when something they show changes: every rebuild re-posts the
        // notification, and the player state also ticks on buffering / loading changes.
        scope.launch {
            combine(app.player.state, app.library.likedIds) { st, liked ->
                val id = st.currentId
                ButtonInputs(id, id?.let(app::resolve)?.isPodcast == true, st.shuffle, id != null && id in liked)
            }.distinctUntilChanged().collect { refreshButtons(it.currentId, it.shuffle, it.liked) }
        }
    }

    private fun buttons(currentId: Long?, shuffle: Boolean, liked: Boolean): List<CommandButton> {
        val song = currentId?.let(app::resolve)
        return if (song?.isPodcast == true) listOf(
            CommandButton.Builder(CommandButton.ICON_SKIP_BACK_10).setDisplayName("Back 10 seconds").setSessionCommand(SessionCommand(CMD_BACK, Bundle.EMPTY)).setSlots(CommandButton.SLOT_BACK_SECONDARY).build(),
            CommandButton.Builder(CommandButton.ICON_SKIP_FORWARD_30).setDisplayName("Forward 30 seconds").setSessionCommand(SessionCommand(CMD_FORWARD, Bundle.EMPTY)).setSlots(CommandButton.SLOT_FORWARD_SECONDARY).build(),
        ) else listOf(
            CommandButton.Builder(if (shuffle) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF)
                .setDisplayName(if (shuffle) "Shuffle on" else "Shuffle off")
                .setSessionCommand(SessionCommand(CMD_SHUFFLE, Bundle.EMPTY)).setSlots(CommandButton.SLOT_FORWARD_SECONDARY).build(),
        )
    }

    private fun refreshButtons(currentId: Long?, shuffle: Boolean, liked: Boolean) {
        session?.setMediaButtonPreferences(buttons(currentId, shuffle, liked))
    }

    private fun publishAudioSession(id: Int) {
        if (id == C.AUDIO_SESSION_ID_UNSET || id == AudioSessionHolder.id) return
        AudioSessionHolder.id = id
        effects?.attach(id)
        // Lets system / Samsung SoundAlive equalisers attach to our output.
        sendBroadcast(
            Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
                .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, id)
                .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
                .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC),
        )
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    /** Swiping Spitify away from Recents stops playback and the service (like closing the app). */
    private var closing = false
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (closing) return
        closing = true
        app.player.saveNow()
        // The app's own MediaController keeps the service bound, so stopSelf() alone would leave it running.
        // Unbind it, and the stopped service is destroyed (releasing the session) once nothing else is bound.
        // Never release the session while the service lives: a restart with no session can't start in the
        // foreground and Android kills the app for it.
        session?.player?.pause()
        scope.launch {
            withContext(NonCancellable) { app.lockScreenArt.restore() }
            app.player.disconnect()
            pauseAllPlayersAndStopSelf()
        }
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        val s = session ?: return
        session = null
        sendBroadcast(
            Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
                .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, AudioSessionHolder.id)
                .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName),
        )
        scope.cancel()
        app.appScope.launch { app.lockScreenArt.restore() }
        crossfader?.release()
        volume?.release()
        AudioSessionHolder.platformToken = null
        effects?.release()
        s.player.release()
        s.release()
    }

    private inner class SessionCallback : MediaLibrarySession.Callback {
        @OptIn(UnstableApi::class)
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                .add(SessionCommand(CMD_SHUFFLE, Bundle.EMPTY))
                .add(SessionCommand(CMD_BACK, Bundle.EMPTY))
                .add(SessionCommand(CMD_FORWARD, Bundle.EMPTY))
                .apply { if (controller.packageName == packageName) { add(SessionCommand(CMD_SKIP_SILENCE, Bundle.EMPTY)); add(SessionCommand(CMD_SLEEP_GAIN, Bundle.EMPTY)) } }
                .build()
            val st = app.player.state.value
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                .setAvailableSessionCommands(commands)
                .setMediaButtonPreferences(buttons(st.currentId, st.shuffle, st.currentId?.let { it in app.library.likedIds.value } == true))
                .build()
        }

        @OptIn(UnstableApi::class)
        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                CMD_SLEEP_GAIN -> volume?.setSleep(args.getFloat(EXTRA_GAIN, 1f))
                CMD_SKIP_SILENCE -> player.skipSilenceEnabled = args.getBoolean(EXTRA_ENABLED)
                CMD_SHUFFLE -> app.player.toggleShuffle()
                CMD_BACK -> player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0))
                CMD_FORWARD -> player.seekTo(player.currentPosition + 30_000)
                else -> return super.onCustomCommand(session, controller, customCommand, args)
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        // ---- browsing (Android Auto / Automotive / Assistant) ----

        override fun onGetLibraryRoot(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val extras = Bundle().apply {
                putBoolean("android.media.browse.SEARCH_SUPPORTED", true)
                putInt(androidx.media3.session.MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, androidx.media3.session.MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
                putInt(androidx.media3.session.MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, androidx.media3.session.MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
            }
            return Futures.immediateFuture(LibraryResult.ofItem(library.root(), LibraryParams.Builder().setExtras(extras).build()))
        }

        override fun onGetChildren(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            val all = library.children(parentId)
            val from = (page * pageSize).coerceAtMost(all.size)
            LibraryResult.ofItemList(ImmutableList.copyOf(all.subList(from, (from + pageSize).coerceAtMost(all.size))), params)
        }

        override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> =
            scope.future {
                library.item(mediaId)?.let { LibraryResult.ofItem(it, null) } ?: LibraryResult.ofError(SessionResult.RESULT_ERROR_BAD_VALUE)
            }

        override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> =
            scope.future {
                session.notifySearchResultChanged(browser, query, library.search(query).size, params)
                LibraryResult.ofVoid()
            }

        override fun onGetSearchResult(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            val all = library.searchResults(query, library.search(query))
            val from = (page * pageSize).coerceAtMost(all.size)
            LibraryResult.ofItemList(ImmutableList.copyOf(all.subList(from, (from + pageSize).coerceAtMost(all.size))), params)
        }

        // ---- playback requests ----

        @OptIn(UnstableApi::class)
        override fun onSetMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
            val (items, index, position) = library.expand(mediaItems, startIndex, startPositionMs)
            MediaSession.MediaItemsWithStartPosition(items.map(::resolve), index, position)
        }

        // Items arriving from a controller may have lost their URI while being bundled; resolve it back.
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = scope.future {
            mediaItems.flatMap { item ->
                if (item.mediaId.contains('/') || item.requestMetadata.searchQuery != null) library.expand(listOf(item), 0, 0).first else listOf(item)
            }.map(::resolve).toMutableList()
        }

        @OptIn(UnstableApi::class)
        override fun onPlaybackResumption(mediaSession: MediaSession, controller: MediaSession.ControllerInfo): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
            scope.future {
                val (items, index, position) = library.resumption() ?: throw UnsupportedOperationException("Nothing to resume")
                MediaSession.MediaItemsWithStartPosition(items.map(::resolve), index, position)
            }
    }

    private fun resolve(item: MediaItem): MediaItem {
        if (item.localConfiguration != null) return item
        val uri = item.requestMetadata.mediaUri
            ?: item.mediaId.toLongOrNull()?.let { ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, it) }
            ?: return item
        return item.buildUpon().setUri(uri).build()
    }

    /** Lock screen / notification / Bluetooth art straight from MediaStore's album thumbnails. */
    @UnstableApi
    private inner class MediaStoreBitmapLoader : BitmapLoader {
        private val fallback = DataSourceBitmapLoader.Builder(this@PlaybackService).build()
        private val executor = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor())

        override fun supportsMimeType(mimeType: String) = fallback.supportsMimeType(mimeType)
        override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = fallback.decodeBitmap(data)
        override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> =
            if (uri.authority == MediaStore.AUTHORITY || uri.authority == "$packageName.art") {
                executor.submit<Bitmap> {
                    if (uri.authority == "$packageName.art") {
                        // Podcast covers are often 3000 px; at full size every notification update
                        // would carry a ~36 MB bitmap through the system and stall the app.
                        return@submit contentResolver.openInputStream(uri)?.use { com.localfy.app.ui.art.decodeSampled(it.readBytes(), 720) }
                            ?: throw java.io.IOException("No artwork for $uri")
                    }
                    uri.lastPathSegment?.toLongOrNull()?.let { (application as com.localfy.app.LocalfyApp).metadata.customArt(it) }
                        ?.let { com.localfy.app.ui.art.decodeSampled(it, 720) }
                        ?: runCatching { contentResolver.loadThumbnail(uri, Size(720, 720), null) }.getOrNull()
                        // No embedded art: fall back to the cover Localfy fetched online.
                        ?: uri.lastPathSegment?.toLongOrNull()
                            ?.let { id -> (application as com.localfy.app.LocalfyApp).let { it.metadata.customArt(id) ?: it.onlineArt.cached(id) } }
                            ?.let { com.localfy.app.ui.art.decodeSampled(it, 720) }
                        ?: throw java.io.IOException("No artwork for $uri")
                }
            } else {
                fallback.loadBitmap(uri)
            }
    }

    companion object {
        const val CMD_SLEEP_GAIN = "spitify.sleep_gain"
        const val EXTRA_GAIN = "gain"
        const val CMD_SKIP_SILENCE = "localfy.skip_silence"
        const val CMD_LIKE = "spitify.like"
        const val CMD_SHUFFLE = "spitify.shuffle"
        const val CMD_BACK = "spitify.back10"
        const val CMD_FORWARD = "spitify.forward30"
        const val EXTRA_ENABLED = "enabled"
    }
}

/**
 * Prefer the bundled decoders for consistent sample formats across phone and Bluetooth hardware.
 * Platform codecs remain available for formats the bundled decoders do not handle.
 */
@OptIn(UnstableApi::class)
fun buildPlayer(context: android.content.Context, extraAudioProcessors: Array<androidx.media3.common.audio.AudioProcessor> = emptyArray()): ExoPlayer.Builder =
    ExoPlayer.Builder(
        context,
        object : androidx.media3.exoplayer.DefaultRenderersFactory(context) {
            override fun buildAudioSink(context: android.content.Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParameters: Boolean): androidx.media3.exoplayer.audio.AudioSink =
                androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false)
                    .setAudioProcessors(arrayOf<androidx.media3.common.audio.AudioProcessor>(VolumeNormalizer {
                        context.getSharedPreferences(PlayerPrefs.FILE, android.content.Context.MODE_PRIVATE).getBoolean(PlayerPrefs.NORMALIZE_AUDIO, true)
                    }) + extraAudioProcessors)
                    .build()
        }
            .setExtensionRendererMode(androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true),
        androidx.media3.exoplayer.source.DefaultMediaSourceFactory(context, LocalfyExtractors)
            .setDataSourceFactory(
                // Files and content:// URIs, plus podcast episodes streamed over HTTP.
                androidx.media3.datasource.DefaultDataSource.Factory(
                    context,
                    androidx.media3.datasource.DefaultHttpDataSource.Factory()
                        .setAllowCrossProtocolRedirects(true) // podcast hosts and analytics prefixes redirect http -> https
                        .setUserAgent("Spitify/1.0 (Android)"),
                ),
            ),
    ).setLoadControl(
        // Start as soon as half a second is buffered, like the iPhone app (the default waits for
        // 2.5 s, which on a lossless stream is a long, visible pause after tapping a song).
        androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(30_000, 50_000, 500, 1_500)
            .build(),
    )

private data class ButtonInputs(val currentId: Long?, val spoken: Boolean, val shuffle: Boolean, val liked: Boolean)

/** Same-process handoff of the ExoPlayer audio session so the UI can open the system equaliser. */
object AudioSessionHolder {
    @Volatile var platformToken: android.media.session.MediaSession.Token? = null
    @Volatile var id: Int = C.AUDIO_SESSION_ID_UNSET
}
