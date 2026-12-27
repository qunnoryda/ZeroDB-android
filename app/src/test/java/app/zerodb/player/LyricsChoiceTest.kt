package app.zerodb.player

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class LyricsChoiceTest {
    private fun byLine(lastMs: Long, source: String = "lines") =
        TrackLyrics(null, listOf(LrcLine(1_000, "a"), LrcLine(lastMs, "b")), source = source)

    private fun byWord(lastMs: Long, lengthMs: Long = 0L) = TrackLyrics(null, listOf(LrcLine(lastMs, "a b",
        listOf(LrcWord(lastMs, null, "a "), LrcWord(lastMs + 100, null, "b")))), source = "words", lengthMs = lengthMs)

    private val plain = TrackLyrics("text", emptyList(), source = "plain")
    private val instrumental = TrackLyrics(null, emptyList(), instrumental = true, source = "instrumental")

    @Test fun wordsWinWhenTheyMatchAboutAsWell() {
        assertEquals("words", chooseLyrics(listOf(byLine(195_000), byWord(190_000)), 200_000)?.source)
        assertEquals("another version of the song", "lines", chooseLyrics(listOf(byLine(195_000), byWord(189_000)), 200_000)?.source)
        assertEquals("closer", chooseLyrics(listOf(byLine(150_000), byLine(190_000, "closer")), 200_000)?.source)
        assertEquals("the order of the sources", "lines", chooseLyrics(listOf(byLine(190_000), byLine(190_000, "second")), 200_000)?.source)
        assertEquals("lines", chooseLyrics(listOf(plain, byLine(10_000)), 200_000)?.source)
        assertEquals("plain", chooseLyrics(listOf(instrumental, plain), 200_000)?.source)
        assertNull(chooseLyrics(listOf(instrumental), 200_000))
    }

    @Test fun searchPrefersWordsOfTheSameRecording() {
        fun record(artist: String, seconds: Int, words: Boolean) = """{"trackName":"Echoes","artistName":"$artist","duration":$seconds,
            "syncedLyrics":"[00:01.00] $artist $seconds","hasWordSync":$words,
            "lyricsfile":"lines:\n- text: w $seconds\n  start_ms: 1\n  words:\n  - {text: 'w ', start_ms: 1}\n  - {text: '$seconds', start_ms: 2}\n"}"""
        val found = "[${record("Maple Echo", 185, false)},${record("Maple Echo feat. X", 187, true)}," +
            "${record("Maple Echo", 190, true)},${record("Other", 185, true)}]"
        val picked = pickLrclibSearch(found, "echoes", 185_000, "Maple Echo")!!
        assertTrue(picked.hasWords)
        assertEquals("w 187", picked.synced.single().text)
        assertNull(pickLrclibSearch(found, "echoes", 185_000, "Nobody"))
    }

    @Test fun wordsOfTheSameRecordingAreEnough() = runBlocking {
        val asked = ArrayList<LyricsSource>()
        val found = findLyrics(200_000) { source ->
            asked += source
            if (source == LyricsSource.Lrclib) byWord(150_000, lengthMs = 201_000) else awaitCancellation()
        }
        assertEquals("words", found.lyrics?.source)
        assertTrue(found.complete)
        assertFalse(LyricsSource.Genius in asked)
    }

    @Test fun silentSourceLeavesTheAnswerIncomplete() = runBlocking {
        val lines = findLyrics(200_000) { if (it == LyricsSource.Lrclib) byLine(190_000) else throw IOException() }
        assertEquals("lines", lines.lyrics?.source)
        assertFalse(lines.complete)
        val quiet = findLyrics(200_000) { if (it == LyricsSource.Lrclib) instrumental else null }
        assertEquals("instrumental", quiet.lyrics?.source)
        assertTrue(quiet.complete)
        val text = findLyrics(200_000) { if (it == LyricsSource.Lrclib) instrumental else if (it == LyricsSource.Genius) plain else null }
        assertEquals("plain", text.lyrics?.source)
        assertThrows(IOException::class.java) { runBlocking { findLyrics(200_000) { throw IOException() } } }
        Unit
    }

    @Test fun refreshNeverMakesTheTextWorse() {
        val saved = listOf(instrumental, plain, byLine(1_500), byWord(1_500))
        saved.forEachIndexed { rank, old ->
            assertSame(old, keepBetterLyrics(old, FoundLyrics(null, true)))
            saved.take(rank).forEach { assertSame(old, keepBetterLyrics(old, FoundLyrics(it, true))) }
            saved.drop(rank + 1).forEach { assertSame(it, keepBetterLyrics(old, FoundLyrics(it, false))) }
        }
        val other = byLine(9_000)
        assertSame(other, keepBetterLyrics(saved[2], FoundLyrics(other, true)))
        assertSame("a source was silent", saved[2], keepBetterLyrics(saved[2], FoundLyrics(other, false)))
        assertNull(keepBetterLyrics(null, FoundLyrics(null, true)))
    }

    @Test fun textsOfTheOldVersionAreAskedForOnce() {
        val old = decodeSavedLyrics("""{"synced":"[00:01.00] a","instrumental":false,"source":"NetEase"}""")!!
        assertFalse(old.current)
        assertEquals("NetEase", old.lyrics.source)
        val words = byWord(1_000).let { it.copy(syncedRaw = it.synced.toLrc()) }
        val saved = decodeSavedLyrics(encodeSavedLyrics(words, true))!!
        assertTrue(saved.current)
        assertTrue(saved.lyrics.hasWords)
        assertFalse(decodeSavedLyrics(encodeSavedLyrics(words, false))!!.current)
    }
}
