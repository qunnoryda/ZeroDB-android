package app.zerodb.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class AdditionalCatalogsTest {
    @Test fun jamendoReturnsOnlyTracksWithAStreamOnJamendo() {
        val response = fixture("jamendo").jsonObject
        checkJamendoResponse(response)
        val track = parseJamendo(response).single()
        assertEquals(JAMENDO, track.provider)
        assertEquals("1234", track.externalId)
        assertEquals(187_000L, track.duration)
        assertEquals("Shoreline", track.album)
    }

    @Test fun suspendedJamendoClientIsRecognizedSeparatelyFromAnEmptySearch() {
        assertThrows(JamendoClientIdRejected::class.java) { checkJamendoResponse(fixture("jamendo-rejected").jsonObject) }
    }

    @Test fun audiusFiltersUnavailableAndGatedTracks() {
        val track = parseAudius(fixture("audius").jsonObject).single()
        assertEquals(AUDIUS, track.provider)
        assertEquals("Maple Echo", track.artist)
        assertEquals("https://content.audius.co/cover.jpg", track.uri.onlineInfo()?.queryParameter("art"))
    }

    @Test fun archiveKeepsTheDesktopIdAndEncodesFilePaths() {
        val root = fixture("archive").jsonObject
        val tracks = parseArchiveTracks("harbour-audio", root)
        assertEquals(listOf("Dawn & Dusk", "Horizon"), tracks.map { it.title })
        assertEquals(181_000L, tracks.last().duration)
        assertEquals("https://archive.org/download/harbour-audio/audio/01%20Dawn%20&%20Dusk.mp3",
            archiveFileUrl(tracks.first().externalId).toString())
        assertNull(archiveFileUrl("harbour-audio/../wrong.mp3"))
        assertTrue(parseArchiveTracks("another-item", root).isEmpty())
        val source = tracks.first()
        val restored = SyncRow("owner", "recording", "record", """{"provider":"internet_archive",
            "external_id":"harbour-audio/audio/01 Dawn & Dusk.mp3","title":"Dawn & Dusk"}""", 1).onlineTrack()
        assertEquals(source.externalId, restored.externalId)
        assertEquals(audioKey(source.uri), audioKey(restored.uri))
    }

    @Test fun youtubeMusicReadsArtistsAlbumsAndTrackDuration() {
        val tracks = parseYoutubeMusic(fixture("youtube-music"), 20)
        val track = tracks.single()
        assertEquals(YOUTUBE_MUSIC, track.provider)
        assertEquals("Maple Echo", track.artist)
        assertEquals("Shoreline", track.album)
        assertEquals(221_000L, track.duration)
    }

    private fun fixture(name: String) = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/catalogs/$name.json")).readText(),
    )
}
