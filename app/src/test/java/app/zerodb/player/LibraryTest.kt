package app.zerodb.player

import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryTest {
    @Test fun groupsByMediaStoreIdsAndPreservesAlbumOrder() {
        val first = Track("1", "Z", "A", "Same", 1, 10, 1, 1000)
        val second = first.copy(uri = "2", title = "B", number = 2)
        val other = first.copy(uri = "3", title = "A", artistId = 2, albumId = 11)
        val library = Library(listOf(second, other, first))
        assertEquals(listOf(other, second, first), library.tracks)
        assertEquals(2, library.artists.size)
        assertEquals(2, library.albums.size)
        assertEquals(listOf(first, second), library.albums.first { it.id == 10L }.tracks)
    }

    @Test fun timeLabelsHandleUnknownAndLongTracks() {
        assertEquals("0:00", clockText(Long.MIN_VALUE))
        assertEquals("1:01", clockText(61999))
        assertEquals("61:00", clockText(3660000))
    }
}
