package app.zerodb.player

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class SmartPlaylistsTest {
    private val day = 86_400_000L
    private val now = 200 * day

    private fun rec(
        uid: String,
        title: String,
        artist: String,
        rating: Int = 0,
        updated: Long = 10 * day,
        isrc: String = "",
        genre: String = "",
        year: Int? = null,
    ) = SyncRow(
        owner = "u1",
        kind = "recording",
        uid = uid,
        payload = buildJsonObject {
            put("title", title)
            put("artist", artist)
            put("album", "")
            put("duration_ms", 180_000L)
            if (isrc.isNotBlank()) put("isrc", isrc)
            if (genre.isNotBlank()) put("genre", genre)
            if (year != null) put("year", year)
            put("rating", rating)
        }.toString(),
        updated = updated,
    )

    private fun history(uid: String, recording: String, at: Long, listenedMs: Long = 60_000L) =
        SyncRow(
            owner = "u1",
            kind = "history",
            uid = uid,
            payload = buildJsonObject {
                put("recording", recording)
                put("played_at", at)
                put("listened_ms", listenedMs)
            }.toString(),
            updated = at,
        )

    @Test fun evaluatesAllFourBuiltInSmartPlaylists() {
        val rows = mutableListOf(
            rec("r1", "High Five", "Band", rating = 5, updated = 10 * day),
            rec("r2", "Four Stars", "Band", rating = 4, updated = 10 * day),
            rec("r3", "Three Stars", "Band", rating = 3, updated = 10 * day),
            rec("r4", "Old Favorite", "Band", rating = 0, updated = 10 * day),
            rec("r5", "Brand New", "Band", rating = 0, updated = now - 5 * day),
        )
        repeat(6) { i -> rows += history("h_r2_$i", "r2", now - (i + 1) * day, 45_000L) }
        repeat(5) { i -> rows += history("h_r3_$i", "r3", now - (i + 1) * day, 10_000L) }
        rows += history("h_r4_0", "r4", now - 90 * day, 90_000L)

        val snapshot = CollectionSnapshot(rows)
        val result = evaluateSmartPlaylists(defaultSmartPlaylists(), snapshot, library = null, nowMs = now)
            .associateBy { it.def.uid }

        assertEquals(listOf("r1", "r2"), result.getValue(BUILTIN_TOP_RATED).items.map { it.record.uid })
        assertEquals(listOf("r2"), result.getValue(BUILTIN_MOST_PLAYED).items.map { it.record.uid })
        assertEquals(listOf("r4"), result.getValue(BUILTIN_FORGOTTEN).items.map { it.record.uid })
        assertEquals(listOf("r5"), result.getValue(BUILTIN_RECENTLY_ADDED).items.map { it.record.uid })
    }

    @Test fun customRulesMatchAllAnySortingAndLimit() {
        val rows = listOf(
            rec("r1", "Zeta", "Mika Nakashima", rating = 5, genre = "J-Rock", year = 2018),
            rec("r2", "Alpha", "Mika Nakashima", rating = 3, genre = "Pop", year = 2010),
            rec("r3", "Beta", "Snow Strippers", rating = 4, genre = "Electro Rock", year = 2023),
        )
        val snapshot = CollectionSnapshot(rows)

        val rockAndRecent = SmartPlaylistDef(
            uid = "c1",
            name = "Recent Rock",
            rules = listOf(SmartRule.Genre("rock"), SmartRule.YearRange(from = 2015, to = 2025)),
            matchAll = true,
            sort = SmartSort.Year,
            limit = 1,
        )
        val mikaOrRated5 = SmartPlaylistDef(
            uid = "c2",
            name = "Mika or 5★",
            rules = listOf(SmartRule.Artist("mika"), SmartRule.MinRating(5)),
            matchAll = false,
            sort = SmartSort.Title,
        )

        val results = evaluateSmartPlaylists(listOf(rockAndRecent, mikaOrRated5), snapshot, null, now)
        assertEquals(listOf("r3"), results[0].items.map { it.record.uid })
        assertEquals(listOf("r2", "r1"), results[1].items.map { it.record.uid })
        assertEquals(results[0].items.size, countSmartPlaylistTracks(rockAndRecent, snapshot, now))
        assertEquals(results[1].items.size, countSmartPlaylistTracks(mikaOrRated5, snapshot, now))
    }

    @Test fun jsonRoundTripPreservesAllRuleTypesAndSettings() {
        val original = listOf(
            SmartPlaylistDef(
                uid = "custom1",
                name = "Test",
                rules = listOf(
                    SmartRule.Genre("rock"),
                    SmartRule.YearRange(2000, 2020),
                    SmartRule.MinRating(4),
                    SmartRule.NotPlayedForDays(45),
                    SmartRule.PlayedAtLeast(3),
                    SmartRule.AddedWithinDays(14),
                    SmartRule.Artist("Mika"),
                ),
                matchAll = false,
                sort = SmartSort.Plays,
                limit = 25,
            ),
        )
        val decoded = decodeSmartPlaylists(encodeSmartPlaylists(original))
        assertEquals(original, decoded)
    }

    @Test fun ratingSnapshotReadsAndClampsAliasRatings() {
        val r1 = rec("r1", "Same Song", "Artist", rating = 5, isrc = "USRC12345678")
        val r2 = rec("r2", "Same Song", "Artist", rating = 2, isrc = "USRC12345678")
        val snapshot = CollectionSnapshot(listOf(r1, r2))
        assertEquals(5, snapshot.ratingOf("r1"))
        assertEquals(5, snapshot.ratingOf("r2"))
        assertEquals(0, snapshot.ratingOf("missing"))
        assertEquals(0, snapshot.ratingOf(null))
    }
}
