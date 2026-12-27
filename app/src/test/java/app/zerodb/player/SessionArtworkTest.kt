package app.zerodb.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SessionArtworkTest {
    @Test fun onlineTracksKeepTheSameArtworkKeyAsThePlayerIncludingFallbackMetadata() {
        val track = networkTrack(SOUND, "123", "Наш трек", "A & B", 120000, art = "https://i.sndcdn.com/a.jpg")
        assertEquals(track.uri, sessionArtworkKey(track.uri))
        val synced = networkTrack(DEEZER, "123", "Title", "Artist", 120000)
        assertEquals(synced.uri, sessionArtworkKey(synced.uri))
        assertNotEquals(sessionArtworkKey(track.uri), sessionArtworkKey(synced.uri))
    }

    @Test fun localTracksKeepEmbeddedArtworkAndExternalUrlsAreNotTrackKeys() {
        assertNull(sessionArtworkKey("content://media/external/audio/media/45"))
        assertNull(sessionArtworkKey("https://media.zerodb.invalid.example/track"))
        assertNull(sessionArtworkKey("file:///music/song.flac"))
    }

    @Test fun restoredTrackSharesArtworkWithSearchResult() {
        val original = networkTrack(SOUND, "123", "Track", "Artist", 100, art = "https://i.sndcdn.com/art.jpg")
        val restored = networkTrack(SOUND, "123", "Track", "Artist", 101)
        assertEquals(audioKey(original.uri), audioKey(restored.uri))
        assertNotEquals(audioKey(original.uri), audioKey(networkTrack(DEEZER, "123", "Track", "Artist", 101).uri))
    }

    @Test fun soundCloudArtworkUsesOnlyTrackPagesAndTrustedThumbnails() {
        val page = "https://soundcloud.com/artist/song"
        assertEquals(page, soundArtworkRequest("$page?share=1")?.queryParameter("url"))
        assertEquals("https://api.soundcloud.com/tracks/123", soundArtworkRequest("123")?.queryParameter("url"))
        assertNull(soundArtworkRequest("https://example.org/artist/song"))
        fun parse(json: String) = soundThumbnail(Json.parseToJsonElement(json).jsonObject)
        assertEquals("https://i1.sndcdn.com/art.jpg",
            parse("""{"thumbnail_url":"https://i1.sndcdn.com/art.jpg"}""").toString())
        assertNull(parse("""{"thumbnail_url":"https://sndcdn.com.example/art.jpg"}"""))
        assertNull(parse("""{"thumbnail_url":"http://i1.sndcdn.com/art.jpg"}"""))
        assertNull(parse("{}"))
    }
}
