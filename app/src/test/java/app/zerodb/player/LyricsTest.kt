package app.zerodb.player

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class LyricsTest {
    @Test fun parseLrcHandlesFormatsMultipleStampsAndSorting() {
        val raw = "\uFEFF" + """
            [ti:Kiss of Death]
            [ar:Mika Nakashima]
            [offset:500]
            [01:02.5][00:05.25] Chorus line
            [00:01] First line
            [00:03.125]
            Plain line without timestamp
            [bad:time] Ignored
        """.trimIndent()
        val lines = parseLrc(raw)
        assertEquals(
            listOf(
                LrcLine(1_000L, "First line"),
                LrcLine(3_125L, ""),
                LrcLine(5_250L, "Chorus line"),
                LrcLine(62_500L, "Chorus line"),
            ),
            lines,
        )
    }

    @Test fun parseLrclibRecordSupportsSyncedPlainAndInstrumental() {
        val syncedJson = """
            {
              "trackName": "Kiss of Death",
              "artistName": "Mika Nakashima",
              "duration": 248.0,
              "instrumental": false,
              "plainLyrics": "Will your lips taste the kiss of death",
              "syncedLyrics": "[00:12.34] Will your lips taste the kiss of death"
            }
        """.trimIndent()
        val synced = parseLrclibRecord(syncedJson)!!
        assertTrue(synced.hasSynced)
        assertEquals(1, synced.synced.size)
        assertEquals(12_340L, synced.synced.first().timeMs)
        assertEquals("Will your lips taste the kiss of death", synced.synced.first().text)
        assertEquals(LYRICS_SOURCE_LRCLIB, synced.source)

        val instrumental = parseLrclibRecord("""{"instrumental": true, "plainLyrics": null, "syncedLyrics": null}""")!!
        assertTrue(instrumental.instrumental)
        assertFalse(instrumental.hasSynced)
        assertTrue(instrumental.hasContent)

        assertNull(parseLrclibRecord("""{"instrumental": false, "plainLyrics": "   ", "syncedLyrics": ""}"""))
    }

    @Test fun pickLrclibSearchMatchesNormalizedTitleDurationAndPrefersSynced() {
        val searchFixture = """
            [
              {
                "trackName": "Other Song",
                "artistName": "Artist",
                "duration": 200.0,
                "syncedLyrics": "[00:01.00] Wrong"
              },
              {
                "trackName": "Kiss of Death!",
                "artistName": "Mika Nakashima",
                "duration": 248.0,
                "plainLyrics": "Plain version"
              },
              {
                "trackName": "kiss of death",
                "artistName": "Mika Nakashima",
                "duration": 249.0,
                "syncedLyrics": "[00:10.00] Synced version"
              },
              {
                "trackName": "Kiss of Death",
                "artistName": "Mika Nakashima",
                "duration": 180.0,
                "syncedLyrics": "[00:05.00] Short TV edit"
              }
            ]
        """.trimIndent()
        val picked = pickLrclibSearch(searchFixture, "Kiss of Death", 248_000L)!!
        assertTrue(picked.hasSynced)
        assertEquals("Synced version", picked.synced.single().text)

        val shortPick = pickLrclibSearch(searchFixture, "Kiss of Death", 181_000L)!!
        assertEquals("Short TV edit", shortPick.synced.single().text)

        assertNull(pickLrclibSearch(searchFixture, "Unknown Track", 200_000L))
    }

    @Test fun lrclibUrlsAndOffsetClamping() {
        val getUrl = lrclibGetUrl("Kiss of Death", "Mika Nakashima", "Joker", 248_600L)
        assertEquals("https", getUrl.scheme)
        assertEquals("lrclib.net", getUrl.host)
        assertEquals("/api/get", getUrl.encodedPath)
        assertEquals("Kiss of Death", getUrl.queryParameter("track_name"))
        assertEquals("Mika Nakashima", getUrl.queryParameter("artist_name"))
        assertEquals("Joker", getUrl.queryParameter("album_name"))
        assertEquals("249", getUrl.queryParameter("duration"))

        assertEquals(LYRICS_OFFSET_LIMIT_MS, clampLyricsOffset(1_000_000L))
        assertEquals(-LYRICS_OFFSET_LIMIT_MS, clampLyricsOffset(-1_000_000L))
        assertEquals(500L, clampLyricsOffset(500L))
        assertEquals("+1.5 s", formatOffsetSeconds(1_500L, Locale.US))
        assertEquals("-0,5 с", formatOffsetSeconds(-500L, Locale.forLanguageTag("ru")))
    }
}
