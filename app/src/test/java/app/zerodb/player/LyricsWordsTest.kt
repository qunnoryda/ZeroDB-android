package app.zerodb.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class LyricsWordsTest {
    @Test fun extendedLrcGivesWordsAndCleanText() {
        val lines = parseLrc("[00:01.00]<00:01.00>Hel<00:01.30>lo <00:01.60><00:02.00>you<00:02.50>\n[00:05.00] a < b")
        assertEquals("Hello you", lines[0].text)
        assertEquals(listOf(LrcWord(1_000, 1_300, "Hel"), LrcWord(1_300, 1_600, "lo "), LrcWord(2_000, 2_500, "you")), lines[0].words)
        assertEquals(LrcLine(5_000, "a < b"), lines[1])
        assertEquals("the saved text reads back the same", lines, parseLrc(lines.toLrc()))
        assertTrue(lines.haveWords())
        assertFalse(parseLrc("[00:01.00]<00:01.00>Hey<00:02.00>").haveWords())
        assertEquals("a huge time is not one", emptyList<LrcLine>(), parseLrc("[99999999999999999:00.00] huge"))
    }

    @Test fun repeatedLineTakesItsWordsAlong() {
        val lines = parseLrc("[00:01.00][00:11.00]<00:01.00>a <00:02.00>b")
        assertEquals(listOf(LrcWord(11_000, 12_000, "a "), LrcWord(12_000, null, "b")), lines[1].words)
    }

    @Test fun lyricsfileOfLrclib() {
        val lyrics = checkNotNull(parseLrclibRecord(fixture("lrclib-words.json")))
        assertTrue(lyrics.hasWords)
        assertEquals(185_000L, lyrics.lengthMs)
        assertEquals(listOf("I'm the opening", "", "No"), lyrics.synced.map { it.text })
        assertEquals(listOf(LrcWord(10_000, null, "I'm "), LrcWord(10_400, 10_600, "the "), LrcWord(11_000, 11_500, "opening")),
            lyrics.synced[0].words)
        assertEquals("a line without words keeps its end", listOf(LrcWord(14_000, 15_000, "No")), lyrics.synced[2].words)
        assertEquals(lyrics.synced.map { it.text }, parseLrc(lyrics.syncedRaw!!).map { it.text })
    }

    @Test fun lyricsfileWordsWithoutSpacesGetThemFromTheLine() {
        fun words(line: String) = parseLyricsfile("lines:\n- text: \"$line\"\n  start_ms: 1000\n  words:\n" +
            "  - text: \"I'm\"\n    start_ms: 1000\n  - text: been\n    start_ms: 1300\n")!!.single().words.map { it.text }
        assertEquals(listOf("I'm ", "been"), words("I'm been"))
        assertEquals("the line is written differently", listOf("I'm ", "been "), words("Im been"))
    }

    @Test fun brokenLyricsfileFallsBackToLines() {
        assertNull(parseLyricsfile("lines:\n- text: a\n  start_ms: 1\n"))
        assertNull(parseLyricsfile("lines: [oops"))
        assertNull(parseLyricsfile(""))
        val record = """{"hasWordSync":true,"lyricsfile":"lines: [oops","syncedLyrics":"[00:01.00] a"}"""
        assertEquals(listOf(LrcLine(1_000, "a")), parseLrclibRecord(record)!!.synced)
    }

    @Test fun yrcOfNeteaseWithoutTheAuthors() {
        val lyrics = parseNeteaseLyrics(json("netease-words.json"))!!
        assertEquals("Opening (soft) line", lyrics.synced.single().text)
        assertEquals(listOf(LrcWord(2_300, 2_700, "Opening "), LrcWord(2_700, 3_000, "(soft) "), LrcWord(3_200, 3_800, "line")),
            lyrics.synced.single().words)
        assertNull(parseYrc("{\"t\":0}"))
    }

    @Test fun neteaseWithoutWordsKeepsOnlyTheSong() {
        fun lyrics(text: String) = parseNeteaseLyrics(Json.parseToJsonElement("""{"code":200,"lrc":{"lyric":"$text"}}""").jsonObject)
        assertEquals(listOf(LrcLine(10_000, "男：歌"), LrcLine(12_000, "b")),
            lyrics("""[00:00.00] 作词 : A\n[00:01.00] 作曲 : B\n[00:10.00] 男：歌\n[00:12.00]b""")!!.synced)
        assertEquals("[00:10.00] Note: hi", lyrics("[00:10.00] Note: hi")!!.syncedRaw)
        assertEquals("Song", lyrics("""{\"t\":0,\"c\":[]}\nSong""")!!.plain)
        assertTrue(lyrics("[00:00.000] 纯音乐，请欣赏")!!.instrumental)
        assertNull(lyrics("""[00:00.00]\n[00:05.00]"""))
    }

    private fun json(name: String) = Json.parseToJsonElement(fixture(name)).jsonObject

    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/lyrics/$name")).readText()
}
