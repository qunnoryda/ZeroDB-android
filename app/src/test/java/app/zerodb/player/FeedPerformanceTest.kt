package app.zerodb.player

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class FeedPerformanceTest {
    @Test fun cachedKeysKeepTheExistingDiskFormatAndFollowTrackCopies() {
        val bytes = ByteArray(256) { it.toByte() }
        assertEquals(bytes.joinToString("") { "%02x".format(it) }, bytes.hex())
        val track = networkTrack(DEEZER, "123", "Song", "Artist", 1234)
        assertEquals(audioKey(track.uri), track.onlineKey)
        assertSame(track.onlineKey, track.onlineKey)
        assertNull(track.copy(uri = "content://media/audio/43").onlineKey)
        val other = networkTrack(DEEZER, "124", "Song", "Artist", 1234)
        assertNotEquals(track.onlineKey, track.copy(uri = other.uri).onlineKey)
    }

    @Test fun homeInputsInvalidateOnAccountLibraryPermissionDateAndMetadataChanges() {
        val date = LocalDate.of(2026, 12, 19)
        val inputs = HomeInputs("a", true, CollectionSnapshot(emptyList()).homeCollection(), null, date, "Unknown", ZoneId.of("UTC"))
        assertNotEquals(inputs, inputs.copy(zone = ZoneId.of("Asia/Tokyo")))
        assertEquals(inputs, inputs.copy())
        assertNotEquals(inputs, inputs.copy(owner = "b"))
        assertNotEquals(inputs, inputs.copy(granted = false))
        assertNotEquals(inputs, inputs.copy(library = Library(emptyList())))
        val playlist = SyncRow("a", "playlist", "p", """{"name":"Renamed"}""", 1)
        val play = SyncRow("a", "history", "h", """{"recording":"r","listened_ms":40000}""", 1)
        assertEquals(inputs, inputs.copy(collection = CollectionSnapshot(listOf(playlist)).homeCollection()))
        assertNotEquals(inputs, inputs.copy(collection = CollectionSnapshot(listOf(play)).homeCollection()))
        assertNotEquals(inputs, inputs.copy(today = date.plusDays(1)))
        assertNotEquals(inputs, inputs.copy(unknownArtist = "Неизвестный"))
    }

    @Test fun recentPlaylistsKeepTheirOrderBeforeTheMostRecentlyUpdatedCards() {
        val playlists = (1..15).map { SyncRow("a", "playlist", "p$it", "{}", it.toLong()) }
        val cards = HomePlaylistInputs("a", playlists, listOf("p3", "missing", "p1")).cards()
        assertEquals(listOf("p3", "p1") + (15 downTo 6).map { "p$it" }, cards.map { it.uid })
    }

    @Test fun artistRankingPreservesSpellingAndStableTies() {
        val plays = listOf("Mika  N", "Beta", "beta", "MIKA N", " ", "Solo")
            .map { HomeListen("x", 0, 60_000, it) }
        assertEquals(listOf("Mika  N" to 2, "Beta" to 2, "Solo" to 1), topArtists(plays))
    }

    @Test fun summaryUsesLocalMonthAndYearBoundaries() {
        val zone = ZoneId.of("Asia/Tokyo")
        val day = LocalDate.of(2026, 3, 5)
        val march = day.withDayOfMonth(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val january = day.withDayOfYear(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val rows = listOf(january - 1, january, march - 1, march).mapIndexed { i, time ->
            SyncRow("a", "history", "h$i", """{"recording":"id","played_at":$time,"listened_ms":40000}""", time)
        }
        val data = HomeData(CollectionSnapshot(rows), null, march + 1, "Unknown", day, zone)
        val totals = data.summaries.toMap()
        assertEquals(1, totals.getValue(ListeningPeriod.Month).count)
        assertEquals(120_000L, totals.getValue(ListeningPeriod.Year).duration)
    }

    @Test fun profileCountsTheWeekAndTakesFavoritesFromTheLastDaysWhenThereAreEnough() {
        val zone = ZoneId.of("Asia/Tokyo")
        val day = LocalDate.of(2026, 3, 5)
        val today = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayMs = 86_400_000L
        fun record(id: String) = SyncRow("a", "recording", id,
            """{"title":"Song $id","artist":"Artist $id","provider":"$DEEZER","external_id":"$id","duration_ms":200000}""", 1)
        fun plays(id: String, times: Int, at: Long, listened: Long = 60_000) = List(times) {
            SyncRow("a", "history", "$id-$at-$it", """{"recording":"$id","played_at":${at + it},"listened_ms":$listened}""", 1)
        }
        fun profile(rows: List<SyncRow>) =
            ProfileData(HomeData(CollectionSnapshot(rows), null, today + 1000, "Unknown", day, zone), zone)
        val old = listOf(record("1"), record("2")) + plays("1", 12, today - 60 * dayMs)

        val few = profile(old + plays("2", 3, today))
        assertFalse(few.recent)
        assertEquals("Artist 1", few.artists.first().first.name)
        assertEquals(LocalDate.of(2026, 1, 4), few.since)

        val enough = profile(old + plays("2", 9, today) + plays("2", 2, today - 10) + plays("2", 1, today - 7 * dayMs) +
            plays("1", 1, today, listened = 5_000))
        assertTrue(enough.recent)
        assertEquals(listOf("Song 2" to 12), enough.tracks.map { it.first.title to it.second })
        assertEquals(24, enough.count)
        assertEquals(7, enough.week.size)
        assertEquals(day to 540_000L, enough.week.last())
        assertEquals(660_000L, enough.week.sumOf { it.second })
    }

    @Test fun previewKeepsRepeatedTracksButDoesNotRepeatCoverCandidates() {
        val a = networkTrack(DEEZER, "123", "Song", "Artist", 1234)
        val b = networkTrack(DEEZER, "124", "Song 2", "Artist", 1234)
        val preview = PlaylistPreview(listOf(a, b, a))
        assertEquals(listOf(a.uri, b.uri), preview.uris)
        assertEquals(3, preview.tracks.size)
        assertEquals(if (supportsPinnedOffline(DEEZER)) 3 else 0, preview.eligible)
    }
}
