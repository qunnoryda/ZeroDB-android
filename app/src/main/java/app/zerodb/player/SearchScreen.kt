package app.zerodb.player

import android.net.ConnectivityManager
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type
import app.zerodb.player.ui.theme.entering

internal enum class Catalog(val label: Int, val provider: String? = null) {
    Youtube(R.string.yt, YOUTUBE), YoutubeMusic(R.string.yt_music, YOUTUBE_MUSIC),
    SoundCloud(R.string.sc, SOUND), Computer(R.string.computer, SERVER),
    Jamendo(R.string.jamendo, JAMENDO), InternetArchive(R.string.internet_archive, ARCHIVE),
    Audius(R.string.audius, AUDIUS), Albums(R.string.dz_albums), Playlists(R.string.dz_lists)
}

private val SearchTypeLabels = listOf(R.string.tracks, R.string.albums, R.string.playlists)

internal data class SearchRequest(val catalog: Catalog, val query: String, val settingsRevision: Int = 0)

internal data class SearchResults(val tracks: List<Track>, val releases: List<Release>) {
    val isEmpty get() = tracks.isEmpty() && releases.isEmpty()
}

internal class SearchViewModel : ViewModel() {
    val cache = SearchCache<SearchRequest, SearchResults>()
}

internal class AlbumViewModel : ViewModel() {
    var loaded by mutableStateOf<Pair<Release, List<Track>>?>(null)
}

@Composable
internal fun SearchScreen(playback: Playback?, rootRequest: Int, settings: (SourcePage) -> Unit) {
    val context = LocalContext.current
    val music = (context.applicationContext as ZeroApplication).music
    val connection = remember(context) { context.getSystemService(ConnectivityManager::class.java) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val searchField = remember { FocusRequester() }
    var trackSource by rememberSaveable { mutableStateOf(Catalog.Youtube) }
    var catalog by rememberSaveable { mutableStateOf(Catalog.Youtube) }
    var query by rememberSaveable { mutableStateOf("") }
    val history = remember(context) { RecentSearchHistory(context) }
    var recentQueries by remember(history) { mutableStateOf(history.read()) }
    var attempt by rememberSaveable { mutableIntStateOf(0) }
    var immediate by rememberSaveable { mutableStateOf(false) }
    val model: SearchViewModel = viewModel()
    val term = query.trim()
    val settingsRevisions by music.searchSettings.collectAsState()
    val settingsRevision = when (catalog) {
        Catalog.Computer -> settingsRevisions.server
        Catalog.Jamendo -> settingsRevisions.jamendo
        else -> 0
    }
    val request = SearchRequest(catalog, if (immediate || term.length >= 2) term else "", settingsRevision)
    val cached = remember(request, attempt) { model.cache[request] }
    var results by remember(request, attempt) { mutableStateOf(cached?.tracks.orEmpty()) }
    var albums by remember(request, attempt) { mutableStateOf(cached?.releases.orEmpty()) }
    var opened by key(rootRequest) { rememberSaveable(stateSaver = releaseSaver) { mutableStateOf<Release?>(null) } }
    var sourcesOpen by rememberSaveable { mutableStateOf(false) }
    var typesOpen by rememberSaveable { mutableStateOf(false) }
    val list = key(request, attempt) { rememberLazyListState() }
    val grid = key(request, attempt) { rememberLazyGridState() }
    var busy by remember(request, attempt) { mutableStateOf(cached == null && request.query.isNotEmpty()) }
    var error by remember(request, attempt) { mutableIntStateOf(if (cached?.isEmpty == true) R.string.search_empty else 0) }
    fun editQuery() {
        searchField.requestFocus()
        keyboard?.show()
    }

    fun retry() {
        immediate = true
        model.cache.remove(request)
        attempt++
    }

    fun search(rememberQuery: Boolean = true) {
        focus.clearFocus()
        val entered = query.trim()
        if (rememberQuery && entered.isNotEmpty()) {
            recentQueries = history.record(entered)
        }
        immediate = true
        if (request.query == entered && request.catalog == catalog && error != 0) retry()
    }
    fun selectCatalog(next: Catalog) {
        if (next == catalog) return
        if (next.provider != null) trackSource = next
        catalog = next
        search(rememberQuery = false)
    }

    LaunchedEffect(request, attempt) {
        if (cached != null) return@LaunchedEffect
        val provider = request.catalog.provider
        try {
            if (request.query.isNotEmpty() && !immediate) {
                val debounce = if (provider == ARCHIVE || provider == SOUND) 150L else 100L
                withTimeoutOrNull(debounce) { snapshotFlow { immediate }.first { it } }
            }
            if (provider == SERVER && withContext(Dispatchers.IO) {
                    runCatching { music.server() }.getOrNull() == null }) {
                error = R.string.need_server
                return@LaunchedEffect
            }
            if (provider == JAMENDO && music.jamendoClientId().isEmpty()) {
                error = R.string.need_jamendo
                return@LaunchedEffect
            }
            if (request.query.isEmpty()) return@LaunchedEffect

            if (provider == null) {
                albums = runNetworkSearch { network ->
                    Deezer.search(request.query, request.catalog == Catalog.Playlists, network).distinctBy { it.id }
                }
            } else {
                searchTrackUpdates { publish ->
                    if (provider == ARCHIVE) {
                        AdditionalCatalogs.searchArchive(request.query, 20, publish)
                    } else {
                        runNetworkSearch { network ->
                            music.search(provider, request.query, network = network, onResults = publish)
                        }
                    }
                }
                    .collect { results = it }
            }
            val response = SearchResults(results, albums)
            val ttlSeconds = when {
                response.isEmpty -> 15L
                provider == SERVER || provider == JAMENDO -> 30L
                else -> 300L
            }
            model.cache.put(request, response, TimeUnit.SECONDS.toNanos(ttlSeconds))
            if (response.isEmpty) error = R.string.search_empty
        } catch (e: CancellationException) {
            throw e
        } catch (_: JamendoClientIdRejected) {
            error = R.string.jamendo_id_rejected
        } catch (_: Exception) {
            error = when {
                connection?.activeNetwork == null -> R.string.search_offline
                request.catalog == Catalog.Youtube || request.catalog == Catalog.SoundCloud -> R.string.search_error_yt
                else -> R.string.search_error
            }
        } finally { busy = false }
    }
    opened?.let { album ->
        OpenPage("album", { opened = null }) { AlbumScreen(album, playback) { opened = null } }
    }
    val selectedType = when (catalog) {
        Catalog.Albums -> 1
        Catalog.Playlists -> 2
        else -> 0
    }
    Column(Modifier.fillMaxSize().imePadding()) {
        val colors = MaterialTheme.colorScheme
        HeaderControls { Column {
            Column(
                Modifier.fillMaxWidth().entering(index = 1)
                    .padding(horizontal = Dimens.screenInset, vertical = Dimens.spaceXs),
                verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
            ) {
                val hint = when (catalog) {
                    Catalog.Albums -> R.string.search_album_hint
                    Catalog.Playlists -> R.string.search_playlist_hint
                    else -> R.string.try_search
                }
                SearchField(
                    value = query,
                    onValueChange = {
                        if (it.trim() != query.trim()) immediate = false
                        query = it
                    },
                    label = stringResource(R.string.search),
                    placeholder = stringResource(hint),
                    clearLabel = R.string.search_clear,
                    modifier = Modifier.fillMaxWidth().focusRequester(searchField),
                    clear = {
                        query = ""
                        immediate = false
                        editQuery()
                    },
                    submit = { search() },
                )
                val openSource: (() -> Unit)? = if (catalog.provider != null) ({
                    focus.clearFocus()
                    sourcesOpen = true
                }) else null
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                    SearchControl(R.string.search_type_label, SearchTypeLabels[selectedType],
                        Modifier.weight(1f).fillMaxHeight(), expanded = typesOpen,
                        dismiss = { typesOpen = false }, open = {
                            focus.clearFocus()
                            typesOpen = true
                        }) {
                        val title = stringResource(R.string.search_type_label)
                        Column(Modifier.fillMaxWidth().selectableGroup().semantics { paneTitle = title }) {
                            val searchTypes = listOf(trackSource, Catalog.Albums, Catalog.Playlists)
                            SearchTypeLabels.forEachIndexed { index, label ->
                                ChoiceMenuItem(stringResource(label), selectedType == index) {
                                    typesOpen = false
                                    selectCatalog(searchTypes[index])
                                }
                            }
                        }
                    }
                    SearchControl(R.string.search_source, if (openSource != null) catalog.label else R.string.source_deezer,
                        Modifier.weight(1f).fillMaxHeight(), expanded = sourcesOpen, dismiss = { sourcesOpen = false },
                        open = openSource) {
                        SearchSourceOptions(trackSource) {
                            sourcesOpen = false
                            selectCatalog(it)
                        }
                    }
                }
            }
            val status = Modifier.padding(horizontal = Dimens.screenInset, vertical = Dimens.spaceXs)
                .semantics { liveRegion = LiveRegionMode.Polite }
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = Dimens.screenInset))
                Text(stringResource(R.string.search_in_source, stringResource(request.catalog.label)), status,
                    style = Type.cap, color = colors.onSurfaceVariant)
            }
            val count = results.size + albums.size
            if (!busy && count > 0) {
                Text(pluralStringResource(R.plurals.search_results_count, count, count), status,
                    style = Type.cap, color = colors.onSurfaceVariant)
            }
            if (error != 0 && results.isNotEmpty()) {
                Row(status, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(error), Modifier.weight(1f), style = Type.cap)
                    QuietButton(onClick = ::retry) { Text(stringResource(R.string.retry)) }
                }
            }
        } }
        when {
            results.isNotEmpty() -> OnlineTracks(results, playback, list)
            busy -> Unit
            error == R.string.search_empty -> EmptyState(
                R.drawable.search, R.string.search_empty, R.string.search_empty_hint, Modifier.weight(1f),
            ) {
                SecondaryButton(onClick = ::editQuery) { Text(stringResource(R.string.search_change_query)) }
            }
            error != 0 -> {
                val needsSetup = error in setOf(R.string.need_server, R.string.need_jamendo, R.string.jamendo_id_rejected)
                EmptyState(
                    if (needsSetup) R.drawable.settings else R.drawable.search,
                    if (needsSetup) R.string.sources else R.string.search_unavailable, error,
                    Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    if (!needsSetup && request.query.isNotBlank()) PrimaryButton(onClick = ::retry) {
                        Text(stringResource(R.string.retry))
                    }
                    if (needsSetup || error == R.string.search_error_yt) {
                        SecondaryButton(onClick = {
                            settings(if (error == R.string.need_server) SourcePage.Server else SourcePage.Online)
                        }) { Text(stringResource(R.string.search_open_settings)) }
                    }
                }
            }
            term.isEmpty() && recentQueries.isNotEmpty() -> RecentSearches(
                recentQueries, clear = { recentQueries = history.clear() },
                remove = { recentQueries = history.remove(it) },
            ) {
                query = it
                search()
            }
            term.isEmpty() && !keyboardVisible -> EmptyState(
                R.drawable.search, R.string.search_title, when (catalog) {
                    Catalog.Albums -> R.string.search_albums_body
                    Catalog.Playlists -> R.string.search_playlists_body
                    else -> R.string.search_body
                }, Modifier.weight(1f),
            )
            albums.isEmpty() -> Unit
            catalog == Catalog.Albums -> LibraryGrid(state = grid, animateItems = false) {
                gridItemsIndexed(albums, key = { _, album -> album.id }) { _, album ->
                    LibraryTile(album.uri, album.title, album.artist) { opened = album }
                }
            }
            else -> LazyColumn(state = list, contentPadding = PaddingValues(start = Dimens.screenInset,
                end = Dimens.screenInset, top = LocalHeaderInset.current, bottom = Dimens.spaceXs + LocalDockInset.current),
                verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                itemsIndexed(albums, key = { _, album -> album.id }) { _, album ->
                    MediaRow(album.title, album.artist, cover = { Cover(album.uri, it, CoverStyle.PlaylistRow) }) {
                        opened = album
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchControl(
    label: Int, value: Int, modifier: Modifier = Modifier, expanded: Boolean, dismiss: () -> Unit,
    open: (() -> Unit)?,
    menu: @Composable () -> Unit,
) {
    val palette = LocalPalette.current
    val shape = RoundedCornerShape(Dimens.radiusLarge)
    val face = SolidColor(palette.track)
    val triggerAlpha by menuAnchorAlpha(expanded)
    val interactions = remember { MutableInteractionSource() }
    val action = if (open == null) Modifier else Modifier
        .glassReaction(interactions, Dimens.radiusLarge)
    Box(modifier) {
        val click = if (open == null) Modifier else Modifier.clickable(
            interactionSource = interactions, indication = null, role = Role.Button, onClick = tap(open),
        )
        Row(Modifier.fillMaxSize().heightIn(min = 54.dp).graphicsLayer { alpha = triggerAlpha }
            .then(action).clip(shape).background(face).border(1.dp, palette.trackRim, shape).then(click)
            .padding(horizontal = Dimens.spaceSm, vertical = Dimens.spaceXs),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(label), style = Type.fine, color = palette.secondary)
                Text(stringResource(value), style = Type.body, color = palette.text, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
            }
            if (open != null) Icon(painterResource(R.drawable.chevron_down), null,
                Modifier.size(16.dp), tint = palette.accent)
        }
        MoreMenu(expanded, dismiss, anchorFace = face) { menu() }
    }
}

@Composable
private fun RecentSearches(queries: List<String>, clear: () -> Unit, remove: (String) -> Unit, search: (String) -> Unit) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = Dimens.screenInset, end = Dimens.screenInset,
            top = LocalHeaderInset.current, bottom = Dimens.spaceXs + LocalDockInset.current),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
    ) {
        item("heading") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.search_recent_queries), Modifier.weight(1f).semantics { heading() },
                    style = Type.h3)
                AppIconButton(onClick = clear) {
                    Icon(painterResource(R.drawable.delete), stringResource(R.string.search_clear_recent),
                        Modifier.size(Dimens.icon))
                }
            }
        }
        itemsIndexed(queries, key = { _, query -> "query-$query" }) { _, query ->
            Row(
                Modifier.fillMaxWidth().panel(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f).clickable(role = Role.Button, onClick = tap { search(query) })
                        .heightIn(min = Dimens.touchTarget).padding(horizontal = Dimens.spaceSm, vertical = Dimens.spaceXs),
                    horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(R.drawable.search), null, Modifier.size(Dimens.icon),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(query, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = Type.body)
                }
                AppIconButton(onClick = { remove(query) }) {
                    Icon(painterResource(R.drawable.close), stringResource(R.string.search_remove_recent_query, query),
                        Modifier.size(Dimens.icon))
                }
            }
        }
    }
}

@Composable
private fun SearchSourceOptions(
    selected: Catalog, select: (Catalog) -> Unit,
) {
    val sources = remember { Catalog.entries.filter { it.provider != null } }
    val title = stringResource(R.string.search_choose_source)
    Column(Modifier.fillMaxWidth().selectableGroup().semantics { paneTitle = title }) {
        sources.forEach { catalog ->
            ChoiceMenuItem(stringResource(catalog.label), catalog == selected) { select(catalog) }
        }
    }
}

@Composable
internal fun AlbumScreen(album: Release, playback: Playback?, syncStatus: Boolean = false, close: () -> Unit) {
    val sync = LocalCollection.current
    val model: AlbumViewModel = viewModel()
    val loaded = model.loaded?.takeIf { it.first == album }?.second
    val tracks = loaded.orEmpty()
    var error by remember(album) { mutableIntStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(album, attempt) {
        error = 0
        if (loaded?.isNotEmpty() == true) return@LaunchedEffect
        try {
            val result = runInterruptible(Dispatchers.IO) { Deezer.tracks(album) }
            model.loaded = album to result
            if (result.isEmpty()) error = R.string.search_empty
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { error = R.string.search_error }
    }
    val available = if (error == 0) tracks else emptyList()
    val count = if (available.isEmpty()) "" else stringResource(R.string.track_count, available.size)
    val subtitle = listOf(album.artist, count).filter(String::isNotBlank).joinToString(" · ")
    CollectionDetail(album.title, subtitle, album.uri,
        if (album.playlist) CoverStyle.PlaylistDetail else CoverStyle.Player, playback, available, close) {
        item("catalog-controls") {
            if (syncStatus) SyncStatus()
            Column(Modifier.padding(horizontal = Dimens.screenInset)) {
                if (!album.playlist && sync.owner != null && sync.snapshot.albums.none { it.uid == "deezer:${album.id}" }) {
                    QuietButton(onClick = { sync.edit { saveAlbum(album) } }) { Text(stringResource(R.string.save_album)) }
                }
                Text(stringResource(R.string.catalog_hint), Modifier.padding(vertical = Dimens.spaceXs),
                    style = Type.cap, color = LocalPalette.current.secondary)
                if (error != 0) {
                    Text(stringResource(error), Modifier.padding(vertical = Dimens.spaceXs))
                    QuietButton(onClick = { attempt++ }) { Text(stringResource(R.string.retry)) }
                } else if (available.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        onlineRows(available, playback, animateEntrance = !album.playlist)
    }
}

@Composable
private fun OnlineTracks(tracks: List<Track>, playback: Playback?, list: LazyListState) {
    LazyColumn(state = list, contentPadding = PaddingValues(top = LocalHeaderInset.current, bottom = LocalDockInset.current)) {
        onlineRows(tracks, playback, key = { _, track -> track.uri })
    }
}

private fun LazyListScope.onlineRows(
    tracks: List<Track>,
    playback: Playback?,
    key: ((Int, Track) -> Any)? = null,
    animateEntrance: Boolean = true,
) {
    itemsIndexed(tracks, key = key) { i, track ->
        val storage = musicStorage()
        val key = remember(track.uri) { audioKey(track.uri) }
        TrackRow(track, active = playback?.current?.mediaId == track.uri, entranceIndex = i.takeIf { animateEntrance },
            downloaded = key in storage.available,
            play = playback?.let { controller -> { controller.start(tracks, i) } })
    }
}
