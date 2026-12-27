package app.zerodb.player

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.ItemEntrance
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type
import app.zerodb.player.ui.theme.entering

private enum class LibrarySection(val label: Int, val icon: Int) {
    Tracks(R.string.tracks, R.drawable.note), Albums(R.string.albums, R.drawable.album),
    Artists(R.string.artists, R.drawable.artist),
}

/** The whole collection on one page: the music of the phone, then the liked songs with the playlists. With [offlineOnly] only downloaded playlists. */
@Composable
internal fun CollectionScreen(
    playback: Playback?,
    offlineOnly: Boolean = false,
    rootRequest: Int = 0,
    openAccount: () -> Unit,
    openSearch: () -> Unit,
) {
    val device by deviceLibraryStore().state.collectAsStateWithLifecycle()
    val library = device.library
    val sync = LocalCollection.current
    val owner = sync.owner
    var section by key(rootRequest) { rememberSaveable { mutableStateOf<LibrarySection?>(null) } }
    var selectedPlaylist by key(rootRequest) { rememberSaveable(owner) { mutableStateOf<String?>(null) } }
    var likedSongsOpen by key(rootRequest) { rememberSaveable(owner) { mutableStateOf(false) } }
    LaunchedEffect(library, owner) { sync.setLibrary(library) }

    section?.let { opened ->
        val close = { section = null }
        OpenPage("music", close) { LibraryMusic(opened, playback, openSearch, close) }
    }
    if (owner != null && likedSongsOpen) {
        val close = { likedSongsOpen = false }
        OpenPage("liked", close) {
            CloudShelf(Shelf.Favorites, library, playback, selectPlaylist = {}, openAlbum = {}, closeLikedSongs = close)
        }
    }
    val playlist = selectedPlaylist?.let { id -> sync.snapshot.playlists.find { it.uid == id } }
    if (playlist != null) {
        OpenPage("playlist", { selectedPlaylist = null }) {
            CloudShelf(Shelf.Playlists, library, playback, playlist, { selectedPlaylist = it }, {})
        }
    }

    val tiles: @Composable () -> Unit = {
        val saved = if (owner != null) sync.snapshot.albums.size else 0
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), Arrangement.spacedBy(Dimens.spaceXs)) {
            LibrarySection.entries.forEach { row ->
                val count = when (row) {
                    LibrarySection.Tracks -> library?.tracks?.size
                    LibrarySection.Albums -> library?.albums?.size?.plus(saved) ?: saved.takeIf { it > 0 }
                    LibrarySection.Artists -> library?.artists?.size
                }
                LibrarySectionTile(row, count, Modifier.weight(1f).fillMaxHeight()) { section = row }
            }
        }
    }
    if (owner != null) CloudShelf(Shelf.Playlists, library, playback, selectPlaylist = { selectedPlaylist = it }, openAlbum = {},
        offlineOnly = offlineOnly, above = tiles.takeIf { !offlineOnly }, rootRequest = rootRequest,
        openLikedSongs = { likedSongsOpen = true })
    else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = Dimens.screenInset, end = Dimens.screenInset,
        top = Dimens.spaceXs + LocalHeaderInset.current, bottom = Dimens.spaceXs + LocalDockInset.current)) {
        if (!offlineOnly) item("tiles") { tiles() }
        item("login") {
            EmptyState(R.drawable.artist, R.string.login, R.string.login_hint, centered = false) {
                PrimaryButton(onClick = openAccount) { Text(stringResource(R.string.login)) }
            }
        }
    }
}

@Composable
private fun LibrarySectionTile(section: LibrarySection, count: Int?, modifier: Modifier, open: () -> Unit) {
    val palette = LocalPalette.current
    Column(modifier.panel(open).padding(horizontal = Dimens.spaceXs, vertical = Dimens.spaceMd),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
        IconBadge(section.icon)
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(section.label), style = Type.cap, fontWeight = FontWeight.SemiBold, color = palette.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(count?.toString() ?: "—", style = Type.cap, color = palette.secondary, maxLines = 1)
        }
    }
}

/** Tracks, albums or artists of the phone; the albums also hold the saved ones of the account. */
@Composable
private fun LibraryMusic(section: LibrarySection, playback: Playback?, openSearch: () -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    val permission = audioLibraryPermission
    val scanner = deviceLibraryStore()
    val device by scanner.state.collectAsStateWithLifecycle()
    val localLibrary = device.library
    val refresh = { scanner.refresh(context, force = true) }
    val permissions = remember(context) { context.getSharedPreferences("library_access", android.content.Context.MODE_PRIVATE) }
    var requested by remember(permissions, permission) { mutableStateOf(permissions.getBoolean(permission, false)) }
    val sync = LocalCollection.current
    val owner = sync.owner
    // Opens on the albums there are.
    var savedAlbums by rememberSaveable(owner) {
        mutableStateOf(localLibrary?.albums.isNullOrEmpty() && sync.snapshot.albums.isNotEmpty())
    }
    var openedAlbum by rememberSaveable(owner) { mutableStateOf<String?>(null) }
    var selectedGroup by rememberSaveable { mutableStateOf<Long?>(null) }
    var filterOpen by rememberSaveable { mutableStateOf(false) }
    var filterText by rememberSaveable { mutableStateOf("") }
    var focusFilter by remember { mutableStateOf(false) }
    val listState = rememberSaveableStateHolder()
    val albumSectionsAvailable = section == LibrarySection.Albums && owner != null && sync.snapshot.albums.isNotEmpty()
    val showSaved = albumSectionsAvailable && savedAlbums
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        requested = true
        permissions.edit().putBoolean(permission, true).apply()
        scanner.refresh(context)
    }
    val savedAlbum = if (showSaved) openedAlbum?.let { id -> sync.snapshot.albums.find { it.uid == id } } else null
    val isArtist = section == LibrarySection.Artists
    val groups = when (section) {
        LibrarySection.Artists -> localLibrary?.artists.orEmpty()
        LibrarySection.Albums -> localLibrary?.albums.orEmpty()
        else -> emptyList()
    }
    val group = if (!showSaved) selectedGroup?.let { id -> groups.find { it.id == id } } else null
    if (savedAlbum != null) {
        OpenPage("album", { openedAlbum = null }) {
            AlbumScreen(savedAlbum.savedRelease(), playback, syncStatus = true) { openedAlbum = null }
        }
    }
    if (group != null) {
        val close = { selectedGroup = null }
        val representative = group.tracks.first()
        val count = stringResource(R.string.track_count, group.tracks.size)
        val subtitle = if (isArtist) count else listOf(representative.artist, count).filter(String::isNotBlank).joinToString(" · ")
        OpenPage("group", close) {
            CollectionDetail(group.name, subtitle, representative.uri,
                if (isArtist) CoverStyle.ArtistDetail else CoverStyle.Player, playback, group.tracks, close) {
                if (playback != null) libraryRows(group.tracks, playback)
            }
        }
    }

    val canRefresh = device.granted && !showSaved
    val canFilter = canRefresh && localLibrary != null && localLibrary.tracks.isNotEmpty()
    val query = if (canFilter) filterText.trim() else ""
    val terms = remember(query) {
        if (query.isEmpty()) emptyList() else query.split(Regex("\\s+")).filter(String::isNotEmpty)
    }
    val visibleTracks = remember(localLibrary, terms, section) {
        val tracks = localLibrary?.tracks.orEmpty()
        if (terms.isEmpty() || section != LibrarySection.Tracks) tracks else tracks.filter { row ->
            terms.all { term -> row.title.contains(term, ignoreCase = true) ||
                row.artist.contains(term, ignoreCase = true) || row.album.contains(term, ignoreCase = true) }
        }
    }
    val visibleGroups = remember(groups, terms, isArtist) {
        if (terms.isEmpty()) groups else groups.filter { row ->
            terms.all { term -> row.name.contains(term, ignoreCase = true) ||
                (!isArtist && row.tracks.first().artist.contains(term, ignoreCase = true)) }
        }
    }
    val resultCount = when (section) {
        LibrarySection.Tracks -> visibleTracks.size
        LibrarySection.Albums, LibrarySection.Artists -> visibleGroups.size
    }
    val clearFilter = {
        filterOpen = false
        filterText = ""
        focusFilter = false
    }
    BackHandler(enabled = canFilter && filterOpen, onBack = clearFilter)
    UseDetailHeader()
    Column(Modifier.fillMaxSize().imePadding()) {
        HeaderControls {
            ScreenHeader(stringResource(section.label), leading = { BackButton(close) }, trailing = {
                if (canFilter && !filterOpen) HeaderButton(R.drawable.search, R.string.library_search) {
                    filterOpen = true
                    focusFilter = true
                }
            })
            if (albumSectionsAvailable) {
                FlowRow(
                    Modifier.fillMaxWidth().selectableGroup().padding(horizontal = Dimens.screenInset).entering(index = 1),
                    horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
                ) {
                    GlassFilterChip(!savedAlbums, label = { Text(stringResource(R.string.device)) }, onClick = { savedAlbums = false })
                    GlassFilterChip(savedAlbums, label = { Text(stringResource(R.string.saved)) }, onClick = {
                        clearFilter()
                        savedAlbums = true
                    })
                }
            }
            if (canFilter) {
                val count = when (section) {
                    LibrarySection.Albums -> stringResource(R.string.library_album_count, resultCount)
                    LibrarySection.Artists -> stringResource(R.string.library_artist_count, resultCount)
                    LibrarySection.Tracks -> stringResource(R.string.track_count, resultCount)
                }
                Row(
                    Modifier.fillMaxWidth().padding(start = Dimens.screenInset, end = Dimens.spaceXs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (filterOpen) LibraryFilterField(filterText, { filterText = it }, clearFilter, Modifier.weight(1f),
                        focusFilter, onFocused = { focusFilter = false })
                    else Text(count, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = Type.cap)
                    LibraryRefresh(device.scanning, refresh = refresh)
                }
            }
            if (canRefresh && device.failed && localLibrary != null && localLibrary.tracks.isNotEmpty()) {
                Text(
                    stringResource(R.string.scan_failed),
                    Modifier.padding(horizontal = Dimens.screenInset, vertical = Dimens.spaceXs),
                    color = MaterialTheme.colorScheme.error,
                    style = Type.cap,
                )
            }
        }

        when {
            showSaved -> listState.SaveableStateProvider("saved") {
                CloudShelf(Shelf.Saved, localLibrary, playback, selectPlaylist = {}, openAlbum = { openedAlbum = it })
            }
            !device.granted -> EmptyState(R.drawable.note, R.string.library_permission_title, R.string.access, Modifier.weight(1f)) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    PrimaryButton(onClick = { request.launch(permission) }) { Text(stringResource(R.string.allow)) }
                    if (requested) QuietButton(onClick = {
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            "package:${context.packageName}".toUri()))
                    }) { Text(stringResource(R.string.app_settings)) }
                    QuietButton(onClick = openSearch) { Text(stringResource(R.string.search_online)) }
                }
            }
            device.failed && localLibrary?.tracks.isNullOrEmpty() -> EmptyState(
                R.drawable.note, R.string.scan_failed, modifier = Modifier.weight(1f),
            ) {
                PrimaryButton(onClick = refresh) { Text(stringResource(R.string.retry)) }
            }
            localLibrary == null -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(32.dp))
            }
            localLibrary.tracks.isEmpty() -> EmptyState(
                R.drawable.note, R.string.empty_music_title, R.string.empty_music_hint, Modifier.weight(1f),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    PrimaryButton(onClick = refresh, enabled = !device.scanning) { Text(stringResource(R.string.refresh)) }
                    QuietButton(onClick = openSearch) { Text(stringResource(R.string.search_online)) }
                }
            }
            resultCount == 0 -> EmptyState(
                R.drawable.search, R.string.search_empty, R.string.library_filter_empty, Modifier.weight(1f),
            ) {
                QuietButton(onClick = clearFilter) { Text(stringResource(R.string.search_clear)) }
            }
            playback == null -> Text(stringResource(R.string.connecting),
                Modifier.padding(top = LocalHeaderInset.current).padding(Dimens.spaceLg))
            else -> listState.SaveableStateProvider("device-$section-${query.isNotEmpty()}") {
                if (section == LibrarySection.Tracks) ItemEntrance {
                    LazyColumn(contentPadding = PaddingValues(top = Dimens.spaceXs + LocalHeaderInset.current,
                        bottom = Dimens.spaceXs + LocalDockInset.current)) {
                        libraryRows(visibleTracks, playback)
                    }
                } else LibraryGrid {
                    itemsIndexed(visibleGroups, key = { _, row -> row.id }) { index, row ->
                        val first = row.tracks.first()
                        val subtitle = if (isArtist) stringResource(R.string.track_count, row.tracks.size) else first.artist
                        LibraryTile(first.uri, row.name, subtitle, artist = isArtist, entranceIndex = index,
                            reserveTextSpace = true) { selectedGroup = row.id }
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryFilterField(
    text: String,
    change: (String) -> Unit,
    close: () -> Unit,
    modifier: Modifier,
    focus: Boolean,
    onFocused: () -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(focus) {
        if (focus) {
            withFrameNanos { }
            focusRequester.requestFocus()
            keyboard?.show()
            onFocused()
        }
    }
    SearchField(text, change, label = stringResource(R.string.library_filter),
        placeholder = stringResource(R.string.library_filter), clearLabel = R.string.library_filter_close,
        modifier = modifier.focusRequester(focusRequester), alwaysClosable = true, imeAction = ImeAction.Done,
        clear = {
            focusManager.clearFocus()
            close()
        }, submit = { focusManager.clearFocus() })
}

@Composable
private fun LibraryRefresh(scanning: Boolean, refresh: () -> Unit) {
    AppIconButton(onClick = refresh, enabled = !scanning) {
        if (scanning) CircularProgressIndicator(Modifier.size(Dimens.icon), strokeWidth = 2.dp)
        else Icon(painterResource(R.drawable.refresh_artwork), stringResource(R.string.refresh), Modifier.size(Dimens.icon))
    }
}

internal fun LazyListScope.libraryRows(tracks: List<Track>, playback: Playback) {
    itemsIndexed(tracks, key = { _, row -> row.uri }) { i, row ->
        TrackRow(row, active = playback.current?.mediaId == row.uri, entranceIndex = i) { playback.start(tracks, i) }
    }
}
