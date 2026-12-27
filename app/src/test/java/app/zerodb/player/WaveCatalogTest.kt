package app.zerodb.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class WaveCatalogTest {
    private fun fixture(name: String) = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/wave/$name")).readText(),
    ).jsonObject

    @Test fun matchesArtistIgnoringCaseAndSpacesOnly() {
        val json = fixture("artist-search.json")
        assertEquals(399L, WaveCatalog.parseArtist(json, "  RADIOHEAD ")?.id)
        assertEquals(1L, WaveCatalog.parseArtist(json, "radiohead tribute")?.id)
        assertNull(WaveCatalog.parseArtist(json, "Radio head"))
        assertNull(WaveCatalog.parseArtist(json, "Radiohead Live"))
    }

    @Test fun skipsUnusableRowsAndKeepsRankAndDurationInMilliseconds() {
        val tracks = WaveCatalog.parseTracks(fixture("radio.json"))
        assertEquals(2, tracks.size)
        val first = tracks[0]
        assertEquals(DEEZER, first.track.provider)
        assertEquals("138540277", first.track.externalId)
        assertEquals("Sit Down. Stand Up", first.track.title)
        assertEquals("Radiohead", first.track.artist)
        assertEquals("Hail To the Thief", first.track.album)
        assertEquals(259_000L, first.track.duration)
        assertEquals(484348L, first.rank)
        assertFalse(first.known)
        assertNull(first.energy)
        assertEquals("Karma Police", tracks[1].track.title)
    }

    @Test fun parsesRelatedArtistsWithoutBrokenRows() {
        val artists = WaveCatalog.parseArtists(fixture("related.json"))
        assertEquals(listOf(WaveArtist(664, "Jeff Buckley")), artists)
    }

    @Test fun errorBodyThrows() {
        try {
            WaveCatalog.parseTracks(fixture("error.json"))
            fail("an error body must not be read as an empty list")
        } catch (_: IllegalStateException) {
        }
    }

    @Test fun soundWithGainAndNoTempoGivesEnergyInRange() {
        val energy = requireNotNull(WaveCatalog.parseSound(fixture("track-sound.json"))?.energy)
        assertEquals(0.2f, energy, 0.001f)
    }

    @Test fun soundWithNoGainAndNoTempoGivesNoEnergy() {
        assertNull(WaveCatalog.parseSound(fixture("track-silent.json"))?.energy)
    }

    @Test fun unknownRecordingIsNotAnError() {
        assertNull(WaveCatalog.parseSound(fixture("track-unknown.json")))
    }

    @Test fun songRadioReadsArtistsApartFromAlbumAndYear() {
        val tracks = parseSongRadio(fixture("song-radio.json"))
        assertEquals(listOf("Quiet Harbour", "夜の歌 - Night Song"), tracks.map { it.title })
        assertEquals("Maple Echo, North Pier", tracks[0].artist)
        assertEquals("Shoreline", tracks[0].album)
        assertEquals(173_000L, tracks[0].duration)
        assertEquals(YOUTUBE_MUSIC, tracks[0].provider)
        assertEquals("Maple Echo", mainArtist(tracks[0].artist))
        assertTrue(SongKey("night song", "lantern") in songForms(tracks[1].title, tracks[1].artist))
    }
}
