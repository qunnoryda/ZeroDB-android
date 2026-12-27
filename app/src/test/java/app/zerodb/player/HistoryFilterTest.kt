package app.zerodb.player

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class HistoryFilterTest {
    private val zone = ZoneId.of("Europe/Kyiv")
    private val today = LocalDate.of(2026, 12, 27)

    private fun record(uid: String, title: String, artist: String, seconds: Long) = SyncRow("u", "recording", uid,
        buildJsonObject {
            put("title", title)
            put("artist", artist)
            put("duration_ms", seconds * 1000)
        }.toString(), 1)

    private fun listen(uid: String, recording: String, at: String, completed: Boolean = true): SyncRow {
        val time = LocalDateTime.parse(at).atZone(zone).toInstant().toEpochMilli()
        return SyncRow("u", "history", uid, buildJsonObject {
            put("recording", recording)
            put("played_at", time)
            put("completed", completed)
        }.toString(), time)
    }

    private val cloud = CollectionSnapshot(listOf(
        record("a", "Beta", "Zed", 200), record("b", "alpha", "Yan", 100), record("c", "Gamma", "Xen", 0),
        listen("1", "a", "2026-12-27T00:00:00"),
        listen("2", "b", "2026-12-26T23:59:59", completed = false),
        listen("3", "a", "2026-12-26T18:00:00"),
        listen("4", "c", "2026-12-20T09:30:00"),
        listen("5", "b", "2026-11-28T03:00:00"),
        listen("6", "a", "2026-11-27T12:00:00"),
        SyncRow("u", "favorite", "f", buildJsonObject { put("recording", "b") }.toString(), 1),
    ))

    private fun rows(filter: HistoryFilter) = historyRows(cloud, filter, today, zone)
    private fun ids(filter: HistoryFilter) = rows(filter).rows.joinToString("") { it.uid }

    @Test fun ordersListens() {
        assertEquals("123456", ids(HistoryFilter()))
        assertEquals("654321", ids(HistoryFilter(HistorySort.Oldest)))
        assertEquals("251364", ids(HistoryFilter(HistorySort.Title)))
        assertEquals("425136", ids(HistoryFilter(HistorySort.Artist)))
        assertEquals("136254", ids(HistoryFilter(HistorySort.Longest)))
        assertEquals("251364", ids(HistoryFilter(HistorySort.Shortest)))
    }

    @Test fun mostPlayedShowsEachTrackOnce() {
        val result = rows(HistoryFilter(HistorySort.Plays))
        assertEquals(listOf("1", "2", "4"), result.rows.map { it.uid })
        assertEquals(mapOf("1" to 3, "2" to 2, "4" to 1), result.plays)
        assertEquals("23", ids(HistoryFilter(HistorySort.Plays, HistoryPeriod.Yesterday)))
    }

    @Test fun periodsFollowTheLocalMidnight() {
        assertEquals("1", ids(HistoryFilter(period = HistoryPeriod.Today)))
        assertEquals("23", ids(HistoryFilter(period = HistoryPeriod.Yesterday)))
        assertEquals("123", ids(HistoryFilter(period = HistoryPeriod.Week)))
        assertEquals("12345", ids(HistoryFilter(period = HistoryPeriod.Month)))
        assertEquals("45", ids(HistoryFilter(period = HistoryPeriod.Picked,
            firstDay = LocalDate.of(2026, 11, 28).toEpochDay(), lastDay = LocalDate.of(2026, 12, 20).toEpochDay())))
    }

    @Test fun hoursMayRunOverMidnight() {
        assertEquals("23", ids(HistoryFilter(after = 18 * 60)))
        assertEquals("145", ids(HistoryFilter(before = 12 * 60)))
        assertEquals("3", ids(HistoryFilter(after = 18 * 60, before = 23 * 60)))
        assertEquals("125", ids(HistoryFilter(after = 23 * 60, before = 5 * 60)))
        assertEquals("23", ids(HistoryFilter(after = 18 * 60, before = 0)))
        // Every minute belongs to one part of the day.
        for (minute in 0 until 24 * 60) assertEquals(1, HistoryHours.entries.drop(1).count {
            HistoryFilter(after = it.after, before = it.before).covers(minute)
        })
    }

    @Test fun narrowsByTheListenItself() {
        assertEquals("2", ids(HistoryFilter(finished = false)))
        assertEquals("13456", ids(HistoryFilter(finished = true)))
        assertEquals("25", ids(HistoryFilter(likedOnly = true)))
        assertEquals("124", ids(HistoryFilter(once = true)))
        assertFalse(HistoryFilter(HistorySort.Title).narrows)
        assertTrue(HistoryFilter(before = 0).narrows)
    }

    @Test fun splitsIntoDays() {
        val days = rows(HistoryFilter()).days
        assertEquals(listOf(today, today.minusDays(1), today.minusDays(7), LocalDate.of(2026, 11, 28), LocalDate.of(2026, 11, 27)),
            days.map { it.date })
        assertEquals(listOf(1, 2, 1, 1, 1), days.map { it.count })
        assertTrue(rows(HistoryFilter(HistorySort.Title)).days.isEmpty())
        // Items: 1, heading, 2, 3, heading, 4, heading, 5, heading, 6.
        assertEquals(listOf(0, 0, 1, 1, 1, 2, 2, 3, 3, 4), (0..9).map { days.indexOf(days.at(it)) })
        assertNull(emptyList<HistoryDay>().at(0))
    }
}
