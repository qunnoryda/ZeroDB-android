package app.zerodb.player

import android.text.format.DateFormat
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.delay

private const val DayMs = 86_400_000L

/** Dates and hours the way the phone shows them: its day, time zone, language and 12 or 24 hours. */
internal data class PhoneClock(val today: LocalDate, val zone: ZoneId, val locale: Locale, val hours24: Boolean) {
    private val time = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, if (hours24) "Hm" else "hm"), locale)
    private val short = DateTimeFormatter.ofPattern("d MMM", locale)
    private val shortWithYear = DateTimeFormatter.ofPattern("d MMM yyyy", locale)
    private val long = DateTimeFormatter.ofPattern("d MMMM", locale)
    private val longWithYear = DateTimeFormatter.ofPattern("d MMMM yyyy", locale)

    fun time(at: Long): String = Instant.ofEpochMilli(at).atZone(zone).format(time)
    fun time(minute: Int): String = LocalTime.of(minute / 60, minute % 60).format(time)
    fun date(at: Long): LocalDate = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
    fun short(date: LocalDate): String = date.format(if (date.year == today.year) short else shortWithYear)
    fun long(date: LocalDate): String = date.format(if (date.year == today.year) long else longWithYear)
    fun weekday(date: LocalDate): String = date.dayOfWeek.getDisplayName(TextStyle.FULL_STANDALONE, locale)
}

/** Follows midnight, a changed clock and a changed time zone while the page is open. */
@Composable
internal fun rememberPhoneClock(): PhoneClock {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    fun read() = ZoneId.systemDefault().let { PhoneClock(LocalDate.now(it), it, locale, DateFormat.is24HourFormat(context)) }
    var clock by remember(locale) { mutableStateOf(read()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, locale) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                clock = read()
                delay(60_000 - System.currentTimeMillis() % 60_000)
            }
        }
    }
    return clock
}

/** Under the title: the day at the top of the list and the button with the order and filters. */
@Composable
internal fun HistoryBar(shown: HistoryRows, filter: HistoryFilter, list: LazyListState, clock: PhoneClock, open: () -> Unit) {
    val palette = LocalPalette.current
    val day by remember(shown, list) { derivedStateOf { shown.days.at(list.firstVisibleItemIndex) } }
    Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.screenInset).heightIn(min = Dimens.touchTarget),
        Arrangement.spacedBy(Dimens.spaceXs), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            val current = day
            if (current != null) DayTitle(current.date, clock)
            else Text(stringResource(filter.sort.label), Modifier.semantics { heading() }, style = Type.h3, color = palette.text)
            if (filter.narrows) Text(stringResource(R.string.history_found, shown.rows.size),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = Type.cap, color = palette.secondary)
        }
        SecondaryButton(onClick = open, contentPadding = PaddingValues(horizontal = Dimens.spaceSm)) {
            // A narrowed history must not look like the whole one.
            Icon(painterResource(if (filter.narrows) R.drawable.check else R.drawable.sort), null, Modifier.size(Dimens.icon))
            Spacer(Modifier.width(Dimens.spaceXs))
            Text(stringResource(R.string.history_sort), maxLines = 1)
        }
    }
}

@Composable
internal fun HistoryDayHeading(date: LocalDate, clock: PhoneClock) {
    Box(Modifier.fillMaxWidth().padding(start = Dimens.screenInset, end = Dimens.screenInset,
        top = Dimens.spaceMd, bottom = Dimens.spaceXs)) { DayTitle(date, clock) }
}

@Composable
private fun DayTitle(date: LocalDate, clock: PhoneClock) {
    val palette = LocalPalette.current
    val near = when (date) {
        clock.today -> R.string.history_today
        clock.today.minusDays(1) -> R.string.history_yesterday
        else -> null
    }
    FlowRow(Modifier.semantics(mergeDescendants = true) { heading() }, Arrangement.spacedBy(Dimens.spaceXs)) {
        Text(if (near != null) stringResource(near) else clock.long(date), Modifier.alignByBaseline(),
            style = Type.h3, color = palette.text)
        Text(if (near != null) clock.long(date) else clock.weekday(date), Modifier.alignByBaseline(),
            style = Type.cap, color = palette.secondary)
    }
}

/** When the row was played. Outside of the day groups it needs the date as well. */
@Composable
internal fun HistoryTime(row: SyncRow, shown: HistoryRows, clock: PhoneClock) {
    val palette = LocalPalette.current
    val at = row.playedAt
    val plays = shown.plays[row.uid]
    Column(Modifier.padding(start = Dimens.spaceSm).widthIn(min = 44.dp), horizontalAlignment = Alignment.End) {
        Text(if (plays != null) pluralStringResource(R.plurals.profile_times, plays, plays) else clock.time(at),
            style = Type.duration, color = palette.text, maxLines = 1)
        if (shown.days.isEmpty()) {
            val date = clock.date(at)
            Text(when (date) {
                clock.today -> stringResource(R.string.history_today)
                clock.today.minusDays(1) -> stringResource(R.string.history_yesterday)
                else -> clock.short(date)
            }, style = Type.fine, color = palette.secondary, textAlign = TextAlign.End, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun HistoryNotFound(reset: () -> Unit) {
    EmptyState(R.drawable.history, R.string.history_not_found, R.string.history_not_found_hint) {
        SecondaryButton(onClick = reset) { Text(stringResource(R.string.reset)) }
    }
}

/** The history with a button over the mini player that returns to its beginning. */
@Composable
internal fun BackToTop(list: LazyListState, content: @Composable () -> Unit) {
    val page = rememberGraphicsLayer()
    val visibility = rememberFarFromTop(list)
    Box(Modifier.fillMaxSize()) {
        // Only the glass of the button needs the picture of the list.
        Box(Modifier.fillMaxSize().recordScene(page, visibility.currentState || visibility.targetState)) { content() }
        BackToTopButton(list, page, LocalDockInset.current, visibility)
    }
}

private enum class HistoryPicker { Day, Range, After, Before }

/** Order and filters of the history. Every choice applies at once. */
@Composable
internal fun HistorySheet(filter: HistoryFilter, found: Int, clock: PhoneClock, change: (HistoryFilter) -> Unit, dismiss: () -> Unit) {
    var picker by remember { mutableStateOf<HistoryPicker?>(null) }
    val picked = filter.period == HistoryPeriod.Picked
    val oneDay = picked && filter.firstDay == filter.lastDay
    val range = picked && !oneDay
    GlassSheet(stringResource(R.string.history_sort), dismiss, R.drawable.sort,
        subtitle = stringResource(R.string.history_found, found)) {
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 560.dp).verticalScroll(rememberScrollState())
            .padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceSm),
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
            FilterGroup(R.string.history_group_order) {
                HistorySort.entries.forEach { Choice(stringResource(it.label), it == filter.sort) { change(filter.copy(sort = it)) } }
            }
            FilterGroup(R.string.history_group_days) {
                HistoryPeriod.entries.filter { it != HistoryPeriod.Picked }.forEach {
                    Choice(stringResource(it.label), it == filter.period) { change(filter.copy(period = it)) }
                }
                Choice(if (oneDay) clock.short(LocalDate.ofEpochDay(filter.firstDay))
                    else stringResource(R.string.history_period_day), oneDay) { picker = HistoryPicker.Day }
                Choice(if (range) stringResource(R.string.history_range, clock.short(LocalDate.ofEpochDay(filter.firstDay)),
                    clock.short(LocalDate.ofEpochDay(filter.lastDay)))
                    else stringResource(R.string.history_period_range), range) { picker = HistoryPicker.Range }
            }
            FilterGroup(R.string.history_group_time) {
                val hours = HistoryHours.entries.find { it.after == filter.after && it.before == filter.before }
                HistoryHours.entries.forEach {
                    Choice(stringResource(it.label), it == hours) { change(filter.copy(after = it.after, before = it.before)) }
                }
                Choice(filter.after?.let { stringResource(R.string.history_after_time, clock.time(it)) }
                    ?: stringResource(R.string.history_after), hours == null && filter.after != null) { picker = HistoryPicker.After }
                Choice(filter.before?.let { stringResource(R.string.history_before_time, clock.time(it)) }
                    ?: stringResource(R.string.history_before), hours == null && filter.before != null) { picker = HistoryPicker.Before }
            }
            FilterGroup(R.string.history_group_show) {
                Choice(stringResource(R.string.history_finished), filter.finished == true) {
                    change(filter.copy(finished = if (filter.finished == true) null else true))
                }
                Choice(stringResource(R.string.history_unfinished), filter.finished == false) {
                    change(filter.copy(finished = if (filter.finished == false) null else false))
                }
                Choice(stringResource(R.string.history_liked), filter.likedOnly) { change(filter.copy(likedOnly = !filter.likedOnly)) }
                // Sorted by plays every track already stands once.
                if (filter.sort != HistorySort.Plays) Choice(stringResource(R.string.history_once), filter.once) {
                    change(filter.copy(once = !filter.once))
                }
            }
            if (filter != HistoryFilter()) QuietButton(onClick = { change(HistoryFilter()) }) { Text(stringResource(R.string.reset)) }
        }
    }
    val close = { picker = null }
    fun pick(first: Long, last: Long) = change(filter.copy(period = HistoryPeriod.Picked, firstDay = first, lastDay = last))
    when (picker) {
        HistoryPicker.Day -> DayDialog(filter.firstDay.takeIf { oneDay }, clock.today, close) { pick(it, it) }
        HistoryPicker.Range -> RangeDialog(if (range) filter.firstDay to filter.lastDay else null, clock, close, ::pick)
        HistoryPicker.After -> TimeDialog(R.string.history_after, filter.after ?: (18 * 60), clock.hours24, close) {
            change(filter.copy(after = it))
        }
        HistoryPicker.Before -> TimeDialog(R.string.history_before, filter.before ?: (12 * 60), clock.hours24, close) {
            change(filter.copy(before = it))
        }
        null -> Unit
    }
}

@Composable
private fun FilterGroup(title: Int, chips: @Composable FlowRowScope.() -> Unit) {
    Column {
        Text(stringResource(title), Modifier.semantics { heading() }, style = Type.cap, color = LocalPalette.current.secondary)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs), content = chips)
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, onClick: () -> Unit) =
    GlassFilterChip(selected, onClick, label = { Text(label) })

/** Calendars count days in UTC, whatever the time zone of the phone. */
@OptIn(ExperimentalMaterial3Api::class)
private class UpTo(private val today: LocalDate) : SelectableDates {
    override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis / DayMs <= today.toEpochDay()
    override fun isSelectableYear(year: Int) = year <= today.year
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DayDialog(day: Long?, today: LocalDate, dismiss: () -> Unit, pick: (Long) -> Unit) {
    val state = rememberDatePickerState(
        initialSelectedDateMillis = (day ?: today.toEpochDay()) * DayMs, selectableDates = remember(today) { UpTo(today) })
    CalendarDialog(state.selectedDateMillis != null, dismiss, { state.selectedDateMillis?.let { pick(it / DayMs) } }) {
        DatePicker(state, showModeToggle = false)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RangeDialog(days: Pair<Long, Long>?, clock: PhoneClock, dismiss: () -> Unit, pick: (Long, Long) -> Unit) {
    val state = rememberDateRangePickerState(
        initialSelectedStartDateMillis = days?.let { it.first * DayMs }, initialSelectedEndDateMillis = days?.let { it.second * DayMs },
        initialDisplayedMonthMillis = (days?.first ?: clock.today.toEpochDay()) * DayMs,
        selectableDates = remember(clock.today) { UpTo(clock.today) })
    CalendarDialog(state.selectedStartDateMillis != null, dismiss, {
        state.selectedStartDateMillis?.let { pick(it / DayMs, (state.selectedEndDateMillis ?: it) / DayMs) }
    }) {
        val inset = Modifier.padding(horizontal = Dimens.spaceLg)
        // The own title and dates of the picker leave room for a close button that is not here.
        DateRangePicker(state, Modifier.weight(1f), showModeToggle = false,
            title = { Text(stringResource(R.string.history_range_hint), inset.padding(top = Dimens.spaceMd), style = Type.cap) },
            headline = {
                val ends = listOf(state.selectedStartDateMillis, state.selectedEndDateMillis)
                    .map { it?.let { ms -> clock.short(LocalDate.ofEpochDay(ms / DayMs)) } ?: "…" }
                Text(stringResource(R.string.history_range, ends[0], ends[1]), inset.padding(bottom = Dimens.spaceSm), style = Type.h2)
            })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CalendarDialog(ready: Boolean, dismiss: () -> Unit, confirm: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    DatePickerDialog(onDismissRequest = dismiss, confirmButton = {
        QuietButton(onClick = {
            confirm()
            dismiss()
        }, enabled = ready) { Text(stringResource(R.string.history_pick)) }
    }, dismissButton = {
        QuietButton(onClick = dismiss, color = LocalPalette.current.secondary) { Text(stringResource(R.string.cancel)) }
    }, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeDialog(title: Int, minute: Int, hours24: Boolean, dismiss: () -> Unit, pick: (Int) -> Unit) {
    val state = rememberTimePickerState(minute / 60, minute % 60, hours24)
    GlassDialog(onDismissRequest = dismiss, title = { Text(stringResource(title)) },
        text = {
            Box(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) { TimePicker(state) }
        },
        confirmButton = { confirm ->
            DialogAction(stringResource(R.string.history_pick)) { confirm { pick(state.hour * 60 + state.minute) } }
        })
}
