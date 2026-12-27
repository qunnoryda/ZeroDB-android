package app.zerodb.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class LyricsSourcesTest {
    @Test fun neteaseMatchesArtistAndDurationAndParsesLrc() {
        assertEquals("3", findNeteaseSong(json("netease-search"), "Echoes", "Maple Echo", 185_000L))
        assertNull(findNeteaseSong(json("netease-search"), "Echoes", "Unknown", 185_000L))
        val lyric = checkNotNull(parseNeteaseLyrics(json("netease-lyrics")))
        assertEquals(LrcLine(2_300L, "Opening line"), lyric.synced.first())
        assertEquals("NetEase", lyric.source)
    }

    @Test fun ovhTextAndCustomLyricsUseTheSamePlainAndTimedFormats() {
        assertEquals("Opening line\nSecond line", parseOvhLyrics(json("ovh"))?.plain)
        val custom = checkNotNull(lyricsFromText("[00:05]Custom line", CUSTOM_LYRICS_SOURCE))
        assertEquals(LrcLine(5_000L, "Custom line"), custom.synced.single())
        assertEquals(CUSTOM_LYRICS_SOURCE, custom.source)
        assertEquals("Custom line", lyricsFromText("Custom line", CUSTOM_LYRICS_SOURCE)?.plain)
        assertNull(lyricsFromText("  ", CUSTOM_LYRICS_SOURCE))
    }

    @Test fun geniusSearchAcceptsOnlyMatchingGeniusPagesAndParsesTheLyricsContainers() {
        assertEquals("https://genius.com/Maple-echo-echoes-lyrics",
            findGeniusPage(json("genius-search"), "Echoes", "Maple Echo").toString())
        assertEquals("Opening & closing\nSecond line\nOutro", parseGeniusLyrics(fixture("genius.html"))?.plain)
        assertNull(parseGeniusLyrics("<p>This is not a lyrics block</p>"))
    }

    private fun json(name: String) = Json.parseToJsonElement(fixture("$name.json")).jsonObject

    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/lyrics/$name")).readText()
}
