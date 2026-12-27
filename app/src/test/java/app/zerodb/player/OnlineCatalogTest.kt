package app.zerodb.player

import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

class OnlineCatalogTest {
    @Test fun repeatPlaybackSkipsSearchAndExpiredMatchesAreReplaced() {
        val matches = TrackMatches()
        var searches = 0
        fun lookup() = (++searches).toString()
        repeat(2) { assertEquals("1", matches.resolve("track", ::lookup) { Stream(it) }.url) }
        assertEquals(1, searches)
        val replacement = matches.resolve("track", ::lookup) {
            if (it == "1") throw java.io.IOException()
            Stream(it)
        }
        assertEquals("2", replacement.url)
    }
    @Test fun artworkRequiresCorrectArtistAndTrustedImageHost() {
        val data = Json.parseToJsonElement("""{"data":[
            {"title":"Hello","artist":{"name":"Someone"},"album":{"cover_big":"https://e.dzcdn.net/wrong"}},
            {"title":"Hello","artist":{"name":"Adele"},"album":{"cover_big":"https://e.dzcdn.net.invalid/other",
             "cover_medium":"https://e.dzcdn.net/right"}}
        ]}""").jsonObject
        assertEquals("/right", deezerCover(data, SongName("HELLO", "adele"))?.encodedPath)
        assertNull(deezerCover(data, SongName("Hello", "Another")))
        assertNull(deezerCover(data, SongName("Hello Again", "Adele")))
    }
    @Test fun audioPartsCoverExactlyOneFile() {
        for (size in listOf(1L, 65536L, 65537L, 176228L, 5_123_567L, 512 * MIB)) {
            val parts = audioRanges(size)
            assertTrue(parts.size in 1..4)
            assertEquals(0L, parts.first().first)
            assertEquals(size - 1, parts.last().last)
            assertTrue(parts.all { !it.isEmpty() })
            assertTrue(parts.zipWithNext().all { (left, right) -> left.last + 1 == right.first })
        }
    }
    @Test fun offlineQueueKeepsLocalAndDownloadedTracksInPlaylistOrder() {
        val missing = networkTrack(YOUTUBE, "abcdefghijk", "Missing", "Band", 120_000)
        val downloaded = networkTrack(YOUTUBE, "abcdefghijl", "Saved", "Band", 120_000)
        val local = Track("content://media/external/audio/media/10", "Local", "Band", "", 0, 0, 0, 120_000)
        val streamingOnly = networkTrack(JAMENDO, "31", "Streaming only", "Band", 120_000)
        val saved = setOf(audioKey(downloaded.uri), audioKey(streamingOnly.uri))
        val playlist = listOf(missing, local, streamingOnly, downloaded, local)

        assertEquals(listOf(local, downloaded, local), playlist.filter { it.availableOffline(saved) })
    }

    @Test fun cacheKeysFollowSourceIdentityAcrossSync() {
        val search = networkTrack(YOUTUBE, "abcdefghijk", "Song", "Band", 120000, art = "art")
        val synced = networkTrack(YOUTUBE, "abcdefghijk", "Song!", "Band", 120001)
        assertEquals(audioKey(search.uri), audioKey(synced.uri))
        assertNotEquals(audioKey(search.uri), audioKey(networkTrack(DEEZER, "abcdefghijk", "Song", "Band", 0).uri))
        assertNotEquals(audioKey(networkTrack("", "", "One", "Band", 0).uri),
            audioKey(networkTrack("", "", "Two", "Band", 0).uri))
        assertNotEquals(audioKey("https://cdn.example/segment1"), audioKey("https://cdn.example/segment2"))
    }

    @Test fun cacheSeparatesRenditionsAndKeepsExistingDownloadsReadable() {
        val root = audioKey(networkTrack(DEEZER, "41", "Song", "Band", 0).uri)
        fun key(video: String, url: String) = renditionCacheKey(root, youtubeRendition(video, url.toHttpUrl()))
        val url = "https://cdn.googlevideo.com/videoplayback?itag=251&clen=123456&lmt=987654"
        val first = key("abcdefghijk", "$url&sig=old")
        assertEquals(first, key("abcdefghijk", "$url&sig=new"))
        assertNotEquals(first, key("abcdefghijl", url))
        assertNotEquals(first, key("abcdefghijk", url.replace("251", "140")))
        assertNotEquals(first, key("abcdefghijk", url.replace("987654", "987655")))
        assertNotEquals(first, key("abcdefghijk", url.replace("123456", "234567")))
        assertEquals(first, downloadCacheKey(root, setOf(first)))
        assertEquals(root, downloadCacheKey(root, setOf(root)))
    }
    private val server = MusicServer("https://music.example.invalid/base/", "listener", "sesame", "home")
    @Test fun subsonicSignsEachRequestAndKeepsCredentialsOutOfQueue() {
        val url = server.url("search3", "query" to "a + b")
        val salt = url.queryParameter("s")!!
        assertNotEquals(salt, server.url("search3").queryParameter("s"))
        assertEquals("a + b", url.queryParameter("query"))
        assertEquals("/base/rest/search3.view", url.encodedPath)
        assertFalse(url.toString().contains("sesame"))
        assertEquals(MessageDigest.getInstance("MD5").digest("sesame$salt".toByteArray()).hex(),
            url.queryParameter("t"))
        val json = Json.parseToJsonElement("""{"subsonic-response":{"status":"ok","searchResult3":{"song":[
            {"id":41,"title":"Title","artist":"Artist","coverArt":"cover","duration":12}]}}}""")
        val track = server.songs(json.jsonObject).single()
        assertEquals("opensubsonic:home", track.provider)
        assertEquals("41", track.externalId)
        assertEquals(12000L, track.duration)
        assertFalse(track.uri.contains("listener"))
        assertFalse(track.uri.contains("music.example"))
        assertEquals("cover", track.uri.onlineInfo()!!.queryParameter("art"))
        assertThrows(java.io.IOException::class.java) {
            server.songs(Json.parseToJsonElement("""{"subsonic-response":{"status":"failed"}}""").jsonObject)
        }
    }

    @Test fun serviceIdsRoundTripWithoutTemporaryUrls() {
        val youtube = parseVideos(YOUTUBE, """{"id":"dGVzdF90ZXM","title":"Band - Song","duration":90.5}""").single()
        assertEquals("Song", youtube.title)
        assertEquals("Band", youtube.artist)
        assertEquals(90500L, youtube.duration)
        assertEquals("dGVzdF90ZXM", youtube.uri.onlineInfo()!!.queryParameter("id"))
        val sound = parseVideos(SOUND, """{"url":"https://soundcloud.com/band/song?si=secret","title":"Song"}""").single()
        assertEquals("https://soundcloud.com/band/song", sound.externalId)
        assertFalse(sound.uri.contains("secret"))
        assertNull(soundPage("https://soundcloud.com.example.invalid/band/song"))
        assertNull(soundPage("http://soundcloud.com/band/song"))
        assertNull(soundPage("https://example.invalid/track"))
        assertTrue(parseVideos(YOUTUBE, """{"id":"--bad","title":"bad"}""").isEmpty())
    }

    @Test fun deezerCatalogAndCopyMatching() {
        val raw = Json.parseToJsonElement("""{"data":[{"id":42,"title":"One","artist":{"name":"Duo"}}]}""")
        assertEquals("Duo", Deezer.releases(raw.jsonObject, false).single().artist)
        val t = networkTrack(YOUTUBE,"test","Song","Duo",100000)
        assertNull(bestMatch("Song","Duo",100000,listOf(t.copy(title="Song Remix"), t.copy(duration=130000))))
        assertEquals(t, bestMatch("Song","Duo",100000,listOf(t.copy(artist="Other"), t)))
    }
}
