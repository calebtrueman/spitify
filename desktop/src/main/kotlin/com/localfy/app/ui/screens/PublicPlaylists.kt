package com.localfy.app.ui.screens

import com.localfy.app.ui.typingFocus

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import com.localfy.app.ui.components.*
import com.localfy.app.ui.player.rememberPlayerState
import com.localfy.app.ui.theme.LocalfyColors
import com.localfy.app.ui.SongMenuExtras
import com.localfy.app.ui.art.ArtKey
import com.localfy.app.ui.art.Artwork
import com.localfy.app.ui.art.artKey
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.localfy.app.ui.art.AsyncImage
import com.localfy.app.LocalfyApp
import com.localfy.app.data.Song
import com.localfy.app.data.music.*
import com.localfy.app.data.social.*
import com.localfy.app.ui.LocalApp
import com.localfy.app.ui.Routes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PublicPlaylistScreen(input: String, saved: Boolean) {
    val app = com.localfy.app.ui.LocalContainer.current
    val actions = LocalApp.current
    val revision by app.social.revision.collectAsStateWithLifecycle()
    val library by app.library.library.collectAsStateWithLifecycle()
    val failed by app.playlistMatches.failed.collectAsStateWithLifecycle()
    var replacing by remember { mutableStateOf<SharedTrack?>(null) }
    var localQuery by remember { mutableStateOf("") }

    var attempt by remember(input) { mutableStateOf(0) }
    var initial by remember(input) { mutableStateOf<SharedPlaylist?>(null) }
    var message by remember(input) { mutableStateOf<String?>(null) }
    var work by remember { mutableStateOf<Job?>(null) }
    var options by remember { mutableStateOf(false) }
    var showSharing by remember { mutableStateOf(false) }
    var showEditor by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    LaunchedEffect(input, saved, attempt) {
        message = null
        try { initial = if (saved) app.social.state.playlists[input] ?: error("This playlist is no longer saved.") else SpotifyPlaylists.load(input, app.social.publicKey) }
        catch (e: Exception) { if (e is CancellationException) throw e; message = e.message }
    }
    val playlist = remember(initial, revision) { initial?.let { app.social.state.playlists[it.key] ?: it } }
    LaunchedEffect(playlist?.key, playlist?.revision, library.songs) { playlist?.let { app.playlistMatches.prepare(it) } }
    fun play(from: Int, shuffle: Boolean = false) {
        val list = playlist ?: return
        work?.cancel()
        work = app.appScope.launch {
            message = if (shuffle) "Preparing shuffle…" else null; val shuffledSongs = mutableListOf<Song>(); var first: Long? = null; var expectedQueue = actions.player.queueVersion; val missing = mutableListOf<String>()
            for (track in if (shuffle) list.tracks else list.tracks.drop(from)) {
                    try {
                        val song = app.playlistMatches.resolve(track)
                        if (actions.player.queueVersion != expectedQueue) return@launch
                        if (shuffle) { shuffledSongs += song; continue }
                        if (first == null) { first = song.id; actions.player.playSongs(listOf(song), 0, false, list.name); expectedQueue = actions.player.queueVersion }
                        else {
                            actions.player.appendFromSource(listOf(song))
                        }
                    } catch (e: Exception) { if (e is CancellationException) throw e; missing += track.title }
                }
            if (shuffle) {
                if (shuffledSongs.isNotEmpty()) actions.player.playSongs(shuffledSongs, 0, true, list.name)
                message = null
            }
            if (missing.isNotEmpty()) message = "Couldn't match ${missing.size} songs: " + missing.take(4).joinToString(", ")
        }
    }
    val player = rememberPlayerState()
    val list = playlist
    if (list == null) {
        Column(Modifier.fillMaxSize()) {
            PageHeader("Playlist", onBack = { actions.nav.popBackStack() })
            if (message == null) CircularProgressIndicator(Modifier.padding(16.dp))
            else {
                EmptyState("Couldn't load playlist", message.orEmpty())
                Button(onClick = { attempt += 1 }, modifier = Modifier.padding(16.dp)) { Text("Try again") }
            }
        }
        return
    }
    // A Spotify playlist becomes one of your own playlists (Spotify only supplies the songs).
    val spotify = !saved && list.owner == app.social.publicKey && SpotifyLibraryImport.fromSpotify(list)
    val imports by app.spotifyImport.progress.collectAsStateWithLifecycle()
    val playlistDb by app.library.playlistDb.collectAsStateWithLifecycle()
    val importing = if (spotify) imports[SpotifyLibraryImport.sourceKey(list)] else null
    val importedId = remember(list, playlistDb, importing) { if (spotify) app.spotifyImport.playlistFor(list) else null }
    val isSaved = if (spotify) importedId != null && importing?.running != true else app.social.state.playlists.containsKey(list.key)
    CollectionPage(
        title = list.name, kindLabel = if (list.kind == "mix") "Shared mix" else "Playlist",
        subtitle = list.description,
        summary = "${list.tracks.size} songs" + (list.sourceName?.let { " • From $it" } ?: ""),
        art = ArtKey(list.key.hashCode().toLong(), list.key.hashCode().toLong(), list.image ?: list.tracks.firstOrNull { it.artwork != null }?.artwork),
        playing = player.source == list.name && player.isPlaying, playEnabled = list.tracks.isNotEmpty(),
        onPlay = { if (player.source == list.name && player.hasMedia) actions.player.togglePlay() else play(0) },
        onShuffle = { play(0, shuffle = true) }, shuffleActive = player.shuffle,
        headerActions = {
            if (spotify) IconButton(enabled = importing?.running != true, onClick = { message = null; app.spotifyImport.start(list) }) {
                Icon(if (isSaved) Icons.Rounded.CheckCircle else Icons.Rounded.AddCircleOutline, if (isSaved) "In Your Library. Update from Spotify" else "Add to Your Library", tint = if (isSaved) MaterialTheme.colorScheme.primary else LocalfyColors.TextSecondary)
            }
            else IconButton(onClick = { if (!isSaved) runCatching { app.social.save(list); app.playlistMatches.prepare(list); message = "Saved in Your Library." }.onFailure { message = it.message } }) {
                Icon(if (isSaved) Icons.Rounded.CheckCircle else Icons.Rounded.AddCircleOutline, if (isSaved) "Saved in Your Library" else "Save to Your Library", tint = if (isSaved) MaterialTheme.colorScheme.primary else LocalfyColors.TextSecondary)
            }
            if (list.owner != app.social.publicKey || isSaved) Box {
                IconButton(onClick = { options = true }) { Icon(Icons.Rounded.MoreVert, "Playlist options", tint = LocalfyColors.TextSecondary) }
                DropdownMenu(options, { options = false }) {
                    if (list.owner != app.social.publicKey) DropdownMenuItem(text = { Text("Make your own copy") }, onClick = { options = false; runCatching { actions.navigate(Routes.sharedPlaylist(app.social.copy(list).key)) }.onFailure { message = it.message } })
                    if (isSaved && list.owner == app.social.publicKey) DropdownMenuItem(text = { Text("Share with friends") }, onClick = { options = false; showSharing = !showSharing })
                    if (isSaved && (list.owner == app.social.publicKey || app.social.publicKey in list.editors)) DropdownMenuItem(text = { Text(if (list.kind == "mix") "Contribute songs" else "Edit playlist") }, onClick = { options = false; showEditor = !showEditor })
                    if (isSaved) DropdownMenuItem(text = { Text(if (list.owner == app.social.publicKey) "Delete playlist" else "Remove from Your Library") }, onClick = { options = false; deleting = true })
                }
            }
        },
    ) {
        if (list.partial) item { Text("Only part of this playlist was available. Saved songs keep their original titles and order.", Modifier.padding(16.dp), color = LocalfyColors.TextSecondary) }
        message?.let { item { Text(it, Modifier.padding(16.dp), color = LocalfyColors.TextSecondary) } }
        importing?.let { progress -> item { SpotifyImportStatus(progress, onOpen = { id -> actions.navigate(Routes.playlist(id)) }) } }
        if (showSharing && list.owner == app.social.publicKey && isSaved) item { Box(Modifier.padding(16.dp)) { PlaylistSharingControls(list) } }
        if (showEditor && isSaved && (list.owner == app.social.publicKey || app.social.publicKey in list.editors)) item { Box(Modifier.padding(16.dp)) { SharedPlaylistEditor(list, initiallyExpanded = true) } }
        itemsIndexed(list.tracks, key = { _, track -> track.id }) { index, track ->
            if (PlaylistMatches.key(track) !in failed) SharedPlaylistTrackRow(track, onPlay = { play(index) }, onError = { message = it })
        }
        val missing = list.tracks.filter { PlaylistMatches.key(it) in failed }
        if (missing.isNotEmpty()) {
            item { Column(Modifier.padding(16.dp)) {
                Text("Failed matches (${missing.size})", style = MaterialTheme.typography.titleLarge)
                Text("Add your files to Spitify. Matching songs return to their original places automatically, or choose a copy below.")
                TextButton(onClick = { app.playlistMatches.retry(list) }) { Text("Try matching again") }
            } }
            items(missing, key = { "missing:${it.id}" }) { track -> Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text(track.title); Text(track.artist, style = MaterialTheme.typography.bodySmall) }
                TextButton(onClick = { replacing = track; localQuery = "" }) { Text("Choose copy") }
            } }
        }
        if (list.tracks.isEmpty()) item { EmptyState("No songs yet", "Add songs from the playlist options.") }
    }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text(if (list.owner == app.social.publicKey) "Delete “${list.name}”?" else "Remove “${list.name}”?") },
        text = { Text(if (list.owner == app.social.publicKey) "The songs stay on your device; only the playlist is removed." else "You can save it again from the original link.") },
        confirmButton = { TextButton(onClick = { deleting = false; app.social.remove(list); actions.nav.popBackStack() }) { Text(if (list.owner == app.social.publicKey) "Delete" else "Remove") } },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } },
    )
    replacing?.let { track -> AlertDialog(onDismissRequest = { replacing = null }, title = { Text("Choose your copy") }, text = {
        Column {
            Text("${track.title} · ${track.artist}")
            OutlinedTextField(localQuery, { localQuery = it }, label = { Text("Search your files") }, modifier = Modifier.typingFocus())
            LazyColumn(Modifier.heightIn(max = 350.dp)) {
                items(library.songs.filter { localQuery.isBlank() || SearchMatch.score(localQuery, it.title, it.artist, it.album) != null }) { song ->
                    TextButton(onClick = { app.playlistMatches.choose(track, song); replacing = null }) { Text("${song.title} · ${song.artist}") }
                }
                if (library.songs.isEmpty()) item { Text("Import your music in Library first, then return here.") }
            }
        }
    }, confirmButton = {}, dismissButton = { TextButton(onClick = { replacing = null }) { Text("Cancel") } }) }
}

@Composable
internal fun SharedPlaylistTrackRow(track: SharedTrack, onPlay: () -> Unit, onError: (String?) -> Unit) {
    val app = com.localfy.app.ui.LocalContainer.current
    val actions = LocalApp.current
    val player = rememberPlayerState()
    val scope = rememberCoroutineScope()
    var matched by remember(track) { mutableStateOf<Song?>(null) }
    var openingMenu by remember(track) { mutableStateOf(false) }
    LaunchedEffect(track) {
        try { matched = app.playlistMatches.resolve(track) }
        catch (e: Exception) { if (e is CancellationException) throw e }
    }
    MediaRow(
        title = track.title, subtitle = track.artist, onClick = onPlay,
        isCurrent = matched != null && player.currentId == matched?.id, isPlaying = player.isPlaying,
        artwork = { SharedTrackCover(track, matched, it) },
        trailing = {
            IconButton(enabled = !openingMenu, onClick = {
                scope.launch {
                    openingMenu = true
                    try { val song = matched ?: app.playlistMatches.resolve(track); matched = song; actions.openSongMenu(song, SongMenuExtras()) }
                    catch (e: Exception) { if (e is CancellationException) throw e; onError(e.message) }
                    finally { openingMenu = false }
                }
            }) {
                if (openingMenu) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else Icon(Icons.Rounded.MoreVert, "More options for ${track.title}", tint = LocalfyColors.TextSecondary)
            }
        },
    )
}

@Composable
internal fun SharedTrackCover(track: SharedTrack, matched: Song? = null, modifier: Modifier = Modifier) {
    val source = track.artwork?.let { ArtKey(track.recordingKey.hashCode().toLong(), track.recordingKey.hashCode().toLong(), it) }
    Artwork(source ?: matched?.artKey ?: ArtKey(track.recordingKey.hashCode().toLong(), track.recordingKey.hashCode().toLong()), modifier, RoundedCornerShape(6.dp))
}

@Composable
private fun SpotifyImportStatus(progress: SpotifyLibraryImport.Progress, onOpen: (Long) -> Unit) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val result = progress.result
        when {
            progress.error != null -> Text(progress.error, color = MaterialTheme.colorScheme.error)
            result == null -> {
                Text(if (progress.total == 0) "Adding to Your Library…" else "Matching ${progress.matched} of ${progress.total}…", color = LocalfyColors.TextSecondary)
                if (progress.total > 0) LinearProgressIndicator(progress = { progress.matched / progress.total.toFloat() }, modifier = Modifier.fillMaxWidth())
            }
            else -> {
                Text((if (result.updated) "Updated “${progress.name}” in Your Library" else "Added “${progress.name}” to Your Library") + " with ${result.added} songs.")
                if (result.missing.isNotEmpty()) {
                    val n = result.missing.size
                    Text("$n ${if (n == 1) "song" else "songs"} couldn't be found:", color = LocalfyColors.TextSecondary)
                    Text(result.missing.take(20).joinToString("\n") { "${it.title} · ${it.artist}" } + if (n > 20) "\n…and ${n - 20} more" else "",
                        style = MaterialTheme.typography.bodySmall, color = LocalfyColors.TextSecondary)
                }
                TextButton(onClick = { onOpen(result.playlistId) }) { Text("Open playlist") }
            }
        }
    }
}
