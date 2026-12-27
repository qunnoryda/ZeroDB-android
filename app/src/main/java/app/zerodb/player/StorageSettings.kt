package app.zerodb.player

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import app.zerodb.player.ui.theme.Dimens
import java.text.NumberFormat
import kotlinx.coroutines.*

@Composable
fun musicStorage() = (LocalContext.current.applicationContext as ZeroApplication).storage

@Composable
fun StorageSettings(openOfflinePlaylists: () -> Unit) {
    val context = LocalContext.current
    val storage = musicStorage()
    val collection = LocalCollection.current
    val owner = collection.owner
    val working = storage.working
    val currentPlaylist = if (owner != null && working != null) {
        collection.snapshot.playlists.firstOrNull { "$owner/${it.uid}" == working }
            ?.text("name")?.takeIf(String::isNotBlank)
    } else null
    val failedCount = if (owner == null) 0 else storage.failedLists.count { it.startsWith("$owner/") }
    LaunchedEffect(storage) {
        withContext(Dispatchers.IO) {
            while (isActive) {
                storage.measure()
                delay(2000)
            }
        }
    }
    var confirm by remember { mutableStateOf(false) }
    SettingsContent(spacing = Dimens.spaceSm) {
        SettingsRow(stringResource(R.string.temporary_audio, Formatter.formatFileSize(context, storage.temporary))) {
            Text(stringResource(R.string.cache_limit), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                for (size in listOf(128, 512, 1024, 2048, 4096)) {
                    GlassFilterChip(storage.limit == size, { storage.resize(size) },
                        { Text(stringResource(R.string.size_mb, size)) })
                }
            }
            SecondaryButton(onClick = storage::clear, enabled = storage.temporary > 0) {
                Text(stringResource(R.string.clear_temp))
            }
        }
        SettingsRow(stringResource(R.string.saved_audio, Formatter.formatFileSize(context, storage.saved)),
            stringResource(R.string.offline_info)) {
            if (working != null) {
                if (currentPlaylist != null) {
                    Text(currentPlaylist, style = MaterialTheme.typography.titleSmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                ActiveDownloadStatus(storage.percent)
            }
            if (failedCount > 0) {
                Text(
                    stringResource(R.string.offline_failed_count, failedCount),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                SecondaryButton(onClick = openOfflinePlaylists) {
                    Text(stringResource(R.string.offline_selected_count, storage.selected.size))
                }
                if (storage.selected.isNotEmpty()) QuietButton({ confirm = true }) {
                    Text(stringResource(R.string.remove_downloads))
                }
            }
        }
    }
    if (confirm) GlassDialog(
        onDismissRequest = { confirm = false },
        text = { Text(stringResource(R.string.confirm_downloads)) },
        confirmButton = { confirmAction ->
            DialogAction(stringResource(R.string.remove), destructive = true) { confirmAction(storage::removeDownloads) }
        }
    )
}

internal enum class OfflinePlaylistStatus(val caption: Int) {
    Available(R.string.offline_tile_available),
    Downloading(R.string.offline_tile_downloading),
    Failed(R.string.offline_tile_failed),
    Queued(R.string.offline_tile_queued),
    Waiting(R.string.offline_tile_waiting),
}

internal data class OfflinePlaylistProgress(val ready: Int, val status: OfflinePlaylistStatus)

@Composable
internal fun offlinePlaylistProgress(
    storage: MusicStorage,
    list: String,
    tracks: List<Track>,
    eligibleTotal: Int,
): OfflinePlaylistProgress? {
    if (eligibleTotal <= 0 || list !in storage.selected) return null
    val saved = storage.available
    val ready = remember(tracks, saved) { tracks.count { it.availableOffline(saved) } }
    val working = storage.working
    val status = when {
        ready >= eligibleTotal -> OfflinePlaylistStatus.Available
        working == list -> OfflinePlaylistStatus.Downloading
        list in storage.failedLists -> OfflinePlaylistStatus.Failed
        working != null -> OfflinePlaylistStatus.Queued
        else -> OfflinePlaylistStatus.Waiting
    }
    return OfflinePlaylistProgress(ready, status)
}

@Composable
fun OfflineControls(
    storage: MusicStorage,
    list: String,
    tracks: List<Track>,
    streamingOnly: Int,
    eligibleTotal: Int,
    playback: Playback?,
) {
    val progress = offlinePlaylistProgress(storage, list, tracks, eligibleTotal)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = Dimens.screenInset),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
    ) {
        if (streamingOnly > 0) Text(stringResource(R.string.catalog_streaming_only), style = MaterialTheme.typography.bodySmall)
        if (list in storage.selected) {
            if (progress != null) {
                Text(stringResource(R.string.offline_progress, progress.ready, eligibleTotal))
                when (progress.status) {
                    OfflinePlaylistStatus.Available -> DownloadStatusText(R.string.downloaded)
                    OfflinePlaylistStatus.Downloading -> ActiveDownloadStatus(storage.percent)
                    OfflinePlaylistStatus.Failed -> DownloadStatusText(R.string.offline_failed, error = true)
                    OfflinePlaylistStatus.Queued -> DownloadStatusText(R.string.offline_queued)
                    OfflinePlaylistStatus.Waiting -> DownloadStatusText(R.string.offline_waiting)
                }
            }
            var removing by remember(list) { mutableStateOf(false) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                if (playback != null && progress != null && progress.ready in 1 until tracks.size) {
                    SecondaryButton(onClick = {
                        val saved = storage.available
                        playback.startCollection(tracks.filter { it.availableOffline(saved) }, shuffled = false)
                    }) {
                        Text(stringResource(R.string.play_available_offline))
                    }
                }
                if (progress?.status == OfflinePlaylistStatus.Failed) {
                    QuietButton({ storage.retry(list) }) { Text(stringResource(R.string.offline_retry)) }
                }
                QuietButton({ removing = true }) { Text(stringResource(R.string.offline_remove)) }
            }
            if (removing) ConfirmOfflineRemoval(onDismiss = { removing = false }) {
                storage.select(list, false)
            }
        }
    }
}

@Composable
internal fun ConfirmOfflineRemoval(onDismiss: () -> Unit, onRemove: () -> Unit) {
    GlassDialog(
        onDismissRequest = onDismiss,
        text = { Text(stringResource(R.string.confirm_offline_remove)) },
        confirmButton = { confirm ->
            DialogAction(stringResource(R.string.remove), destructive = true) { confirm(onRemove) }
        },
    )
}

@Composable
private fun DownloadStatusText(label: Int, error: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Text(
        stringResource(label),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (error) colors.error else colors.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun ActiveDownloadStatus(percent: Int) {
    if (percent < 0) {
        DownloadStatusText(R.string.offline_downloading)
        LinearProgressIndicator(Modifier.fillMaxWidth())
    } else {
        val progress = percent.coerceAtMost(100) / 100f
        val locale = LocalConfiguration.current.locales[0]
        val formatter = remember(locale) { NumberFormat.getPercentInstance(locale) }
        Text(stringResource(R.string.offline_downloading_percent, formatter.format(progress)),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
    }
}
