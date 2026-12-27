package app.zerodb.player

import android.widget.Toast
import android.util.LruCache
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.ItemEntrance
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type
import app.zerodb.player.ui.theme.entering

internal enum class Shelf { Playlists, Favorites, History, Saved }

@Composable
fun SyncStatus() {
    val sync = LocalCollection.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        val status = when {
            sync.running -> stringResource(R.string.syncing)
            sync.status != 0 -> stringResource(sync.status)
            else -> null
        }
        if (status != null) {
            Text(status, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = Type.cap, color = LocalPalette.current.secondary)
        } else Spacer(Modifier.weight(1f))
        if (sync.failed) QuietButton(onClick = { sync.request(now = true) }, enabled = !sync.running) {
            Text(stringResource(R.string.retry))
        }
    }
}

@Composable
internal fun CloudShelf(
    shelf: Shelf,
    library: Library?,
    playback: Playback?,
    playlist: SyncRow? = null,
    selectPlaylist: (String?) -> Unit,
    openAlbum: (String) -> Unit,
    offlineOnly: Boolean = false,
    /** Stands above the playlists. */
    above: (@Composable () -> Unit)? = null,
    openLikedSongs: (() -> Unit)? = null,
    closeLikedSongs: (() -> Unit)? = null,
    rootRequest: Int = 0,
) {
    val sync = LocalCollection.current
    val cloud = sync.snapshot
    val context = LocalContext.current
    val owner = sync.owner
    var smartUid by key(rootRequest) { rememberSaveable(owner) { mutableStateOf<String?>(null) } }
    var editingSmart by remember { mutableStateOf<SmartPlaylistDef?>(null) }
    var creatingSmart by remember { mutableStateOf(false) }
    val showSmart = shelf == Shelf.Playlists && playlist == null && !offlineOnly
    var smartDefs by remember(context, showSmart) {
        mutableStateOf(if (showSmart) SmartPlaylistStore.load(context) else emptyList())
    }
    val smartLists = if (showSmart) {
        produceState(emptyList<SmartPlaylistResult>(), smartDefs, cloud, library) {
            value = withContext(Dispatchers.Default) { evaluateSmartPlaylists(smartDefs, cloud, library) }
        }.value
    } else emptyList()
    val playlistListState = rememberLazyListState()
    val openSmart = smartUid?.let { uid -> smartLists.find { it.def.uid == uid } }
    if (openSmart != null) {
        OpenPage("smart", { smartUid = null }) {
            SmartPlaylistDetail(
                playlist = openSmart,
                playback = playback,
                onEdit = { editingSmart = openSmart.def },
                onDelete = {
                    smartDefs = SmartPlaylistStore.delete(context, smartDefs, openSmart.def.uid)
                    smartUid = null
                },
                close = { smartUid = null },
            )
            if (editingSmart != null) {
                SmartPlaylistEditorSheet(
                    initial = editingSmart,
                    cloud = cloud,
                    dismiss = { editingSmart = null },
                    save = { updated ->
                        smartDefs = SmartPlaylistStore.upsert(context, smartDefs, updated)
                        editingSmart = null
                    },
                )
            }
        }
    }
    if (shelf == Shelf.Playlists && playlist == null) {
        if (creatingSmart) {
            SmartPlaylistEditorSheet(
                initial = null,
                cloud = cloud,
                dismiss = { creatingSmart = false },
                save = { created ->
                    val saved = SmartPlaylistStore.upsert(context, smartDefs, created)
                    smartDefs = saved
                    creatingSmart = false
                    smartUid = saved.lastOrNull()?.uid
                },
            )
        }
        val storage = musicStorage()
        val selected = storage.selected
        val likedSongsId = owner?.let(::likedSongsOfflineId)
        val showLikedSongs = openLikedSongs != null && (!offlineOnly || likedSongsId != null && likedSongsId in selected)
        val playlists = remember(offlineOnly, owner, cloud.playlists, selected) {
            if (offlineOnly) cloud.playlists.filter { owner != null && "$owner/${it.uid}" in selected }
            else cloud.playlists
        }
        ItemEntrance { LazyColumn(
            Modifier.fillMaxWidth(),
            state = playlistListState,
            contentPadding = PaddingValues(start = Dimens.screenInset, end = Dimens.screenInset,
                top = Dimens.spaceXs + LocalHeaderInset.current, bottom = Dimens.spaceXs + LocalDockInset.current),
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
        ) {
            if (above != null) item(key = "library-sections") { above() }
            if (!offlineOnly) item(key = "playlist-shelf-header") {
                ShelfHeading(R.string.playlists) {
                    PlaylistImportActions(library)
                    NewPlaylistButton()
                }
            }
            if (showLikedSongs) item(key = "liked-songs-tile") {
                val downloaded = if (likedSongsId != null && likedSongsId in selected) {
                    val saved = storage.available
                    produceState(false, cloud, library, saved) {
                        value = withContext(Dispatchers.Default) {
                            val tracks = cloud.favorites.mapNotNull { item ->
                                cloud.records[item.text("recording")]?.let { record ->
                                    library?.index?.match(record) ?: record.onlineTrack()
                                }
                            }
                            val eligible = tracks.filter { supportsPinnedOffline(it.provider) }
                            tracks.size == cloud.favorites.size && eligible.isNotEmpty() &&
                                eligible.all { it.availableOffline(saved) }
                        }
                    }.value
                } else false
                LikedSongsTile(cloud.favorites.size, downloaded, openLikedSongs)
            }
            if (playlists.isEmpty() && (!showLikedSongs || !offlineOnly)) {
                item(key = "playlist-shelf-empty") {
                    if (offlineOnly) {
                        EmptyState(
                            R.drawable.download,
                            R.string.playlist_offline_empty,
                            R.string.playlist_offline_empty_hint,
                            centered = false,
                        )
                    } else EmptyShelf(shelf, centered = false)
                }
            }
            itemsIndexed(playlists, key = { _, list -> list.uid }) { index, list ->
                PlaylistTile(list, cloud, library, entranceIndex = index, asRow = true,
                    offlineId = owner?.let { "$it/${list.uid}" }, showOfflineStatus = offlineOnly) {
                    sync.markPlaylistOpened(list.uid)
                    selectPlaylist(list.uid)
                }
            }
            if (showSmart) {
                item(key = "smart-playlist-heading") {
                    ShelfHeading(R.string.playlist_smart, R.string.smart_rule_hint) {
                        HeaderButton(R.drawable.add, R.string.smart_editor_new) { creatingSmart = true }
                    }
                }
                itemsIndexed(smartLists, key = { _, list -> "smart:${list.def.uid}" }) { _, item ->
                    SmartPlaylistRow(item) { smartUid = item.def.uid }
                }
            }
        } }
        return
    }
    if (playlist == null && closeLikedSongs == null && shelf != Shelf.History) HeaderControls { SyncStatus() }
    if (shelf == Shelf.Saved) {
        if (cloud.albums.isEmpty()) EmptyShelf(shelf)
        else LibraryGrid {
            gridItemsIndexed(cloud.albums, key = { _, album -> album.uid }) { index, album ->
                val release = album.savedRelease()
                Column {
                    LibraryTile(release.uri, release.title, release.artist, entranceIndex = index) { openAlbum(album.uid) }
                    RemoveAlbum(album)
                }
            }
        }
        return
    }
    val pending = sync.pendingPlaylistItemRemovals
    val hiddenIds = sync.hiddenPlaylistItemRemovalIds
    var historyFilter by rememberSaveable(owner) { mutableStateOf(HistoryFilter()) }
    val clock = if (shelf == Shelf.History) rememberPhoneClock() else null
    val history = remember(cloud, historyFilter, clock) {
        clock?.let { historyRows(cloud, historyFilter, it.today, it.zone) }
    }
    val links = remember(cloud, shelf, playlist?.uid, hiddenIds, history) {
        when (shelf) {
            Shelf.Favorites -> cloud.favorites
            Shelf.History -> history?.rows.orEmpty()
            else -> cloud.items[playlist?.uid].orEmpty().filterNot { it.uid in hiddenIds }
        }
    }
    val listState = if (shelf == Shelf.History) {
        remember(links.firstOrNull()?.uid, historyFilter) { LazyListState() }
    } else rememberLazyListState()
    if (history != null && clock != null) {
        var sorting by remember { mutableStateOf(false) }
        HeaderControls {
            Column {
                if (cloud.history.isNotEmpty()) HistoryBar(history, historyFilter, listState, clock) { sorting = true }
                // History stays quiet while the sync is fine.
                if (sync.status != 0 && sync.status != R.string.synced) SyncStatus()
            }
        }
        if (sorting) HistorySheet(historyFilter, history.rows.size, clock, { historyFilter = it }) { sorting = false }
        if (links.isEmpty() && cloud.history.isNotEmpty()) {
            HistoryNotFound { historyFilter = HistoryFilter() }
            return
        }
    }
    val index = remember(library) { library?.index ?: TrackIndex(emptyList()) }
    val matches = remember(index, links, cloud) {
        val resolved = HashMap<String, Track>()
        links.map { row ->
            val id = row.text("recording")
            val record = cloud.records[id] ?: return@map null
            resolved.getOrPut(id) { index.match(record) ?: record.onlineTrack() }
        }
    }
    val queue = remember(matches) { matches.filterNotNull() }
    val playlistCoverUris = remember(queue, playlist != null) {
        if (playlist == null) emptyList() else queue.map { it.uri }.distinct()
    }
    var refreshingArtwork by remember(playlist?.uid) { mutableStateOf(false) }
    val app = LocalContext.current.applicationContext as ZeroApplication
    val storage = musicStorage()
    val offlineId = when {
        owner != null && playlist != null -> "$owner/${playlist.uid}"
        owner != null && closeLikedSongs != null -> likedSongsOfflineId(owner)
        else -> null
    }
    val failedKeys = offlineId?.let(storage::failedTrackKeys).orEmpty()
    val failedLinks = remember(links, matches, failedKeys) {
        if (failedKeys.isEmpty()) emptySet()
        else links.mapIndexedNotNull { i, link ->
            val key = matches[i]?.onlineKey ?: return@mapIndexedNotNull null
            link.uid.takeIf { key in failedKeys }
        }.toSet()
    }
    var failedOnly by rememberSaveable(offlineId) { mutableStateOf(false) }
    val filteringFailures = failedOnly && failedLinks.isNotEmpty()
    LaunchedEffect(failedLinks.isEmpty()) {
        if (failedLinks.isEmpty()) failedOnly = false
    }
    val hasDragHandle = owner != null && !filteringFailures && (playlist != null || shelf == Shelf.Favorites)
    val moveItem by rememberUpdatedState<(String, String) -> Unit> { from, to ->
        sync.edit {
            if (playlist != null) movePlaylistItem(playlist.uid, from, to)
            else moveFavorite(from, to)
        }
    }
    val reorder = rememberRowReorder(listState, listOf(playlist?.uid, shelf, owner), remember(links) { links.map { it.uid } }) { from, to ->
        moveItem(links[from].uid, links[to].uid)
    }
    val previewIds = reorder.preview
    val palette = LocalPalette.current
    // Only a drag preview or a filtered playlist changes the original row order.
    val linkIndices = remember(links, previewIds != null || filteringFailures) {
        if (previewIds == null && !filteringFailures) null
        else buildMap<String, Int>(links.size) { links.forEachIndexed { index, row -> put(row.uid, index) } }
    }
    val visibleRows = remember(links, previewIds, linkIndices, filteringFailures, failedLinks) {
        if (filteringFailures) return@remember links.filter { it.uid in failedLinks }
        val ids = previewIds ?: return@remember links
        val draggedIds = ids.toSet()
        ids.mapNotNull { id -> linkIndices?.get(id)?.let(links::get) } + links.filterNot { it.uid in draggedIds }
    }
    val linkRow: @Composable (Int, SyncRow) -> Unit = { visibleIndex, row ->
        val i = linkIndices?.getValue(row.uid) ?: visibleIndex
        val entranceIndex = i.takeIf { shelf == Shelf.History }
        val rec = cloud.records[row.text("recording")]
        val track = matches[i]
        val active = track != null && playback?.current?.mediaId == track.uri
        val failed = row.uid in failedLinks
        val moveUp: (() -> Unit)? = if (hasDragHandle && i > 0) ({
            moveItem(row.uid, links[i - 1].uid)
        }) else null
        val moveDown: (() -> Unit)? = if (hasDragHandle && i < links.lastIndex) ({
            moveItem(row.uid, links[i + 1].uid)
        }) else null
        val trailing: (@Composable () -> Unit)? = if (history != null && clock != null) ({
            HistoryTime(row, history, clock)
        }) else null
        val rowContent: @Composable () -> Unit = {
            if (track != null) {
                TrackRow(track, active = active,
                    downloaded = !failed && track.onlineKey?.let { it in storage.available } == true,
                    status = track.onlineKey?.takeIf { failed || it !in storage.available }?.let { stringResource(
                        when {
                            failed -> R.string.offline_tile_failed
                            shelf == Shelf.History && track.provider.isBlank() -> R.string.no_local_copy_try_online
                            else -> R.string.online_label
                        }) },
                    statusError = failed, record = rec, link = row, entranceIndex = entranceIndex,
                    moveUp = moveUp, moveDown = moveDown,
                    hasDragHandle = hasDragHandle, trailing = trailing,
                    play = playback?.let { controller -> { controller.start(queue, matches.take(i).count { it != null }) } })
            } else {
                TrackRow(null, status = stringResource(R.string.no_copy), record = rec, link = row,
                    entranceIndex = entranceIndex, moveUp = moveUp, moveDown = moveDown, hasDragHandle = hasDragHandle,
                    trailing = trailing)
            }
        }
        if (hasDragHandle) {
            Row(reorder.lift(row.uid).fillMaxWidth().padding(horizontal = Dimens.spaceXs)
                .background(if (active) palette.glassSelected else Color.Transparent,
                    RoundedCornerShape(Dimens.radiusMedium)),
                verticalAlignment = Alignment.CenterVertically) {
                ReorderHandle(reorder, row.uid, moveUp, moveDown)
                Box(Modifier.weight(1f)) { rowContent() }
            }
        } else rowContent()
    }
    val rows: LazyListScope.() -> Unit = {
        if (links.isEmpty()) item { EmptyShelf(shelf, centered = false, inPlaylist = playlist != null) }
        val days = history?.days.orEmpty()
        if (clock == null || days.isEmpty()) itemsIndexed(visibleRows, key = { _, row -> row.uid }) { i, row -> linkRow(i, row) }
        else days.forEachIndexed { index, day ->
            // The first day is named in the header.
            if (index > 0) item(key = "day:${day.date}", contentType = "day") { HistoryDayHeading(day.date, clock) }
            items(day.count, key = { links[day.start + it].uid }) { linkRow(day.start + it, links[day.start + it]) }
        }
    }
    if (playlist == null && closeLikedSongs == null && links.isEmpty()) EmptyShelf(shelf)
    else if (playlist == null && closeLikedSongs == null) ItemEntrance {
        val list: @Composable (Dp) -> Unit = { room ->
            LazyColumn(state = listState, contentPadding = PaddingValues(top = LocalHeaderInset.current,
                bottom = LocalDockInset.current + room), content = rows)
        }
        if (history != null) BackToTop(listState) { list(BackToTopRoom) } else list(0.dp)
    }
    else Box(Modifier.fillMaxSize()) {
        val canUndoRemoval = playlist != null && pending.values.any { it.text("playlist") == playlist.uid }
        val streamingOnly = queue.count { !supportsPinnedOffline(it.provider) }
        val eligibleTotal = links.size - streamingOnly
        CollectionDetail(
            playlist?.text("name") ?: stringResource(R.string.favorites), playlistSummary(links.size, queue),
            queue.firstOrNull()?.uri.takeIf { playlist != null },
            if (playlist == null) CoverStyle.LikedSongs else CoverStyle.PlaylistDetail, playback, queue,
            close = closeLikedSongs ?: { selectPlaylist(null) }, coverUris = playlistCoverUris, listState = listState,
            bottomBar = if (canUndoRemoval) Dimens.touchTarget + Dimens.spaceXs else 0.dp,
            headerActions = if (offlineId != null && eligibleTotal > 0 && offlineId !in storage.selected) ({
                OutlinedIconButton(onClick = tap { storage.select(offlineId, true) }, modifier = Modifier.size(Dimens.touchTarget),
                    colors = IconButtonDefaults.outlinedIconButtonColors(containerColor = palette.track,
                        contentColor = palette.accent), border = BorderStroke(1.dp, palette.trackRim)) {
                    Icon(painterResource(R.drawable.download), stringResource(R.string.download_list), Modifier.size(Dimens.icon))
                }
            }) else null,
            playlistMenu = if (playlist != null) ({
                PlaylistActions(
                    playlist,
                    refreshingArtwork = refreshingArtwork,
                    refreshArtwork = if (playlistCoverUris.isNotEmpty() && cloud.onlineMetadata) ({
                        refreshingArtwork = true
                        app.artwork.refresh(playlistCoverUris) { updated, total ->
                            refreshingArtwork = false
                            Toast.makeText(app, app.getString(R.string.playlist_artwork_result, updated, total),
                                Toast.LENGTH_SHORT).show()
                        }
                    }) else null,
                )
            }) else if (owner != null && links.isNotEmpty()) ({ LikedSongsMenu(owner) }) else null,
        ) {
            item("playlist-controls") {
                if (playlist != null) SyncStatus()
                if (offlineId != null && links.isNotEmpty()) {
                    OfflineControls(storage, offlineId, queue, streamingOnly, eligibleTotal, playback)
                }
                if (failedLinks.isNotEmpty()) {
                    GlassFilterChip(
                        selected = filteringFailures,
                        onClick = { failedOnly = !filteringFailures },
                        label = { Text(stringResource(R.string.offline_failed_tracks_filter, failedLinks.size)) },
                        modifier = Modifier.padding(horizontal = Dimens.screenInset),
                    )
                }
            }
            rows()
            if (canUndoRemoval) item("playlist-undo-inset") { Spacer(Modifier.height(Dimens.touchTarget)) }
        }
        if (canUndoRemoval) {
            Surface(Modifier.align(Alignment.BottomCenter).padding(horizontal = Dimens.screenInset)
                .padding(bottom = Dimens.spaceXs + LocalDockInset.current).fillMaxWidth(), shape = PanelShape) {
                Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceMd), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.track_removed), Modifier.weight(1f))
                    QuietButton(onClick = { sync.undoPlaylistItemRemovals(playlist.uid) }) {
                        Text(stringResource(R.string.undo))
                    }
                }
            }
        }
    }
}

@Composable
private fun ShelfHeading(title: Int, hint: Int? = null, actions: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = Dimens.spaceMd), Arrangement.spacedBy(Dimens.spaceXs), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(title), Modifier.semantics { heading() }, style = Type.h3)
            if (hint != null) Text(stringResource(hint), style = Type.cap, color = LocalPalette.current.secondary)
        }
        actions()
    }
}

@Composable
private fun LikedSongsTile(count: Int, downloaded: Boolean, open: () -> Unit) {
    MediaRow(stringResource(R.string.favorites), pluralStringResource(R.plurals.playlist_track_count, count, count),
        cover = { Cover(null, it, CoverStyle.LikedSongsRow) },
        badge = if (downloaded) ({ DownloadedIcon() }) else null, open = open)
}

@Composable
private fun LikedSongsMenu(owner: String) {
    var expanded by remember { mutableStateOf(false) }
    val export = rememberPlaylistExport(owner, title = stringResource(R.string.liked_songs))
    Box {
        AppIconButton(onClick = { expanded = true }) {
            Icon(painterResource(R.drawable.more_horizontal), stringResource(R.string.playlist_actions))
        }
        MoreMenu(expanded, { expanded = false }) {
            ActionMenuItem(stringResource(R.string.playlist_export), R.drawable.playlist_export) {
                expanded = false
                export()
            }
        }
    }
}
internal class PlaylistPreview(val tracks: List<Track>) {
    val uris = tracks.map { it.uri }.distinct()
    val eligible = tracks.count { supportsPinnedOffline(it.provider) }
}

internal class PlaylistPreviewModel : ViewModel() {
    private var cloud: CollectionSnapshot? = null
    private var library: Library? = null
    private var cache = LruCache<Pair<String, Set<String>>, PlaylistPreview>(48)

    fun previews(snapshot: CollectionSnapshot, local: Library?): LruCache<Pair<String, Set<String>>, PlaylistPreview> {
        if (cloud !== snapshot || library !== local) {
            cloud = snapshot
            library = local
            cache = LruCache(48)
        }
        return cache
    }
}

@Composable
internal fun PlaylistTile(
    playlist: SyncRow, cloud: CollectionSnapshot, library: Library?, modifier: Modifier = Modifier,
    entranceIndex: Int = 0, asRow: Boolean = false, reserveTextSpace: Boolean = false,
    offlineId: String? = null, showOfflineStatus: Boolean = false, open: () -> Unit,
) {
    val allItems = cloud.items[playlist.uid].orEmpty()
    val hiddenIds = if (offlineId != null) LocalCollection.current.hiddenPlaylistItemRemovalIds else emptySet()
    val items = remember(allItems, hiddenIds) {
        if (hiddenIds.isEmpty()) allItems else allItems.filterNot { it.uid in hiddenIds }
    }
    val previews = viewModel<PlaylistPreviewModel>().previews(cloud, library)
    val previewKey = playlist.uid to hiddenIds
    val preview = previews.get(previewKey) ?: key(previews, previewKey) {
        produceState<PlaylistPreview?>(null) {
            if (value == null) {
                val result = withContext(Dispatchers.Default) {
                    PlaylistPreview(items.mapNotNull { item ->
                        ensureActive()
                        val record = cloud.records[item.text("recording")] ?: return@mapNotNull null
                        library?.index?.match(record) ?: record.onlineTrack()
                    })
                }
                previews.put(previewKey, result)
                value = result
            }
        }.value
    }
    val tracks = preview?.tracks.orEmpty()
    val uris = preview?.uris.orEmpty()
    val trackCount = stringResource(R.string.track_count, items.size)
    val storage = if (offlineId != null) musicStorage() else null
    val eligibleTracks = preview?.eligible ?: 0
    val eligibleTotal = if (preview == null) 0 else items.size - (tracks.size - eligibleTracks)
    val progress = if (storage != null && offlineId != null) {
        offlinePlaylistProgress(storage, offlineId, tracks, eligibleTotal)
    } else null
    val caption = if (showOfflineStatus && progress != null) {
        val count = if (progress.ready == items.size) trackCount
        else stringResource(R.string.offline_tile_progress, progress.ready, eligibleTotal)
        "${stringResource(progress.status.caption)}\n$count"
    } else trackCount
    if (!asRow) {
        LibraryTile(uris.firstOrNull(), playlist.text("name"), caption, entranceIndex = entranceIndex,
            modifier = modifier, coverStyle = CoverStyle.Playlist, coverUris = uris,
            reserveTextSpace = reserveTextSpace, open = open)
    } else {
        MediaRow(playlist.text("name"), caption, cover = { Cover(uris.firstOrNull(), it, CoverStyle.PlaylistRow, uris) },
            modifier = modifier.entering(entranceIndex, item = true),
            badge = if (progress?.status == OfflinePlaylistStatus.Available) ({ DownloadedIcon() }) else null,
            trailing = {
                PlaylistActions(playlist, modifier = Modifier.size(Dimens.touchTarget), offlineId = offlineId,
                    canDownload = eligibleTracks > 0, canRetryDownload = progress?.status == OfflinePlaylistStatus.Failed)
            }, open = open)
    }
}

@Composable
internal fun DownloadedIcon() {
    Icon(painterResource(R.drawable.download), stringResource(R.string.downloaded),
        Modifier.size(16.dp), tint = LocalPalette.current.accent)
}

internal fun SyncRow.savedRelease(): Release =
    Release(uid.removePrefix("deezer:"), text("title"), text("artist"), text("cover"), false)

@Composable
internal fun playlistSummary(count: Int, tracks: List<Track>): String {
    val countText = pluralStringResource(R.plurals.playlist_track_count, count, count)
    if (count == 0 || count != tracks.size || tracks.any { it.duration <= 0L }) return countText
    val minutes = tracks.sumOf { it.duration } / 60_000
    val duration = when {
        minutes == 0L -> stringResource(R.string.playlist_under_minute)
        minutes < 60 -> stringResource(R.string.playlist_minutes, minutes)
        else -> stringResource(R.string.playlist_hours_minutes, minutes / 60, minutes % 60)
    }
    return stringResource(R.string.playlist_summary, countText, duration)
}

@Composable
private fun EmptyShelf(shelf: Shelf, centered: Boolean = true, inPlaylist: Boolean = false) {
    val icon = when (shelf) {
        Shelf.Playlists -> R.drawable.playlists
        Shelf.Favorites -> R.drawable.heart
        Shelf.History, Shelf.Saved -> R.drawable.note
    }
    val hint = when (shelf) {
        Shelf.Playlists -> if (inPlaylist) R.string.empty_playlist_tracks_hint else R.string.empty_playlists_hint
        Shelf.Favorites -> R.string.empty_favorites_hint
        Shelf.History -> R.string.empty_history_hint
        Shelf.Saved -> R.string.empty_saved_albums_hint
    }
    EmptyState(icon, R.string.empty_cloud, hint, centered = centered)
}
