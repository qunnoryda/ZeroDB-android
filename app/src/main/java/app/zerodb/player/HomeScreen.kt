package app.zerodb.player

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal data class HomeInputs(
    val owner: String?, val granted: Boolean, val collection: HomeCollection, val library: Library?,
    val today: LocalDate, val unknownArtist: String, val zone: ZoneId,
)

internal data class ReleaseInputs(
    val owner: String?, val granted: Boolean, val artists: List<String>, val today: LocalDate, val enabled: Boolean,
)

// Retain only the last completed feed for this navigation entry, never another account's data.
internal class HomeFeedModel : ViewModel() {
    var feed: Pair<HomeInputs, HomeData>? = null
    var feedSource: CollectionSnapshot? = null
    var releases: Pair<ReleaseInputs, List<Release>>? = null
    var playlists: Pair<HomePlaylistInputs, List<SyncRow>>? = null
}

private enum class HomePage { Artists, Favorites, Stats }

internal val releaseSaver = listSaver<Release?, String>(
    save = { it?.let { row ->
        listOf(row.id, row.title, row.artist, row.cover, row.kind, row.date, row.playlist.toString())
    }.orEmpty() },
    restore = {
        if (it.isEmpty()) null else Release(it[0], it[1], it[2], it[3], it.getOrNull(6) == "true", it[4], it[5])
    },
)

@Composable
internal fun HomeScreen(playback: Playback?, userName: String?, rootRequest: Int, openLibrary: () -> Unit,
                        openPlaylists: () -> Unit, openAccount: () -> Unit, openHistory: () -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val wave = (LocalContext.current.applicationContext as ZeroApplication).wave
    val sync = LocalCollection.current
    val cloud = sync.snapshot
    val owner = sync.owner
    val device by deviceLibraryStore().state.collectAsStateWithLifecycle()
    val library = device.library
    val scroll = remember(owner) { LazyListState() }
    val feedState = rememberSaveableStateHolder()
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val unknownArtist = stringResource(R.string.unknown_artist)
    val model: HomeFeedModel = viewModel()
    val collection = remember(cloud) { cloud.homeCollection() }
    val inputs = HomeInputs(owner, device.granted, collection, library, today, unknownArtist, zone)
    val data by key(owner, device.granted) {
        val cached = model.feed?.takeIf { model.feedSource === cloud && it.first == inputs }?.second
        produceState(cached, cloud, library, today, unknownArtist, zone) {
            if (cached != null) {
                value = cached
            } else {
                val previous = model.feed
                val result = withContext(Dispatchers.Default) {
                    previous?.takeIf { it.first == inputs }?.second
                        ?: HomeData(cloud, library, System.currentTimeMillis(), unknownArtist, today, zone)
                }
                model.feed = inputs to result
                model.feedSource = cloud
                value = result
            }
        }
    }
    val home = data
    val releaseArtists = home?.releaseArtists.orEmpty()
    val releaseInputs = ReleaseInputs(owner, device.granted, releaseArtists, today, cloud.onlineMetadata)
    val releases by key(releaseInputs) {
        val cached = model.releases?.takeIf { it.first == releaseInputs }?.second
        produceState(cached) {
            if (releaseArtists.isNotEmpty() && cloud.onlineMetadata) {
                val result = homeReleases(releaseArtists, today)
                model.releases = releaseInputs to result
                value = result
            }
        }
    }
    var page by key(rootRequest) { rememberSaveable(owner) { mutableStateOf<HomePage?>(null) } }
    var statsPeriod by rememberSaveable(owner) { mutableStateOf(ListeningPeriod.Week) }
    var playlistId by key(rootRequest) { rememberSaveable(owner) { mutableStateOf<String?>(null) } }
    var artistName by key(rootRequest) { rememberSaveable(owner) { mutableStateOf<String?>(null) } }
    var album by key(rootRequest) {
        rememberSaveable(owner, stateSaver = releaseSaver) { mutableStateOf<Release?>(null) }
    }
    val playlist = cloud.playlists.find { it.uid == playlistId }
    val artistGrid = rememberLazyGridState()
    val artist = home?.artists?.find { it.name == artistName }
    val mixes = (LocalContext.current.applicationContext as ZeroApplication).mixes
    var mixId by key(rootRequest) { rememberSaveable(owner) { mutableStateOf<String?>(null) } }
    val timeOfDay = currentDayPart()
    LaunchedEffect(cloud, owner, sync.running, device, timeOfDay) { mixes.refresh() }
    LifecycleResumeEffect(mixes) {
        mixes.refresh()
        onPauseOrDispose {}
    }
    // Later calls open above earlier ones.
    page?.let { selected ->
        OpenPage("section", { page = null }) {
            if (selected == HomePage.Favorites) {
                CloudShelf(Shelf.Favorites, library, playback, selectPlaylist = {}, openAlbum = {},
                    closeLikedSongs = { page = null })
            } else {
                UseDetailHeader()
                val label = if (selected == HomePage.Artists) R.string.artists else R.string.home_statistics
                HeaderControls { ScreenHeader(stringResource(label), leading = { BackButton { page = null } }) }
                if (selected == HomePage.Artists) {
                    LibraryGrid(state = artistGrid) {
                        items(home?.artists.orEmpty(), key = { it.name }) { row ->
                            LibraryTile(row.tracks.firstOrNull()?.uri, row.name,
                                stringResource(R.string.track_count, row.tracks.size), artist = true) { artistName = row.name }
                        }
                    }
                } else {
                    HomeStatistics(home, today, zone, statsPeriod)
                }
            }
        }
    }
    if (artist != null) {
        OpenPage("artist", { artistName = null }) {
            CollectionDetail(artist.name, stringResource(R.string.track_count, artist.tracks.size),
                artist.tracks.firstOrNull()?.uri, CoverStyle.ArtistDetail, playback, artist.tracks,
                close = { artistName = null }) {
                if (playback != null) libraryRows(artist.tracks, playback)
            }
        }
    }
    if (playlist != null) {
        OpenPage("playlist", { playlistId = null }) {
            CloudShelf(Shelf.Playlists, library, playback, playlist, { playlistId = it }, {})
        }
    }
    album?.let {
        OpenPage("album", { album = null }) { AlbumScreen(it, playback) { album = null } }
    }

    mixId?.let { id ->
        // The page keeps the tracks it was opened with, whatever the section does.
        val mix = remember(id, mixes.shown.isEmpty()) { mixes.open(id) }
        if (mix != null) OpenPage("mix", { mixId = null }) { MixPage(mix, playback) { mixId = null } }
    }

    val playlistInputs = HomePlaylistInputs(owner, cloud.playlists, sync.recentPlaylistIds)
    val playlists by key(owner) {
        val cached = model.playlists?.takeIf { it.first == playlistInputs }?.second
        produceState(cached.orEmpty(), playlistInputs) {
            if (cached != null) {
                value = cached
            } else {
                val cards = withContext(Dispatchers.Default) { playlistInputs.cards() }
                model.playlists = playlistInputs to cards
                value = cards
            }
        }
    }
    val covered = page != null || artist != null || playlist != null || album != null || mixId != null
    if (owner != null && home == null) return
    feedState.SaveableStateProvider("home-feed") {
        LazyColumn(state = scroll, modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = LocalHeaderInset.current, bottom = Dimens.spaceLg + LocalDockInset.current),
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
            // Keep the first content group anchored while history and playlists load independently.
            item("home-top") {
                Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
                    HomeGreeting(userName.takeIf { owner != null })
                    HomeWave(wave, playback, home?.artists.orEmpty(),
                        covered = covered) { artistName = it.name }
                    if (mixes.shown.isNotEmpty()) Column {
                        HomeHeading(R.string.home_mixes)
                        MixStrip(mixes.shown) { mixId = it.id }
                    }
                    if (owner == null) {
                        Box(Modifier.padding(horizontal = Dimens.screenInset)) {
                            SettingsRow(stringResource(R.string.home_open_library), stringResource(R.string.home_library_hint),
                                onClick = openLibrary, leadingIcon = R.drawable.library)
                        }
                    }
                    val recent = home?.recentTracks.orEmpty()
                    if (recent.isNotEmpty()) {
                        val recentScroll = remember(recent.first().uri) { LazyListState() }
                        Column {
                            HomeTrackStrip(R.string.home_recent, recent, playback, open = openHistory, state = recentScroll)
                        }
                    }
                    if (playlists.isNotEmpty()) Column {
                        HomeHeading(R.string.home_playlists, open = openPlaylists)
                        HomeStrip(playlists, { _, row -> row.uid }) { index, row ->
                            PlaylistTile(row, cloud, library, Modifier.width(HomeTileWidth),
                                entranceIndex = index, reserveTextSpace = true) {
                                sync.markPlaylistOpened(row.uid)
                                playlistId = row.uid
                            }
                        }
                    }
                }
            }
            if (home != null && home.likedTracks.isNotEmpty()) {
                homeTracks("liked", R.string.favorites, home.likedTracks, playback) { page = HomePage.Favorites }
            }
            if (owner == null) item("home-account") {
                Box(Modifier.padding(horizontal = Dimens.screenInset)) {
                    SettingsRow(stringResource(R.string.login), stringResource(R.string.login_hint),
                        onClick = openAccount, leadingIcon = R.drawable.artist)
                }
            }
            val availableReleases = releases.orEmpty()
            if (availableReleases.isNotEmpty()) item("home-releases") {
                HomeHeading(R.string.home_releases)
                val formatter = DateTimeFormatter.ofPattern("d MMM", locale)
                HomeStrip(availableReleases, { _, row -> row.id }) { _, release ->
                    val date = LocalDate.parse(release.date).format(formatter)
                    LibraryTile(release.uri, release.title, "${release.artist} · $date",
                        modifier = Modifier.width(HomeTileWidth), reserveTextSpace = true) { album = release }
                }
            }
            if (home != null && home.artists.isNotEmpty()) item("home-artists") {
                HomeHeading(R.string.artists) { page = HomePage.Artists }
                HomeStrip(home.artists.take(12), { _, row -> row.name }) { _, row ->
                    LibraryTile(row.tracks.firstOrNull()?.uri, row.name, stringResource(R.string.track_count, row.tracks.size), artist = true,
                        modifier = Modifier.width(HomeTileWidth), reserveTextSpace = true) { artistName = row.name }
                }
            }
            if (home != null && home.forgotten.isNotEmpty()) {
                val play: (() -> Unit)? = playback?.let { { it.start(home.forgotten, 0) } }
                homeTracks("forgotten", R.string.home_forgotten, home.forgotten, playback, R.string.play_collection, play)
            }
            if (owner != null && home != null) item("home-summary") {
                HomeHeading(R.string.home_summary, R.string.home_statistics) {
                    statsPeriod = ListeningPeriod.Week
                    page = HomePage.Stats
                }
                HomeSummaryCards(home) { period ->
                    statsPeriod = period
                    page = HomePage.Stats
                }
            }
        }
    }
}

private val HomeTileWidth = 136.dp

@Composable
private fun HomeHeading(title: Int, action: Int = R.string.home_all, open: (() -> Unit)? = null) {
    val sectionTitle = stringResource(title)
    val actionModifier = if (open != null && action == R.string.home_all) {
        val label = stringResource(R.string.home_open_section, sectionTitle)
        Modifier.semantics { contentDescription = label }
    } else Modifier
    Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.screenInset),
        verticalAlignment = Alignment.CenterVertically) {
        Text(sectionTitle, Modifier.weight(1f).semantics { heading() }, style = Type.h3)
        if (open != null) QuietButton(onClick = open, modifier = actionModifier.widthIn(max = 144.dp),
            contentPadding = PaddingValues(start = Dimens.spaceXs, end = 0.dp)) {
            if (action == R.string.play_collection) {
                Icon(painterResource(R.drawable.play), null, Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(4.dp))
            }
            Text(stringResource(action), Modifier.weight(1f, fill = false))
            if (action != R.string.play_collection) {
                Spacer(Modifier.width(4.dp))
                Icon(painterResource(R.drawable.chevron_right), null, Modifier.size(ButtonDefaults.IconSize))
            }
        }
    }
    Spacer(Modifier.height(4.dp))
}

@Composable
internal fun <T> HomeStrip(rows: List<T>, key: (Int, T) -> String, state: LazyListState = rememberLazyListState(),
                          tile: @Composable (Int, T) -> Unit) {
    LazyRow(state = state, contentPadding = PaddingValues(horizontal = Dimens.screenInset - TilePadding),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
        itemsIndexed(rows, key = key, itemContent = { index, row -> tile(index, row) })
    }
}

private fun LazyListScope.homeTracks(key: String, title: Int, tracks: List<Track>, playback: Playback?,
                                     action: Int = R.string.home_all, open: (() -> Unit)?) {
    item(key) { HomeTrackStrip(title, tracks, playback, action, open) }
}

@Composable
private fun HomeTrackStrip(title: Int, tracks: List<Track>, playback: Playback?,
                           action: Int = R.string.home_all, open: (() -> Unit)?,
                           state: LazyListState = rememberLazyListState()) {
    HomeHeading(title, action, open)
    HomeStrip(tracks.take(12), { _, track -> track.uri }, state) { index, track ->
        LibraryTile(track.uri, track.title, track.artist, modifier = Modifier.width(HomeTileWidth),
            reserveTextSpace = true) {
            playback?.start(tracks, index)
        }
    }
}
