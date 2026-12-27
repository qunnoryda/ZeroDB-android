package app.zerodb.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class PlaylistSourcesTest {
    private fun fixture(name: String) =
        checkNotNull(javaClass.getResource("/playlist-import/$name.json")).readText()

    @Test fun normalizesSupportedLinksAndRejectsOtherHosts() {
        assertEquals("https://www.youtube.com/@channel",
            PlaylistSource.YouTube.profileUrl("youtube.com/@channel/playlists?si=example"))
        assertEquals("https://soundcloud.com/test-user",
            PlaylistSource.SoundCloud.profileUrl("https://soundcloud.com/test-user/likes"))
        assertNull(PlaylistSource.YouTube.profileUrl("https://youtube.com/watch?v=abc"))
        assertNull(PlaylistSource.SoundCloud.profileUrl("https://soundcloud.com.evil.example/user"))
        assertNull(PlaylistSource.SoundCloud.playlistUrl("https://user@soundcloud.com/a/sets/b"))
        assertEquals("https://open.spotify.com/album/4aawyAB9vmqN3uQ7FjRGTy",
            PlaylistSource.Spotify.playlistUrl("spotify:album:4aawyAB9vmqN3uQ7FjRGTy"))
    }

    @Test fun readsOnlyValidUniqueProfilePlaylists() {
        val response = Json.parseToJsonElement(fixture("profiles")).jsonObject
        assertEquals(listOf(ImportCollection("https://www.youtube.com/playlist?list=PLabc", "Mix")),
            PlaylistSource.YouTube.parseCollections(response.obj("youtube")))
        assertEquals(listOf(ImportCollection("https://soundcloud.com/example/sets/mix", "Set")),
            PlaylistSource.SoundCloud.parseCollections(response.obj("soundcloud")))
    }

    @Test fun matchesSpotifyTracksUsingDeezerMetadataAndDuration() {
        val json = fixture("spotify")
        val (name, tracks) = parseSpotifyEmbed("""<script id="__NEXT_DATA__" type="application/json">$json</script>""")
        assertEquals("Mix", name)
        assertEquals(190_000L, tracks.single().durationMs)
        val deezer = Json.parseToJsonElement(fixture("deezer")).jsonObject
        assertEquals("2", Deezer.matchImportTrack(tracks.single(), deezer)?.externalId)
        assertThrows(IllegalArgumentException::class.java) {
            parseSpotifyEmbed("""<script id="__NEXT_DATA__">${json.replace("100", "101")}</script>""")
        }
    }

    @Test fun keepsCsvMetadataWithoutALocalCopy() {
        val entries = parsePlaylistFile("spotify.csv", "Track Name,Artist Name(s)\nSong,Artist")
        val tracks = matchPlaylistEntries(entries, emptyList(), keepMetadata = true)
        assertEquals("Song", tracks.single().title)
        assertEquals("Artist", tracks.single().uri.onlineInfo()?.queryParameter("artist"))
    }
}
