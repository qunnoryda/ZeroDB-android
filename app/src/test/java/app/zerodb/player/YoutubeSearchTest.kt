package app.zerodb.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class YoutubeSearchTest {
    @Test fun firstPageKeepsOnlyPlayableVideoIdsInOrder() {
        val page = fixture("youtube-first-page")
        assertEquals(listOf("ABCDEFGHIJK", "abcdefghijk"), page.tracks.map { it.externalId })
        assertEquals("next-page", page.continuation)
        val (song, live) = page.tracks
        assertEquals(YOUTUBE, song.provider)
        assertEquals("Band", song.artist)
        assertEquals("Song", song.title)
        assertEquals(242_000L, song.duration)
        assertEquals("Artist", live.artist)
        assertEquals(0L, live.duration)
    }

    @Test fun continuationPageReadsVideosAndDetectsEnd() {
        val page = fixture("youtube-continuation")
        assertEquals("0123456789A", page.tracks.single().externalId)
        assertEquals(3_782_000L, page.tracks.single().duration)
        assertNull(page.continuation)
    }

    private fun fixture(name: String): YoutubeSearchPage {
        val json = checkNotNull(javaClass.getResource("/search/$name.json")).readText()
        return parseYoutubeSearchPage(Json.parseToJsonElement(json).jsonObject)
    }
}
