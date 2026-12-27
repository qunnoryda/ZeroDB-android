package app.zerodb.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class ListeningPeriod(val label: Int) {
    Week(R.string.home_week), Month(R.string.home_month), Year(R.string.home_year), All(R.string.home_all_time);

    fun start(today: LocalDate): LocalDate? = when (this) {
        Week -> today.minusDays(6)
        Month -> today.withDayOfMonth(1)
        Year -> today.withDayOfYear(1)
        All -> null
    }
}

internal class ListeningTotals(plays: List<HomeListen>, data: HomeData?) {
    val duration = plays.sumOf { it.duration }
    val count = plays.size
    val artists = topArtists(plays)
    val tracks = plays.groupingBy { it.recording }.eachCount().entries.sortedByDescending { it.value }.asSequence()
        .mapNotNull { (id, count) ->
            data?.records?.get(id)?.let { row ->
                listOf(row.text("title"), row.text("artist")).filter(String::isNotBlank).joinToString(" — ") to count
            }
        }.take(10).toList()
}

internal fun topArtists(plays: List<HomeListen>): List<Pair<String, Int>> {
    val keys = mutableMapOf<String, String>()
    val counts = linkedMapOf<String, Int>()
    val names = mutableMapOf<String, String>()
    for (play in plays) {
        if (play.artist.isBlank()) continue
        val key = keys.getOrPut(play.artist) { trackKey("", play.artist).last() }
        if (key !in names) names[key] = play.artist
        counts[key] = (counts[key] ?: 0) + 1
    }
    return counts.entries.sortedByDescending { it.value }.take(10).map { names.getValue(it.key) to it.value }
}

internal fun HomeData.summaryCards(today: LocalDate, zone: ZoneId) =
    listOf(ListeningPeriod.Month, ListeningPeriod.Year).map { period ->
        period to ListeningTotals(playsSince(period.start(today), zone), this)
    }

private fun HomeData?.playsSince(start: LocalDate?, zone: ZoneId): List<HomeListen> {
    val from = start?.epochMillis(zone) ?: Long.MIN_VALUE
    return this?.counted.orEmpty().filter { it.at >= from }
}

@Composable
internal fun HomeSummaryCards(data: HomeData, open: (ListeningPeriod) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val today = data.today
    val month = remember(locale, today) {
        today.format(DateTimeFormatter.ofPattern("LLLL yyyy", locale)).replaceFirstChar { it.titlecase(locale) }
    }
    val summaries = data.summaries
    LazyRow(contentPadding = PaddingValues(horizontal = Dimens.screenInset),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
        items(summaries.size) { index ->
            val (period, totals) = summaries[index]
            val isMonth = period == ListeningPeriod.Month
            val heading = if (isMonth) R.string.home_month_summary else R.string.home_year_summary
            Box(Modifier.width(224.dp).panel { open(period) }) {
                Column(Modifier.padding(Dimens.spaceMd), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(heading), style = Type.cap, color = LocalPalette.current.secondary)
                    Text(if (isMonth) month else today.year.toString(), style = Type.h3)
                    TotalsText(totals, lines = 2)
                    totals.artists.firstOrNull()?.let {
                        Text(stringResource(R.string.home_top_artist, it.first),
                            style = Type.cap, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    totals.tracks.firstOrNull()?.let {
                        Text(stringResource(R.string.home_top_track, it.first),
                            style = Type.cap, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
internal fun HomeStatistics(data: HomeData?, today: LocalDate, zone: ZoneId, initialPeriod: ListeningPeriod) {
    var period by rememberSaveable(initialPeriod) { mutableStateOf(initialPeriod) }
    val start = period.start(today)
    val plays = remember(data, start, zone) { data.playsSince(start, zone) }
    val totals = remember(plays, data) { ListeningTotals(plays, data) }
    val buckets = remember(plays, today, start, zone, period) {
        when (period) {
            ListeningPeriod.Week, ListeningPeriod.Month -> {
                val first = checkNotNull(start)
                val byDay = plays.groupBy { it.date(zone) }
                List((today.toEpochDay() - first.toEpochDay()).toInt() + 1) { index ->
                    val date = first.plusDays(index.toLong())
                    date to byDay[date].orEmpty().sumOf { it.duration }
                }
            }
            ListeningPeriod.Year, ListeningPeriod.All -> {
                val byMonth = plays.groupBy { it.date(zone).withDayOfMonth(1) }
                val first = start ?: byMonth.keys.minOrNull() ?: today.withDayOfMonth(1)
                generateSequence(first) { it.plusMonths(1) }.takeWhile { it <= today }
                    .map { it to byMonth[it].orEmpty().sumOf { play -> play.duration } }.toList()
            }
        }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = Dimens.screenInset, end = Dimens.screenInset,
        top = Dimens.spaceXs + LocalHeaderInset.current, bottom = Dimens.screenInset + LocalDockInset.current),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceMd)) {
        item("periods") {
            PageSelector(ListeningPeriod.entries.map { it.label }, period.ordinal) { period = ListeningPeriod.entries[it] }
        }
        item("activity") {
            StatsCard(R.string.home_activity) {
                TotalsText(totals)
                if (plays.isNotEmpty()) key(period) {
                    ListeningChart(period, buckets)
                }
            }
        }
        if (totals.artists.isNotEmpty()) item("top-artists") { Rankings(R.string.home_top_artists, totals.artists) }
        if (totals.tracks.isNotEmpty()) item("top-tracks") { Rankings(R.string.home_top_tracks, totals.tracks) }
    }
}

@Composable
private fun ListeningChart(period: ListeningPeriod, buckets: List<Pair<LocalDate, Long>>) {
    if (buckets.isEmpty()) return
    val palette = LocalPalette.current
    val locale = LocalConfiguration.current.locales[0]
    val fontScale = LocalDensity.current.fontScale
    val monthly = period == ListeningPeriod.Year || period == ListeningPeriod.All
    val labelFormat = remember(locale, period) {
        DateTimeFormatter.ofPattern(when (period) {
            ListeningPeriod.All -> "MMM yy"
            ListeningPeriod.Year -> "MMM"
            else -> "d"
        }, locale)
    }
    val dateFormat = remember(locale, monthly) {
        DateTimeFormatter.ofPattern(if (monthly) "LLLL yyyy" else "d MMMM", locale)
    }
    val maximum = remember(buckets) { buckets.maxOf { it.second }.coerceAtLeast(1L) }
    var pickedDay by rememberSaveable { mutableStateOf<Long?>(null) }
    val (pickedDate, pickedDuration) = buckets.firstOrNull { it.first.toEpochDay() == pickedDay } ?: buckets.last()
    val scroll = rememberLazyListState(initialFirstVisibleItemIndex = buckets.lastIndex)
    val shape = RoundedCornerShape(Dimens.radiusSmall)

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val minWidth = (if (monthly) 66.dp else 42.dp) * fontScale.coerceAtLeast(1f)
        val entryWidth = if (period == ListeningPeriod.Week) (maxWidth / 7).coerceAtLeast(minWidth) else minWidth
        LazyRow(state = scroll, modifier = Modifier.fillMaxWidth().selectableGroup()) {
            items(buckets.size, key = { buckets[it].first.toEpochDay() }) { index ->
                val (date, duration) = buckets[index]
                val selected = date == pickedDate
                val description = stringResource(R.string.home_activity_value, date.format(dateFormat), listenedTime(duration))
                val height = if (duration == 0L) 2.dp
                    else (88.dp * (duration.toFloat() / maximum)).coerceAtLeast(4.dp)
                Column(
                    Modifier.width(entryWidth).clip(shape)
                        .background(if (selected) palette.glassSelected else Color.Transparent)
                        .selectable(selected, role = Role.RadioButton, onClick = tap { pickedDay = date.toEpochDay() })
                        .semantics { contentDescription = description }
                        .padding(vertical = Dimens.spaceXs),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
                ) {
                    Box(Modifier.height(88.dp).fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
                        Box(Modifier.fillMaxWidth(.56f).height(height)
                            .background(when {
                                duration == 0L -> palette.rule
                                selected -> palette.accent
                                else -> palette.accent.copy(alpha = .65f)
                            }, shape))
                    }
                    Text(date.format(labelFormat), Modifier.clearAndSetSemantics {}, style = Type.fine,
                        color = if (selected) palette.accent else palette.secondary, textAlign = TextAlign.Center)
                }
            }
        }
    }
    HorizontalDivider(color = palette.hairline)
    Text(stringResource(R.string.home_activity_value, pickedDate.format(dateFormat), listenedTime(pickedDuration)),
        style = Type.cap, color = palette.text)
}

@Composable
private fun TotalsText(totals: ListeningTotals, lines: Int? = null) {
    Text(if (totals.count == 0) stringResource(R.string.home_no_plays)
        else pluralStringResource(R.plurals.home_listening_total, totals.count, listenedTime(totals.duration), totals.count),
        style = Type.body, minLines = lines ?: 1, maxLines = lines ?: Int.MAX_VALUE,
        overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun listenedTime(duration: Long): String {
    val minutes = duration / 60_000
    return if (minutes == 0L && duration > 0) stringResource(R.string.home_under_minute)
    else stringResource(R.string.home_listened_time, minutes / 60, minutes % 60)
}

@Composable
private fun Rankings(title: Int, rows: List<Pair<String, Int>>) {
    val palette = LocalPalette.current
    StatsCard(title) {
        rows.forEachIndexed { index, (name, count) ->
            if (index > 0) HorizontalDivider(color = palette.hairline)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
                Text(stringResource(R.string.home_activity_rank, index + 1), color = palette.accent, style = Type.cap)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(name, style = Type.body)
                    Text(pluralStringResource(R.plurals.home_activity_plays, count, count),
                        color = palette.secondary, style = Type.cap)
                }
            }
        }
    }
}

@Composable
private fun StatsCard(title: Int, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().panel().padding(Dimens.spaceMd), verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
        Text(stringResource(title), Modifier.semantics { heading() }, style = Type.h3)
        content()
    }
}
