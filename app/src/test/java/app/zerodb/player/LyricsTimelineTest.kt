package app.zerodb.player

import org.junit.Assert.*
import org.junit.Test

class LyricsTimelineTest {
    private fun ShownLine.share(atMs: Long): Float = letters(text).let { all -> fill(atMs) { it.toFloat() / all } }

    @Test fun breaksBecomeDots() {
        val lines = listOf(LrcLine(12_000, "one two"), LrcLine(14_000, ""), LrcLine(24_000, "three four"),
            LrcLine(26_000, ""), LrcLine(28_000, "five six"), LrcLine(29_000, "seven"))
        val shown = lyricsTimeline(lines, 60_000)
        assertEquals("the intro and the marked break are here, the short pause is not",
            listOf(0L to BREAK_TEXT, 12_000L to "one two", 14_000L to BREAK_TEXT, 24_000L to "three four", 28_000L to "five six", 29_000L to "seven"),
            shown.take(6).map { it.startMs to it.text })
        assertEquals("music plays on after the last line", BREAK_TEXT, shown.drop(6).single().text)
        val dots = shown[2]
        assertEquals(0f, dots.share(14_000), 0f)
        assertEquals("the first dot is full, the second is half", .5f, dots.share(19_000), .01f)
        assertEquals(1f, dots.share(24_000), 0f)
        assertEquals("the length of the track is unknown", 6, lyricsTimeline(lines, 0).size)
    }

    @Test fun unmarkedHoleIsFoundByPace() {
        val lines = listOf(LrcLine(1_000, "aaaa bbbb"), LrcLine(3_000, "cccc dddd"), LrcLine(5_000, "eeee ffff"),
            LrcLine(35_000, "gggg"), LrcLine(36_000, "hhhh"))
        val shown = lyricsTimeline(lines, 0)
        assertEquals(6, shown.size)
        assertEquals(BREAK_TEXT, shown[3].text)
        assertTrue("${shown[3].startMs}", shown[3].startMs in 7_001..8_999)
        assertEquals("the line before the hole is filled when it is sung", 1f, shown[2].share(shown[3].startMs), 0f)
    }

    @Test fun breakLengthDependsOnHowTheEndIsKnown() {
        fun breaks(vararg lines: LrcLine) = lyricsTimeline(lines.toList(), 0).count { it.text == BREAK_TEXT }
        // Nine letters at the usual 100 ms: the end is estimated at 1525 ms.
        assertEquals(0, breaks(LrcLine(0, "aaaaaaaaa"), LrcLine(0, "aaaaaaaaa"), LrcLine(6_000, "b")))
        val ended = LrcLine(0, "a b", listOf(LrcWord(0, 500, "a "), LrcWord(500, 1_000, "b")))
        assertEquals(1, breaks(ended, LrcLine(6_000, "b")))
        assertEquals(0, breaks(ended, LrcLine(5_999, "b")))
        assertEquals("the intro", 1, breaks(LrcLine(5_000, "a")))
        assertEquals(0, breaks(LrcLine(4_999, "a")))
    }

    @Test fun wordsDriveTheFill() {
        val line = LrcLine(1_000, "ab cd", listOf(LrcWord(1_000, 1_200, "ab "), LrcWord(3_000, null, "cd")))
        val shown = lyricsTimeline(listOf(line, LrcLine(4_000, "x")), 0)[0]
        assertEquals(0f, shown.share(500), 0f)
        assertEquals(.25f, shown.share(1_100), .001f)
        assertEquals("the fill waits between the words", .5f, shown.share(2_500), 0f)
        assertEquals(1f, shown.share(4_000), 0f)
        assertEquals("real places of the letters", 70f, shown.fill(2_500) { floatArrayOf(0f, 60f, 70f, 80f, 90f)[it] }, 0f)
    }

    @Test fun brokenWordTimesDoNotBreakTheFill() {
        val line = LrcLine(5_000, "a b", listOf(LrcWord(9_000, 9_000, "a "), LrcWord(2_000, 90_000, "b")))
        val shown = lyricsTimeline(listOf(line, LrcLine(6_000, "x")), 0)[1]
        val fills = (4_000L..8_000L step 100).map { shown.share(it) }
        assertEquals(fills.sorted(), fills)
        assertEquals(1f, fills.last(), 0f)
        assertEquals("nothing is sung", emptyList<ShownLine>(), lyricsTimeline(listOf(LrcLine(0, ""), LrcLine(9_000, " ")), 20_000))
    }

    @Test fun offsetMovesChoiceFillAndSeekTogether() {
        val lines = lyricsTimeline(listOf(LrcLine(8_000, "One"), LrcLine(10_000, "Two"), LrcLine(12_000, "Three")), 13_000)
        assertEquals(-1, activeLyricIndex(emptyList(), 5_000))
        assertEquals("the dots of the intro", 0, activeLyricIndex(lines, lyricsTime(0, 0)))
        assertEquals("they stay with a negative offset", 0, activeLyricIndex(lines, lyricsTime(0, -500)))
        assertEquals(1, activeLyricIndex(lines, 9_999))
        assertEquals(2, activeLyricIndex(lines, 10_000))
        assertEquals(3, activeLyricIndex(lines, 99_000))
        for (offset in listOf(-1_500L, 0L, 700L)) for (index in 1..3) {
            val position = lyricSeekPosition(lines[index], offset, 20_000)
            assertEquals(index, activeLyricIndex(lines, lyricsTime(position, offset)))
            assertEquals(0f, lines[index].share(lyricsTime(position, offset)), 0f)
        }
        assertEquals(0L, lyricSeekPosition(lines[0], 700, 20_000))
        assertEquals(13_000L, lyricSeekPosition(lines[3], -5_000, 13_000))
    }

    @Test fun fillGoesEvenlyThroughWordsWithoutLength() {
        val words = listOf(LrcWord(1_000, 1_000, "aaaa "), LrcWord(1_000, 1_500, "bbbb "), LrcWord(1_900, 2_000, "cccc"))
        val line = lyricsTimeline(listOf(LrcLine(1_000, "aaaa bbbb cccc", words)), 0).single()
        val steps = (900L..2_100L step 8).map { at -> line.smoothFill(at) { it.toFloat() } }
        assertEquals(0f, steps.first(), 0f)
        assertEquals(12f, steps.last(), 0f)
        assertTrue("never back", steps.zipWithNext().all { (a, b) -> b >= a })
        assertTrue("no jump over a word: ${steps.zipWithNext().maxOf { (a, b) -> b - a }}", steps.zipWithNext().all { (a, b) -> b - a < 1f })
    }

    @Test fun clockHidesErrorsOfTheReportsAndFollowsJumps() {
        val clock = LyricsClock(1_000)
        var before = clock.now
        for (frame in 1..500) {
            // Every three seconds the report is off by another amount.
            val real = 1_000 + frame * 8L
            clock.advance(8.0, 1f, real + if (frame / 125 % 2 == 0) 60 else -60)
            assertTrue("frame $frame: ${clock.now - before}", clock.now - before in 6..11)
            before = clock.now
        }
        clock.advance(8.0, 1f, 90_000)
        assertEquals(90_000, clock.now)
        clock.advance(8.0, 1f, 5_000)
        assertEquals("back as well", 5_000, clock.now)
        repeat(125) { clock.advance(8.0, 2f, 5_000 + (it + 1) * 16L) }
        assertEquals("twice as fast", 7_000.0, clock.now.toDouble(), 2.0)
    }

    @Test fun repeatedTracksHaveTheirOwnKeys() {
        val keys = queueKeys(listOf("a", "b", "a", "a"))
        assertEquals(4, keys.toSet().size)
        assertEquals("the first ones do not depend on what follows", keys.take(2), queueKeys(listOf("a", "b")))
    }
}
