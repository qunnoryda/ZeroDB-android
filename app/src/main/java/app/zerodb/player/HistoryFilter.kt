package app.zerodb.player

import java.io.Serializable
import java.text.Collator
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal enum class HistorySort(val label: Int) {
    Newest(R.string.history_sort_newest),
    Oldest(R.string.history_sort_oldest),
    Plays(R.string.history_sort_plays),
    Title(R.string.history_sort_title),
    Artist(R.string.history_sort_artist),
    Longest(R.string.history_sort_longest),
    Shortest(R.string.history_sort_shortest);

    val byDate get() = this == Newest || this == Oldest
}

internal enum class HistoryPeriod(val label: Int) {
    All(R.string.history_period_all),
    Today(R.string.history_today),
    Yesterday(R.string.history_yesterday),
    Week(R.string.history_period_week),
    Month(R.string.history_period_month),
    /** The days picked in a calendar: [HistoryFilter.firstDay] to [HistoryFilter.lastDay]. */
    Picked(R.string.history_period_range),
}

/** Parts of the day as in the greeting on the home page, in minutes from midnight. */
internal enum class HistoryHours(val label: Int, val after: Int?, val before: Int?) {
    Any(R.string.history_time_any, null, null),
    Morning(R.string.history_time_morning, 5 * 60, 12 * 60),
    Day(R.string.history_time_day, 12 * 60, 18 * 60),
    Evening(R.string.history_time_evening, 18 * 60, 23 * 60),
    Night(R.string.history_time_night, 23 * 60, 5 * 60),
}

/** What the history page shows and in which order. Days are epoch days and hours are minutes from midnight, all in phone time. */
internal data class HistoryFilter(
    val sort: HistorySort = HistorySort.Newest,
    val period: HistoryPeriod = HistoryPeriod.All,
    val firstDay: Long = 0,
    val lastDay: Long = 0,
    val after: Int? = null,
    val before: Int? = null,
    /** Null shows both the tracks played to the end and the ones left early. */
    val finished: Boolean? = null,
    val likedOnly: Boolean = false,
    /** Keeps only the last listen of every track. */
    val once: Boolean = false,
) : Serializable {
    /** Whether some listens may be hidden. */
    val narrows get() = copy(sort = HistorySort.Newest) != HistoryFilter()

    fun days(today: LocalDate): ClosedRange<LocalDate>? = when (period) {
        HistoryPeriod.All -> null
        HistoryPeriod.Today -> today..today
        HistoryPeriod.Yesterday -> today.minusDays(1).let { it..it }
        HistoryPeriod.Week -> today.minusDays(6)..today
        HistoryPeriod.Month -> today.minusDays(29)..today
        HistoryPeriod.Picked -> LocalDate.ofEpochDay(firstDay)..LocalDate.ofEpochDay(lastDay)
    }

    /** With [after] later than [before] the hours run over midnight. */
    fun covers(minute: Int): Boolean {
        val from = after ?: 0
        val until = before ?: (24 * 60)
        return if (from < until) minute in from..<until else from == until || minute >= from || minute < until
    }
}

/** Listens of one [date]: [count] rows from [start]. */
internal data class HistoryDay(val date: LocalDate, val start: Int, val count: Int)

internal class HistoryRows(
    val rows: List<SyncRow>,
    /** Empty when the rows are not in order of time. */
    val days: List<HistoryDay> = emptyList(),
    /** Listens by row, only for [HistorySort.Plays], where a row stands for all listens of its track. */
    val plays: Map<String, Int> = emptyMap(),
)

internal val SyncRow.playedAt get() = number("played_at", updated)

internal fun historyRows(cloud: CollectionSnapshot, filter: HistoryFilter, today: LocalDate, zone: ZoneId): HistoryRows {
    val days = filter.days(today)
    val from = days?.start?.epochMillis(zone)
    val until = days?.endInclusive?.plusDays(1)?.epochMillis(zone)
    val timed = filter.after != null || filter.before != null
    val target = cloud.aliases::target
    val kept = if (!filter.narrows) cloud.history else cloud.history.filter { row ->
        val at = row.playedAt
        (from == null || at >= from) && (until == null || at < until) &&
            (filter.finished == null || (row.text("completed") == "true") == filter.finished) &&
            (!filter.likedOnly || target(row) in cloud.liked) &&
            (!timed || filter.covers(Instant.ofEpochMilli(at).atZone(zone).let { it.hour * 60 + it.minute }))
    }
    if (filter.sort == HistorySort.Plays) {
        val tracks = kept.groupBy(target).values.sortedByDescending { it.size }
        return HistoryRows(tracks.map { it.first() }, plays = tracks.associate { it.first().uid to it.size })
    }
    // The history comes newest first, so the last listen is the one that stays.
    val listens = if (filter.once) kept.distinctBy(target) else kept
    fun record(row: SyncRow) = cloud.records[row.text("recording")]
    fun byText(field: String): List<SyncRow> {
        val collator = Collator.getInstance()
        val keys = listens.map { it.text("recording") }.distinct()
            .associateWith { collator.getCollationKey(cloud.records[it]?.text(field).orEmpty()) }
        return listens.sortedBy { keys.getValue(it.text("recording")) }
    }
    val rows = when (filter.sort) {
        HistorySort.Oldest -> listens.asReversed()
        HistorySort.Title -> byText("title")
        HistorySort.Artist -> byText("artist")
        HistorySort.Longest -> listens.sortedByDescending { record(it)?.number("duration_ms") ?: 0L }
        // A track without a known length is not the shortest one.
        HistorySort.Shortest -> listens.sortedBy { record(it)?.number("duration_ms")?.takeIf { ms -> ms > 0 } ?: Long.MAX_VALUE }
        else -> listens
    }
    return HistoryRows(rows, if (filter.sort.byDate) historyDays(rows, zone) else emptyList())
}

/** Splits [rows], which are in order of time, into days. */
private fun historyDays(rows: List<SyncRow>, zone: ZoneId): List<HistoryDay> = buildList {
    var date: LocalDate? = null
    var day = LongRange.EMPTY
    var start = 0
    rows.forEachIndexed { index, row ->
        val at = row.playedAt
        if (at in day) return@forEachIndexed
        date?.let { add(HistoryDay(it, start, index - start)) }
        val next = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        date = next
        day = next.epochMillis(zone)..<next.plusDays(1).epochMillis(zone)
        start = index
    }
    date?.let { add(HistoryDay(it, start, rows.size - start)) }
}

/** The day at the top of the list. Every day but the first has a heading item, and the day begins once that has scrolled away. */
internal fun List<HistoryDay>.at(firstVisibleItem: Int): HistoryDay? {
    val index = indices.indexOfLast { it == 0 || this[it].start + it - 1 < firstVisibleItem }
    return getOrNull(index)
}
