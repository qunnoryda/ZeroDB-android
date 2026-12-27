package app.zerodb.player

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okio.buffer
import okio.source

private fun ContentResolver.displayName(uri: Uri): String? =
    query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }

private data class PlaylistImport(val name: String, val tracks: List<Track>, val total: Int)
private class PlaylistFileTooLarge : Exception()

@Composable
internal fun PlaylistImportActions(library: Library?) {
    val context = LocalContext.current
    val sync = LocalCollection.current
    val music = (context.applicationContext as ZeroApplication).music
    val owner = sync.owner
    var pending by remember(owner) { mutableStateOf<PlaylistImport?>(null) }
    val importScope = key(owner) { rememberCoroutineScope() }
    var importJob by remember(owner) { mutableStateOf<Job?>(null) }
    var fileLookup by remember(owner) { mutableStateOf<Job?>(null) }
    var error by remember(owner) { mutableIntStateOf(0) }
    var dialogOpen by rememberSaveable(owner) { mutableStateOf(false) }
    var fromLink by rememberSaveable { mutableStateOf(false) }
    var source by rememberSaveable { mutableStateOf(PlaylistSource.YouTube) }
    var link by rememberSaveable(owner) { mutableStateOf("") }
    var file by rememberSaveable(owner) { mutableStateOf<Uri?>(null) }
    var fileName by rememberSaveable(owner) { mutableStateOf("") }
    var name by rememberSaveable(owner) { mutableStateOf("") }
    var dialogClosing by remember(owner) { mutableStateOf(false) }
    val busy = importJob != null || fileLookup != null

    fun load(keepMetadata: Boolean = false, read: () -> Pair<String, List<PlaylistEntry>>) {
        if (importJob != null || fileLookup != null || dialogClosing || owner == null) return
        val available = library?.tracks.orEmpty()
        error = 0
        importJob = importScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = runInterruptible(Dispatchers.IO) {
                    val (name, entries) = read()
                    PlaylistImport(name.take(255), matchPlaylistEntries(entries, available, keepMetadata), entries.size)
                }
                ensureActive()
                if (owner != sync.owner) return@launch
                when {
                    result.total == 0 -> error = R.string.playlist_import_empty
                    result.tracks.isEmpty() -> error = R.string.playlist_import_no_matches
                    else -> {
                        dialogOpen = false
                        pending = result
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: PlaylistFileTooLarge) {
                error = R.string.playlist_import_file_too_large
            } catch (_: Exception) {
                error = R.string.playlist_transfer_failed
            } finally {
                if (importJob == coroutineContext[Job]) importJob = null
            }
        }
        importJob?.start()
    }

    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && dialogOpen && !dialogClosing && owner != null && fileLookup == null) {
            fileLookup = importScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val display = withContext(Dispatchers.IO) {
                        try {
                            context.contentResolver.displayName(uri).orEmpty()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            ""
                        }
                    }
                    if (owner == sync.owner) {
                        file = uri
                        fileName = display.ifBlank { uri.lastPathSegment?.substringAfterLast('/').orEmpty() }
                        name = fileName.substringBeforeLast('.').take(255)
                        error = 0
                    }
                } finally {
                    if (fileLookup == coroutineContext[Job]) fileLookup = null
                }
            }
            fileLookup?.start()
        }
    }
    HeaderButton(R.drawable.playlist_import, R.string.playlist_import) {
        if (!busy) {
            error = 0
            dialogClosing = false
            dialogOpen = true
        }
    }
    if (dialogOpen) {
        val url = source.playlistUrl(link)
        GlassDialog(onDismissRequest = { dialogOpen = false }, onDismissStart = {
            dialogClosing = true
            importJob?.cancel()
            importJob = null
            fileLookup?.cancel()
            fileLookup = null
        },
            title = { Text(stringResource(R.string.playlist_import)) },
            text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PageSelector(listOf(R.string.playlist_import_file, R.string.playlist_import_link),
                            if (fromLink) 1 else 0, enabled = !busy) {
                            fromLink = it == 1
                            error = 0
                        }
                        if (fromLink) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                PlaylistSource.entries.forEach { option ->
                                    GlassFilterChip(source == option, {
                                        if (source != option) {
                                            source = option
                                            link = ""
                                            error = 0
                                        }
                                    }, { Text(option.label) }, enabled = !busy)
                                }
                            }
                            if (source == PlaylistSource.Spotify) SpotifyImportHelp()
                            val invalidLink = link.isNotBlank() && url == null
                            AppTextField(link, { link = it.take(2048); error = 0 }, Modifier.fillMaxWidth(),
                                enabled = !busy, singleLine = true,
                                isError = invalidLink,
                                supportingText = if (invalidLink) {
                                    { Text(stringResource(R.string.playlist_import_invalid_link)) }
                                } else null,
                                label = { Text(stringResource(R.string.playlist_link_help)) },
                                placeholder = { Text(source.example) })
                            if (source == PlaylistSource.Spotify) Text(stringResource(R.string.spotify_import_details))
                            PlaylistLinkOptions(source, music, busy) { chosen ->
                                load { music.publicPlaylist(chosen) }
                            }
                        } else {
                            Text(fileName.ifBlank { stringResource(R.string.playlist_file_empty) })
                            Text(stringResource(R.string.playlist_file_formats), style = MaterialTheme.typography.bodySmall)
                            SecondaryButton(onClick = { open.launch(arrayOf("*/*")) }, enabled = !busy) {
                                Text(stringResource(R.string.playlist_choose_file))
                            }
                            AppTextField(name, { name = it.take(255) }, Modifier.fillMaxWidth(), enabled = !busy,
                                label = { Text(stringResource(R.string.playlist_name)) }, singleLine = true)
                        }
                    }
                    if (busy) {
                        Text(stringResource(R.string.playlist_import_loading),
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    if (error != 0) Text(stringResource(error),
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                DialogAction(stringResource(R.string.playlist_import_action),
                    enabled = !busy && !dialogClosing && (if (fromLink) url != null else file != null)) {
                    if (fromLink) {
                        url?.let { load { music.publicPlaylist(it) } }
                    } else file?.let { uri ->
                        val selectedName = fileName
                        val playlistName = name.trim()
                        load(keepMetadata = selectedName.endsWith(".csv", ignoreCase = true)) {
                            val input = checkNotNull(context.contentResolver.openInputStream(uri)).source().buffer()
                            val text = input.use {
                                if (it.request(PLAYLIST_FILE_LIMIT + 1L)) throw PlaylistFileTooLarge()
                                it.readUtf8()
                            }
                            playlistName to parsePlaylistFile(selectedName, text)
                        }
                    }
                }
            })
    }

    pending?.let { result ->
        val fallback = stringResource(R.string.playlist_imported_name)
        var name by remember(result) { mutableStateOf(result.name.ifBlank { fallback }) }
        GlassDialog(onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.playlist_import)) },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.playlist_import_report, result.tracks.size, result.total))
                    AppTextField(name, { name = it.take(255) }, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.playlist_name)) },
                        singleLine = true)
                }
            }, confirmButton = { confirm ->
                DialogAction(stringResource(R.string.save),
                    enabled = name.isNotBlank() && result.tracks.isNotEmpty()) {
                    confirm {
                        sync.edit {
                            val uid = playlist(name)
                            result.tracks.forEach { add(uid, recording(it).uid) }
                        }
                        file = null
                        fileName = ""
                        link = ""
                    }
                }
            })
    }
}

@Composable
private fun SpotifyImportHelp() {
    val browser = LocalUriHandler.current
    Text(stringResource(R.string.spotify_import_csv))
    FlowRow {
        QuietButton({ browser.openUri("https://exportify.net") }) { Text("Exportify ↗") }
        QuietButton({ browser.openUri("https://www.tunemymusic.com/transfer/spotify-to-file") }) { Text("TuneMyMusic ↗") }
    }
}

@Composable
private fun PlaylistLinkOptions(source: PlaylistSource, music: OnlineMusic, busy: Boolean, load: (String) -> Unit) {
    if (source != PlaylistSource.YouTube && source != PlaylistSource.SoundCloud) return
    val profile = music.playlistProfile(source)
    if (profile.isBlank()) {
        Text(stringResource(R.string.playlist_profile_prompt, source.label))
        return
    }
    Text(stringResource(R.string.playlist_profile_collections))
    var attempt by remember(source, profile) { mutableIntStateOf(0) }
    val collections by key(source, profile, attempt) {
        produceState<Result<List<ImportCollection>>?>(null) {
            value = try {
                Result.success(runInterruptible(Dispatchers.IO) { music.profilePlaylists(source, profile) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
    if (source == PlaylistSource.SoundCloud) {
        ImportCollectionRow(stringResource(R.string.favorites), busy) { load("$profile/likes") }
    }
    val result = collections
    if (result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else if (result.isFailure) {
        Text(stringResource(R.string.playlist_profile_failed))
        QuietButton(onClick = { attempt++ }, enabled = !busy) { Text(stringResource(R.string.retry)) }
    }
    else if (result.getOrNull().isNullOrEmpty()) Text(stringResource(R.string.playlist_profile_empty))
    result?.getOrNull()?.forEach { row ->
        ImportCollectionRow(row.title, busy) { load(row.url) }
    }
}

@Composable
private fun ImportCollectionRow(title: String, busy: Boolean, import: () -> Unit) {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        QuietButton(onClick = import, enabled = !busy) { Text(stringResource(R.string.playlist_import_action)) }
    }
}

@Composable
internal fun rememberPlaylistExport(row: SyncRow): () -> Unit =
    rememberPlaylistExport(row.owner, row.text("name"), row.uid)

@Composable
internal fun rememberPlaylistExport(owner: String, title: String, playlistUid: String? = null): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sync = LocalCollection.current
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/x-mpegurl")) { uri ->
        if (uri != null && sync.owner == owner) {
            val cloud = sync.snapshot
            val hidden = sync.hiddenPlaylistItemRemovalIds
            val index = sync.deviceIndex()
            scope.launch {
                val success = try {
                    runInterruptible(Dispatchers.IO) {
                        val links = if (playlistUid == null) cloud.favorites else cloud.items[playlistUid].orEmpty()
                        val entries = links.filterNot { it.uid in hidden }.mapNotNull { item ->
                            val record = cloud.records[item.text("recording")] ?: return@mapNotNull null
                            val local = index?.match(record)?.takeIf { it.provider.isBlank() }?.let { track ->
                                context.contentResolver.displayName(Uri.parse(track.uri))
                            }
                            record to (local ?: exportLocation(record))
                        }
                        checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use {
                            it.write(exportM3u(entries))
                        }
                    }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { false }
                Toast.makeText(context, if (success) R.string.playlist_exported else R.string.playlist_transfer_failed,
                    Toast.LENGTH_SHORT).show()
            }
        }
    }
    return { save.launch(title.replace('/', '_').replace('\\', '_') + ".m3u8") }
}
