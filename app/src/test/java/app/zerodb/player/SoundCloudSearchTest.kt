package app.zerodb.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SoundCloudSearchTest {
    @Test fun usesOnlyAWellFormedPublicIdentifierFromTheExtractorCache() {
        val id = "abcdefghijklmnopqrstuvwxyz012345"
        assertEquals(id, parseSoundCloudSearchClient("""{"yt-dlp_version":"2026.01.01","data":"$id"}"""))
        assertEquals(id, parseSoundCloudSearchClient("\"$id\""))
        assertNull(parseSoundCloudSearchClient("""{"data":null}"""))
        assertNull(parseSoundCloudSearchClient("""{"data":"invalid"}"""))
    }

    @Test fun filtersUnplayableItemsAndKeepsSourceOrder() {
        val fixture = checkNotNull(javaClass.getResource("/search/soundcloud-tracks.json")).readText()
        val root = Json.parseToJsonElement(fixture).jsonObject
        val (song, another) = parseSoundCloudSearch(root, 20).also { assertEquals(2, it.size) }
        assertEquals(SOUND, song.provider)
        assertEquals("https://soundcloud.com/band/song", song.externalId)
        assertEquals("The Band", song.artist)
        assertEquals("Band - Song", song.title)
        assertEquals(245001L, song.duration)
        assertTrue(song.uri.startsWith("https://media.zerodb.invalid/track.m3u8"))
        assertEquals("Other", another.artist)
        assertEquals("https://i1.sndcdn.com/avatar-fixture-large.jpg", another.uri.onlineInfo()?.queryParameter("art"))
        assertEquals(listOf(song), parseSoundCloudSearch(root, 1))
    }
}
