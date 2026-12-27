package app.zerodb.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type
import app.zerodb.player.ui.theme.entering
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle

private const val FavoriteDays = 30L
/** With fewer plays the last days say nothing about the taste, and the whole history is used. */
private const val EnoughPlays = 10

/** What the profile tells about the listener. Built away from the main thread. */
internal class ProfileData(val home: HomeData, zone: ZoneId) {
    private val plays = home.counted
    val duration = plays.sumOf { it.duration }
    val count = plays.size
    val likes = home.likedTracks.size
    val since: LocalDate? = plays.minByOrNull { it.at }?.date(zone)

    /** Time of each of the last seven days, today is the last. */
    val week: List<Pair<LocalDate, Long>> = run {
        val first = home.today.minusDays(6)
        val byDay = plays.filter { it.at >= first.epochMillis(zone) }.groupBy { it.date(zone) }
        List(7) { first.plusDays(it.toLong()) }.map { day -> day to byDay[day].orEmpty().sumOf { it.duration } }
    }

    private val lately = plays.filter { it.at >= home.today.minusDays(FavoriteDays - 1).epochMillis(zone) }
    /** Whether [artists] and [tracks] are about the last [FavoriteDays] days and not the whole history. */
    val recent = lately.size >= EnoughPlays
    private val counted = if (recent) lately else plays
    val artists = topArtists(counted).mapNotNull { (name, count) -> home.artist(name)?.let { it to count } }
    val tracks = counted.groupingBy { it.recording }.eachCount().entries.sortedByDescending { it.value }.asSequence()
        .mapNotNull { (id, count) -> home.records[id]?.let { home.track(it) to count } }
        .distinctBy { it.first.uri }.take(5).toList()
}

private enum class ProfilePage { Stats, Artist }

@Composable
internal fun ProfileScreen(account: AccountViewModel, playback: Playback?, rootRequest: Int, status: @Composable () -> Unit) {
    val collection = account.collection
    val cloud = collection.snapshot
    val owner = collection.owner
    val device by deviceLibraryStore().state.collectAsStateWithLifecycle()
    val library = device.library
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val unknownArtist = stringResource(R.string.unknown_artist)
    val inputs = listOf(owner, cloud, library, today, zone, unknownArtist)
    // The last profile stays on screen until the new one is ready.
    val data by produceState(account.profile?.takeIf { it.first.first() == owner }?.second, inputs) {
        if (account.profile?.first != inputs) account.profile = inputs to withContext(Dispatchers.Default) {
            ProfileData(HomeData(cloud, library, System.currentTimeMillis(), unknownArtist, today, zone), zone)
        }
        value = account.profile?.second
    }

    var page by key(rootRequest) { rememberSaveable(owner) { mutableStateOf<ProfilePage?>(null) } }
    var artistName by key(rootRequest) { rememberSaveable(owner) { mutableStateOf<String?>(null) } }
    val shown = data
    if (page == ProfilePage.Stats) OpenPage("statistics", { page = null }) {
        UseDetailHeader()
        HeaderControls { ScreenHeader(stringResource(R.string.home_statistics), leading = { BackButton { page = null } }) }
        HomeStatistics(shown?.home, today, zone, ListeningPeriod.Week)
    }
    val artist = artistName?.let { shown?.home?.artist(it) }
    if (page == ProfilePage.Artist && artist != null) OpenPage("artist", { page = null }) {
        CollectionDetail(artist.name, stringResource(R.string.track_count, artist.tracks.size),
            artist.tracks.firstOrNull()?.uri, CoverStyle.ArtistDetail, playback, artist.tracks, close = { page = null }) {
            if (playback != null) libraryRows(artist.tracks, playback)
        }
    }

    val inset = Modifier.padding(horizontal = Dimens.screenInset)
    val bottom = maxOf(LocalDockInset.current, WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding())
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = LocalHeaderInset.current, bottom = Dimens.spaceLg + bottom),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceLg)) {
        item("who") {
            Column(inset, verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                status()
                ProfileHero(account)
            }
        }
        if (shown == null) return@LazyColumn
        item("totals") { ProfileTotals(shown, inset.entering(index = 1)) }
        if (shown.count == 0) return@LazyColumn
        item("week") { ProfileWeek(shown.week, inset.entering(index = 2)) { page = ProfilePage.Stats } }
        if (shown.artists.isNotEmpty()) item("artists") {
            Column {
                ProfileHeading(R.string.profile_artists, shown.recent, inset)
                HomeStrip(shown.artists, { _, row -> row.first.name }) { _, (row, count) ->
                    LibraryTile(row.tracks.firstOrNull()?.uri, row.name, pluralStringResource(R.plurals.profile_times, count, count),
                        artist = true, modifier = Modifier.width(112.dp), reserveTextSpace = true) {
                        artistName = row.name
                        page = ProfilePage.Artist
                    }
                }
            }
        }
        if (shown.tracks.isNotEmpty()) item("tracks") {
            Column(inset, verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                ProfileHeading(R.string.profile_tracks, shown.recent)
                shown.tracks.forEachIndexed { index, (track, count) ->
                    MediaRow(track.title, track.artist, { Cover(track.uri, it) }, trailing = {
                        Text(pluralStringResource(R.plurals.profile_times, count, count), Modifier.padding(horizontal = Dimens.spaceMd),
                            style = Type.cap, color = LocalPalette.current.secondary)
                    }) { playback?.start(shown.tracks.map { it.first }, index) }
                }
            }
        }
    }
}

/** The avatar in a ring of the accent colour with a soft glow behind it, the name and the way of signing in. */
@Composable
private fun ProfileHero(account: AccountViewModel) {
    val palette = LocalPalette.current
    Column(Modifier.fillMaxWidth().entering(large = true, spills = true).padding(top = Dimens.spaceMd),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Dimens.spaceMd)) {
        Box(Modifier.drawBehind {
            val radius = size.minDimension * 1.15f
            drawCircle(Brush.radialGradient(listOf(palette.accent.copy(alpha = .26f), Color.Transparent), center, radius), radius)
        }.border(2.dp, palette.accent, CircleShape).padding(6.dp)) { EditableAvatar(account, 112.dp) }
        ProfileIdentity(account)
    }
}

@Composable
private fun ProfileTotals(data: ProfileData, modifier: Modifier) {
    val locale = LocalConfiguration.current.locales[0]
    val hours = data.duration / 3_600_000
    Column(modifier.fillMaxWidth().panel().padding(vertical = Dimens.spaceMd, horizontal = Dimens.spaceXs),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
        Row(Modifier.fillMaxWidth()) {
            if (hours > 0) ProfileFigure(hours, R.string.profile_hours)
            else ProfileFigure(data.duration / 60_000, R.string.profile_minutes)
            ProfileFigure(data.count.toLong(), R.string.profile_listens)
            ProfileFigure(data.likes.toLong(), R.string.profile_likes)
        }
        if (data.since != null) {
            val date = remember(data.since, locale) {
                data.since.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(locale))
            }
            Text(stringResource(R.string.profile_since, date), style = Type.cap, color = LocalPalette.current.secondary,
                textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun RowScope.ProfileFigure(count: Long, label: Int) {
    val palette = LocalPalette.current
    Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("%,d".format(LocalConfiguration.current.locales[0], count), style = Type.h2, color = palette.text, maxLines = 1)
        Text(stringResource(label), style = Type.cap, color = palette.secondary, textAlign = TextAlign.Center,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The last seven days at a glance; opens the whole statistics. */
@Composable
private fun ProfileWeek(week: List<Pair<LocalDate, Long>>, modifier: Modifier, open: () -> Unit) {
    val palette = LocalPalette.current
    val locale = LocalConfiguration.current.locales[0]
    val longest = week.maxOf { it.second }.coerceAtLeast(1L)
    Column(modifier.fillMaxWidth().panel(open).padding(Dimens.spaceMd), verticalArrangement = Arrangement.spacedBy(Dimens.spaceMd)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.profile_week), style = Type.cap, color = palette.secondary)
                Text(listenedTime(week.sumOf { it.second }), style = Type.h3, color = palette.text)
            }
            Icon(painterResource(R.drawable.chevron_right), stringResource(R.string.home_statistics),
                Modifier.size(Dimens.icon), tint = palette.secondary)
        }
        Row(Modifier.fillMaxWidth().clearAndSetSemantics {}, Arrangement.spacedBy(Dimens.spaceXs)) {
            week.forEachIndexed { index, (day, duration) ->
                val today = index == week.lastIndex
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                    Box(Modifier.height(72.dp).fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
                        val height = if (duration == 0L) 4.dp else (72.dp * (duration.toFloat() / longest)).coerceAtLeast(8.dp)
                        Box(Modifier.fillMaxWidth().height(height).background(when {
                            duration == 0L -> palette.rule
                            today -> palette.accent
                            else -> palette.accent.copy(alpha = .45f)
                        }, RoundedCornerShape(Dimens.radiusSmall)))
                    }
                    Text(day.dayOfWeek.getDisplayName(TextStyle.SHORT, locale), style = Type.fine, color = if (today) palette.accent else palette.secondary, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun ProfileHeading(title: Int, recent: Boolean, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(bottom = Dimens.spaceXs), Arrangement.spacedBy(Dimens.spaceXs), Alignment.CenterVertically) {
        Text(stringResource(title), Modifier.weight(1f).semantics { heading() }, style = Type.h3)
        Text(stringResource(if (recent) R.string.profile_recent else R.string.home_all_time),
            style = Type.cap, color = LocalPalette.current.secondary)
    }
}
