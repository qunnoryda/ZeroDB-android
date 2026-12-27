package app.zerodb.player

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens

@Composable
private fun NameDialog(initial: String?, dismiss: () -> Unit, save: (String) -> Unit) {
    var name by remember { mutableStateOf(initial.orEmpty()) }
    GlassDialog(onDismissRequest = dismiss,
        title = { Text(stringResource(if (initial == null) R.string.new_playlist else R.string.rename_playlist)) },
        text = {
            AppTextField(name, { if (it.length <= maxOf(255, initial.orEmpty().length)) name = it },
                singleLine = true, label = { Text(stringResource(R.string.playlist_name)) })
        },
        confirmButton = { confirm ->
            DialogAction(stringResource(if (initial == null) R.string.create else R.string.save),
                enabled = name.isNotBlank()) { confirm { save(name) } }
        })
}

@Composable
fun NewPlaylistButton() {
    val sync = LocalCollection.current
    var open by remember { mutableStateOf(false) }
    HeaderButton(R.drawable.add, R.string.new_playlist) { open = true }
    if (open) NameDialog(null, { open = false }) { name -> sync.edit { playlist(name) } }
}

@Composable
private fun ConfirmRemoval(row: SyncRow, dismiss: () -> Unit) {
    val sync = LocalCollection.current
    val isList = row.kind == "playlist"
    GlassDialog(onDismissRequest = dismiss,
        title = { Text(stringResource(if (isList) R.string.delete_playlist else R.string.remove_album)) },
        text = { Text(stringResource(R.string.confirm_delete, row.text(if (isList) "name" else "title"))) },
        confirmButton = { confirm ->
            DialogAction(stringResource(R.string.remove), destructive = true) {
                confirm { sync.edit { remove(row) } }
            }
        })
}

@Composable
fun RemoveAlbum(row: SyncRow) {
    var confirm by remember { mutableStateOf(false) }
    QuietButton(onClick = { confirm = true }) { Text(stringResource(R.string.remove_album)) }
    if (confirm) ConfirmRemoval(row) { confirm = false }
}

@Composable
fun PlaylistActions(
    row: SyncRow,
    modifier: Modifier = Modifier,
    offlineId: String? = null,
    canDownload: Boolean = false,
    canRetryDownload: Boolean = false,
    refreshArtwork: (() -> Unit)? = null,
    refreshingArtwork: Boolean = false,
) {
    val sync = LocalCollection.current
    val storage = if (offlineId != null) musicStorage() else null
    val offlineSelected = storage != null && offlineId != null && offlineId in storage.selected
    var opened by rememberSaveable(row.uid) { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var removeDownload by remember(offlineId) { mutableStateOf(false) }
    Box {
        AppIconButton(onClick = { opened = true; menu = true }, modifier = modifier) {
            Icon(painterResource(R.drawable.more_horizontal), stringResource(R.string.playlist_actions))
        }
        if (!opened) return@Box
        val export = rememberPlaylistExport(row)
        MoreMenu(menu, { menu = false }) {
            if (storage != null && offlineId != null) {
                if (offlineSelected) {
                    if (canRetryDownload) {
                        ActionMenuItem(stringResource(R.string.offline_retry_download), R.drawable.download) {
                            menu = false
                            storage.retry(offlineId)
                        }
                    }
                    ActionMenuItem(stringResource(R.string.offline_remove), R.drawable.remove_item, destructive = true) {
                        menu = false
                        removeDownload = true
                    }
                } else if (canDownload) {
                    ActionMenuItem(stringResource(R.string.download_list), R.drawable.download) {
                        menu = false
                        storage.select(offlineId, true)
                    }
                }
            }
            if (refreshArtwork != null) {
                ActionMenuItem(
                    stringResource(if (refreshingArtwork) R.string.refreshing_artwork else R.string.refresh_playlist_artwork),
                    R.drawable.refresh_artwork, enabled = !refreshingArtwork,
                ) {
                    menu = false
                    refreshArtwork()
                }
            }
            ActionMenuItem(stringResource(R.string.rename_playlist), R.drawable.edit) { menu = false; rename = true }
            ActionMenuItem(stringResource(R.string.playlist_export), R.drawable.playlist_export) { menu = false; export() }
            MenuDivider()
            ActionMenuItem(stringResource(R.string.delete_playlist), R.drawable.delete, destructive = true) {
                menu = false
                confirm = true
            }
        }
    }
    if (rename) NameDialog(row.text("name"), { rename = false }) { sync.edit { playlist(it, row.uid) } }
    if (confirm) ConfirmRemoval(row) { confirm = false }
    if (removeDownload && storage != null && offlineId != null) {
        ConfirmOfflineRemoval(onDismiss = { removeDownload = false }) {
            storage.select(offlineId, false)
        }
    }
}

@Composable
private fun TrackMenuButton(open: () -> Unit) {
    AppIconButton(onClick = open, modifier = Modifier.size(Dimens.touchTarget)) {
        Icon(painterResource(R.drawable.more_horizontal),
            stringResource(R.string.track_actions), Modifier.size(Dimens.icon))
    }
}

@Composable
internal fun TrackActions(
    track: Track? = null,
    record: SyncRow? = null,
    link: SyncRow? = null,
    showHeart: Boolean = false,
    showMenu: Boolean = true,
    showLikedHeart: Boolean = true,
    rowMenu: MutableState<Boolean>? = null,
    moveUp: (() -> Unit)? = null,
    moveDown: (() -> Unit)? = null,
    allowQueue: Boolean = true,
    /** Without it only [rowMenu] opens the actions. */
    menuButton: Boolean = true,
) {
    // Keep the popup, sheet and picker state alive after the first interaction only.
    var menu by remember(track?.uri, record?.uid, link?.uid) { mutableStateOf<Boolean?>(null) }
    if (rowMenu != null && !showHeart && !showLikedHeart && showMenu && menu == null && !rowMenu.value) {
        if (menuButton) TrackMenuButton { menu = true }
        return
    }
    if (rowMenu?.value == true && menu == null) SideEffect { menu = false }
    val sync = LocalCollection.current
    val cloud = sync.snapshot
    val signedIn = sync.owner != null
    val coverUri = (track ?: record?.onlineTrack())?.uri?.takeIf { cloud.onlineMetadata }
    val playback = LocalPlayback.current.takeIf { allowQueue && track != null }
    if (!signedIn && (!showMenu || (coverUri == null && playback == null))) return
    val app = LocalContext.current.applicationContext as ZeroApplication
    val uid = record?.uid ?: track?.let(cloud::localRecord)?.uid ?: link?.text("recording")
    val liked = uid != null && cloud.aliases.id(uid) in cloud.liked
    val currentRating = cloud.ratingOf(uid)
    val label = stringResource(if (liked) R.string.unlike else R.string.like)
    fun CollectionEdits.id() = uid ?: recording(checkNotNull(track)).uid
    fun toggle() = sync.edit { favorite(id(), !liked) }
    if (signedIn && (showHeart || (showLikedHeart && liked))) {
        AppIconButton(onClick = { toggle() }) {
            Icon(painterResource(if (liked) R.drawable.liked else R.drawable.heart), label,
                tint = if (liked) MaterialTheme.colorScheme.primary else LocalContentColor.current)
        }
    }
    if (!showMenu) return
    fun dismissActions() {
        menu = false
        rowMenu?.value = false
    }
    var picker by remember { mutableStateOf(false) }
    var create by remember { mutableStateOf(false) }
    val menuPadding = PaddingValues(horizontal = if (rowMenu?.value == true) Dimens.spaceLg else Dimens.spaceSm)
    val menuItems: @Composable () -> Unit = {
        if (playback != null && track != null) {
            val enqueue = { next: Boolean ->
                dismissActions()
                val added = playback.enqueue(listOf(track), next)
                val result = when {
                    !added -> R.string.queue_add_failed
                    next -> R.string.queue_added_next
                    else -> R.string.queue_added_end
                }
                Toast.makeText(app, result, Toast.LENGTH_SHORT).show()
            }
            if (playback.current != null && !playback.shuffle) {
                ActionMenuItem(stringResource(R.string.queue_play_next), R.drawable.next, menuPadding) {
                    enqueue(true)
                }
            }
            ActionMenuItem(stringResource(R.string.queue_add_end), R.drawable.queue, menuPadding) {
                enqueue(false)
            }
            if (signedIn || coverUri != null) {
                MenuDivider(menuPadding)
            }
        }
        if (signedIn) {
            ActionMenuItem(label, if (liked) R.drawable.liked else R.drawable.heart, menuPadding) {
                dismissActions()
                toggle()
            }
            ActionMenuItem(stringResource(R.string.add_to), R.drawable.playlist_add, menuPadding) {
                dismissActions()
                picker = true
            }
            Row(
                Modifier.fillMaxWidth().padding(menuPadding).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    stringResource(R.string.track_rating),
                    Modifier.padding(end = Dimens.spaceXs),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                for (star in 1..5) {
                    val filled = star <= currentRating
                    val desc = stringResource(if (star == currentRating) R.string.clear_rating else R.string.set_rating, star)
                    AppIconButton(
                        onClick = {
                            dismissActions()
                            val next = if (star == currentRating) 0 else star
                            sync.edit { rating(id(), next) }
                        },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            painterResource(if (filled) R.drawable.star_filled else R.drawable.star),
                            desc,
                            Modifier.size(18.dp),
                            tint = if (filled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (coverUri != null || moveUp != null || moveDown != null) {
                MenuDivider(menuPadding)
            }
        }
        if (coverUri != null) ActionMenuItem(
            stringResource(R.string.refresh_track_artwork), R.drawable.refresh_artwork,
            padding = menuPadding, enabled = !app.artwork.refreshing(coverUri),
            onClick = {
                dismissActions()
                app.artwork.refresh(listOf(coverUri)) { updated, _ ->
                    val result = if (updated > 0) R.string.track_artwork_updated else R.string.track_artwork_failed
                    Toast.makeText(app, result, Toast.LENGTH_SHORT).show()
                }
            },
        )
        if (moveUp != null) ActionMenuItem(stringResource(R.string.move_track_up), R.drawable.arrow_up, menuPadding) {
            dismissActions()
            moveUp()
        }
        if (moveDown != null) ActionMenuItem(stringResource(R.string.move_track_down), R.drawable.arrow_down, menuPadding) {
            dismissActions()
            moveDown()
        }
        if (signedIn && link?.kind == "playlist_item") {
            MenuDivider(menuPadding)
            ActionMenuItem(stringResource(R.string.remove_item), R.drawable.remove_item, menuPadding, destructive = true) {
                dismissActions()
                sync.stagePlaylistItemRemoval(link)
            }
        }
    }
    Box {
        if (menuButton) TrackMenuButton { menu = true }
        MoreMenu(menu == true, { menu = false }) { menuItems() }
        if (rowMenu?.value == true) {
            GlassSheet(stringResource(R.string.track_actions), { rowMenu.value = false }, R.drawable.note) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    val title = track?.title ?: record?.text("title").orEmpty()
                    if (title.isNotBlank()) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceSm),
                            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Cover(track?.uri ?: coverUri, Modifier.size(Dimens.trackCover))
                            Column(Modifier.weight(1f)) {
                                Text(title, style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val artist = track?.artist ?: record?.text("artist").orEmpty()
                                if (artist.isNotBlank()) Text(artist, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    menuItems()
                    Spacer(Modifier.height(Dimens.spaceXs))
                }
            }
        }
    }
    if (picker) GlassSheet(stringResource(R.string.add_to), { picker = false }, R.drawable.playlist_add) {
        val placement = LocalPlaylistInsertPosition.current
        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(max = 360.dp),
            contentPadding = PaddingValues(vertical = Dimens.spaceXs)) {
            items(cloud.playlists, key = { it.uid }) { list ->
                ActionMenuItem(list.text("name"), R.drawable.playlists, PaddingValues(horizontal = Dimens.spaceLg)) {
                    picker = false
                    sync.edit { add(list.uid, id(), placement) }
                }
            }
        }
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceMd, vertical = Dimens.spaceXs),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs, Alignment.End)) {
            QuietButton(onClick = { picker = false }) { Text(stringResource(R.string.cancel)) }
            PrimaryButton(onClick = { picker = false; create = true }) {
                Icon(painterResource(R.drawable.add), null, Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(R.string.new_playlist))
            }
        }
    }
    if (create) NameDialog(null, { create = false }) { name ->
        sync.edit { add(playlist(name), id()) }
    }
}
