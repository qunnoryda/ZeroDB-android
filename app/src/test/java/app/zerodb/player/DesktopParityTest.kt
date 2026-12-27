package app.zerodb.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.*
import org.junit.Test

class DesktopParityTest {
    @Test fun crossfadeUsesTheActualOverlapWindow() {
        assertEquals(0f, crossfadeFraction(2_000, 2_000), 0.001f)
        assertEquals(0.5f, crossfadeFraction(1_000, 2_000), 0.001f)
        assertEquals(1f, crossfadeFraction(-20, 2_000), 0.001f)
    }
    @Test fun importRetainsOrderAndAvoidsAmbiguousLocalMatches() {
        val first = Track("content://local/1", "Intro", "A Band", "", 1, 1, 1, 70_000)
        val other = first.copy(uri = "content://local/2", artist = "Other")
        val entries = parsePlaylistFile("test.m3u8", """#EXTM3U
            |Intro.mp3
            |#EXTINF:70,A Band - Intro
            |music/Intro.mp3
            |#EXTINF:-1,Remote track
            |https://www.youtube.com/watch?v=abcDEF_1234
        """.trimMargin())
        val tracks = matchPlaylistEntries(entries, listOf(first, other))
        assertEquals(2, tracks.size)
        assertEquals(first, tracks.first())
        assertEquals("abcDEF_1234", tracks.last().externalId)
    }

    @Test fun importsQuotedCsvAndXspf() {
        val csv = "Track Name,Artist Name(s)\r\n\"Hello, \"\"world\"\"\",A Band\r\n"
        assertEquals(PlaylistEntry("", "Hello, \"world\"", "A Band"), parsePlaylistFile("x.csv", csv).single())
        val xspf = """<playlist xmlns="http://xspf.org/ns/0/"><trackList>
            <track><location>music/test.ogg</location><title>A &amp; B</title><creator>A Band</creator></track>
            </trackList></playlist>"""
        assertEquals(PlaylistEntry("music/test.ogg", "A & B", "A Band"), parsePlaylistFile("x.xspf", xspf).single())
    }

    @Test fun replayGainUsesAlbumFallbackAndProtectsPeaks() {
        val tags = mapOf("REPLAYGAIN_TRACK_GAIN" to "-5.0 dB", "REPLAYGAIN_ALBUM_GAIN" to "+6.0 dB",
            "REPLAYGAIN_ALBUM_PEAK" to "1.0")
        assertEquals(0.0, replayGainDb(ReplayGainMode.Album, tags), 0.001)
        assertEquals(-5.0, replayGainDb(ReplayGainMode.Album, tags.filterKeys { "TRACK" in it }), 0.001)
        assertEquals(0.0, replayGainDb(ReplayGainMode.Off, tags), 0.001)
    }

    @Test fun listenBrainzUsesActualDurationAndSecondsTimestamp() {
        assertFalse(qualifiesForListenBrainz(200_000, 99_999))
        assertTrue(qualifiesForListenBrainz(800_000, 240_000))
        val track = Track("content://local/1", "Intro", "A Band", "Album", 1, 1, 1, 200_000)
        val listen = listenBrainzPayload(track, 1_701_000_123_456)
        assertEquals("1701000123", listen.str("listened_at"))
        assertEquals("Intro", listen.obj("track_metadata").str("track_name"))
    }

    @Test fun updateCheckerIgnoresWindowsReleasesAndPrereleases() {
        val json = checkNotNull(javaClass.getResource("/releases/android-versions.json")).readText()
        assertEquals("0.10.0", findAndroidUpdate(Json.parseToJsonElement(json).jsonArray, "0.6.5")?.version)
        assertNull(findAndroidUpdate(Json.parseToJsonElement(json).jsonArray, "0.10.0"))
    }

    @Test fun aPreviewIsOlderThanTheReleaseWithTheSameNumbers() {
        val json = checkNotNull(javaClass.getResource("/releases/android-versions.json")).readText()
        val releases = Json.parseToJsonElement(json).jsonArray
        assertEquals("0.10.0", findAndroidUpdate(releases, "0.10-preview")?.version)
        assertNull(findAndroidUpdate(releases, "0.10"))
        assertNull(findAndroidUpdate(releases, "1.0-preview"))
    }
}
