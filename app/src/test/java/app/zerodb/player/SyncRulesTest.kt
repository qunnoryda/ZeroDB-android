package app.zerodb.player

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SyncRulesTest {
    private val playlist = SyncRow("u", "playlist", "p",
        """{"name":"old","imported":true,"future":{"custom":1}}""", 100)
    private val track = Track("content://private/track", "Title", "Artist", "Album", 1, 2, 1, 100000)

    @Test fun deleteWinsTiesAndOlderEditsCannotResurrect() {
        val deleted = playlist.copy(deleted = true)
        assertTrue(deleted.wins(playlist))
        assertFalse(playlist.wins(deleted))
        assertFalse(playlist.copy(updated = 99).wins(deleted))
        assertTrue(playlist.copy(updated = 101).wins(deleted))
        assertFalse(deleted.wins(deleted))
    }

    @Test fun editPreservesNewDesktopFieldsAndOmitsLocalState() {
        val edit = playlist.change(110, buildJsonObject { put("name", "new") })
        assertEquals(playlist.data["future"], edit.data["future"])
        assertEquals("new", edit.text("name"))
        assertEquals(setOf("uid","kind","data","deleted","updated_at"), edit.wire().keys)
        assertEquals("true", edit.text("imported"))
        assertFalse(playlist.change(120, buildJsonObject { put("path", "private") })
            .wire().toString().contains("private"))
    }

    @Test fun serverPageFiltersDevicePreferencesButAdvancesCursor() {
        val bytes = """[{"uid":"playback.volume","kind":"setting","data":{"value":"1"},
            "deleted":false,"updated_at":5,"server_seq":5000000000}]""".toByteArray()
        val page = parsePage("u", bytes, 42)
        assertTrue(page.rows.isEmpty())
        assertEquals(5000000000, page.cursor)
        assertThrows(IllegalArgumentException::class.java) { parsePage("u", bytes, page.cursor) }
    }

    @Test fun sourceThenIsrcThenClosestLocalDuration() {
        val source = track.copy(title = "Other", provider = "yt", externalId = "id")
        val code = track.copy(title = "Third", isrc = "code")
        val index = TrackIndex(listOf(track.copy(duration = 10000), track, code, source))
        val row = SyncRow("u", "recording", "r",
            """{"title":"  TITLE ","artist":"artist","duration_ms":99900}""", 1)
        assertEquals(track, index.match(row))
        val withCode = row.change(2, buildJsonObject { put("isrc","code") })
        assertEquals(code, index.match(withCode))
        assertEquals(source, index.match(withCode.change(3, buildJsonObject {
            put("provider","yt")
            put("external_id","id")
        })))
    }

    @Test fun historyCountsOnlyListeningTime() {
        assertFalse(countsAsPlay(180000, 89999, false))
        assertTrue(countsAsPlay(180000, 90000, false))
        assertFalse(countsAsPlay(10000, 6000, false))
        assertTrue(countsAsPlay(10000, 6000, true))
        assertTrue(countsAsPlay(0, 30000, false))
        assertTrue(countsAsPlay(7200000, 240000, false))
    }

    @Test fun markDoesNotFollowFutureClockOrGoBackwards() {
        assertEquals(50L, nextMark(30, 60, 50))
        assertEquals(50L, nextMark(50, 20, 100))
    }
}
