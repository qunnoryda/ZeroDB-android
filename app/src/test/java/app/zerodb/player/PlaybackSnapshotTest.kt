package app.zerodb.player

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class PlaybackSnapshotTest {
    @Test
    fun preservesQueueOrderDuplicatePositionsAndPlaybackSettings() {
        val first = local(1)
        val second = local(2)
        val snapshot = PlaybackSnapshot(listOf(first, second, first), 2, 330, true, 2)

        assertEquals(snapshot, decodePlaybackSnapshot(encodePlaybackSnapshot(snapshot)))
    }

    @Test
    fun savesOnlyVerifiableCatalogIdentifiersAndOmitsStreamAndArtworkSecrets() {
        val publicSound = networkTrack(
            SOUND, "https://soundcloud.com/artist/track?secret_token=hidden", "Track", "Artist", 1000,
            art = "https://art.example/cover?signature=hidden",
        )
        val virtualUri = publicSound.uri.toHttpUrl().newBuilder()
            .addQueryParameter("stream", "https://user:password@stream.example/track?signature=hidden")
            .build().toString()
        val rawStream = local(1).copy(uri = "https://user:password@stream.example/track?signature=hidden")
        val snapshot = PlaybackSnapshot(listOf(rawStream, local(2), publicSound.copy(uri = virtualUri)), 2, 2000, false, 0)
        val encoded = encodePlaybackSnapshot(snapshot)

        assertFalse(encoded.contains("hidden"))
        assertFalse(encoded.contains("password"))
        assertFalse(encoded.contains("stream.example"))
        assertFalse(encoded.contains("art.example"))
        val restored = requireNotNull(decodePlaybackSnapshot(encoded))
        assertEquals(2, restored.tracks.size)
        assertEquals(1, restored.index)
        assertEquals(1000L, restored.positionMs)
        val sound = restored.tracks.last()
        assertEquals("https://soundcloud.com/artist/track", sound.externalId)
        assertEquals("/track.m3u8", sound.uri.toHttpUrl().encodedPath)
    }

    @Test
    fun preservesSafeServerCoverIdAndRejectsCredentialBearingServerCover() {
        val safe = networkTrack(SERVER + "home", "101", "A", "B", 15_000, art = "album-01")
        val withCredentials = networkTrack(SERVER + "home", "102", "C", "D", 10_000,
            art = "https://server.example/rest/getCoverArt?id=cover&p=secret")
        val snapshot = PlaybackSnapshot(listOf(safe, withCredentials), 0, 0, false, 1)

        val encoded = encodePlaybackSnapshot(snapshot)
        assertFalse(encoded.contains("secret"))
        val tracks = requireNotNull(decodePlaybackSnapshot(encoded)).tracks
        assertEquals("album-01", tracks[0].uri.toHttpUrl().queryParameter("art"))
        assertEquals("", tracks[1].uri.toHttpUrl().queryParameter("art"))
    }

    @Test
    fun retainsOneThousandTracksAroundActiveItemAndRemapsItsIndex() {
        val tracks = List(1600) { local(it) }
        val middle = PlaybackSnapshot(tracks, 800, -1, false, 0)
        val atEnd = middle.copy(index = 1599)

        val restoredMiddle = requireNotNull(decodePlaybackSnapshot(encodePlaybackSnapshot(middle)))
        assertEquals(tracks.subList(300, 1300), restoredMiddle.tracks)
        assertEquals(500, restoredMiddle.index)
        assertEquals(0L, restoredMiddle.positionMs)

        val restoredEnd = requireNotNull(decodePlaybackSnapshot(encodePlaybackSnapshot(atEnd)))
        assertEquals(tracks.subList(600, 1600), restoredEnd.tracks)
        assertEquals(999, restoredEnd.index)
    }

    @Test
    fun keepsSupportedQueueWhenActiveItemCannotBeSaved() {
        val first = local(1)
        val second = local(2)
        val unsupported = local(3).copy(uri = "https://example.test/temporary.mp3")
        val snapshot = PlaybackSnapshot(listOf(first, unsupported, second), 1, 900, false, 0)

        assertEquals(PlaybackSnapshot(listOf(first, second), 1, 0, false, 0),
            decodePlaybackSnapshot(encodePlaybackSnapshot(snapshot)))

        val unsupportedAtEnd = snapshot.copy(tracks = listOf(first, unsupported))
        assertEquals(PlaybackSnapshot(listOf(first), 0, 0, false, 0),
            decodePlaybackSnapshot(encodePlaybackSnapshot(unsupportedAtEnd)))
    }

    @Test
    fun preservesArchiveFileNamesContainingUrlDelimiters() {
        val id = "collection/01 #1?.mp3"
        val track = networkTrack(ARCHIVE, id, "Track", "Artist", 1000)
        val snapshot = PlaybackSnapshot(listOf(track), 0, 500, false, 0)

        val restored = requireNotNull(decodePlaybackSnapshot(encodePlaybackSnapshot(snapshot)))
        assertEquals(id, restored.tracks.single().externalId)
        assertEquals(500L, restored.positionMs)
        val url = requireNotNull(archiveFileUrl(id))
        assertEquals("01 #1?.mp3", url.pathSegments.last())
        assertNull(url.query)
        assertNull(url.fragment)
    }

    @Test
    fun rejectsInvalidCurrentTrackUnsupportedVersionsAndCorruptPayloads() {
        val valid = PlaybackSnapshot(listOf(local(1)), 0, 0, false, 0)
        val invalid = valid.copy(tracks = listOf(local(1).copy(uri = "content://other/external/audio/media/1")))
        val encoded = encodePlaybackSnapshot(valid)

        assertNull(decodePlaybackSnapshot(encodePlaybackSnapshot(invalid)))
        assertNull(decodePlaybackSnapshot(encoded.replace("\"version\":1", "\"version\":2")))
        assertNull(decodePlaybackSnapshot(encoded.replace("\"index\":0", "\"index\":1")))
        assertNull(decodePlaybackSnapshot(encoded.replace("\"repeatMode\":0", "\"repeatMode\":5")))
        assertNull(decodePlaybackSnapshot(encoded.replace("content://media/", "content://malicious/")))
        assertNull(decodePlaybackSnapshot(encoded.dropLast(1)))
        assertNull(decodePlaybackSnapshot("null"))
    }

    private fun local(id: Int) = Track(
        "content://media/external/audio/media/$id", "Track $id", "Artist", "Album", 2L, 3L, id, 1000L,
    )
}
