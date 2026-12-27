package app.zerodb.player

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.zerodb.player.ui.theme.Dimens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PlayerArtist(name: String, playback: Playback, close: () -> Unit) {
    val context = LocalContext.current
    val libraryTracks by produceState<List<Track>?>(null, name) {
        value = withContext(Dispatchers.IO) {
            try {
                context.scanMusic().artists
                    .filter { it.name.equals(name, ignoreCase = true) }
                    .flatMap { it.tracks }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
    val queue = playback.queue
    val queuedTracks = remember(queue, name) {
        queue.withIndex().filter { it.value.mediaMetadata.artist?.toString()?.equals(name, ignoreCase = true) == true }
    }
    val localTracks = libraryTracks.orEmpty()
    val fallbackTracks = remember(queuedTracks) { queuedTracks.map { it.value.localTrack(0) } }
    val tracks = localTracks.ifEmpty { fallbackTracks }
    CollectionDetail(name, stringResource(R.string.track_count, tracks.size),
        tracks.firstOrNull()?.uri, CoverStyle.ArtistDetail, playback, tracks, close) {
        if (localTracks.isNotEmpty()) libraryRows(localTracks, playback)
        else items(queuedTracks, key = { it.index }) { (index, item) ->
            val active = index == playback.index
            TrackRow(item.localTrack(if (active) playback.duration else 0), active = active) { playback.jump(index) }
        }
        if (libraryTracks != null && tracks.isEmpty()) {
            item { Text(stringResource(R.string.artist_no_tracks), Modifier.padding(Dimens.spaceLg)) }
        }
    }
}
