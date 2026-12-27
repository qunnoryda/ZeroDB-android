package app.zerodb.player

import org.junit.Assert.*
import org.junit.Test

class SearchCacheTest {
    @Test fun repeatSearchKeepsSourceAndEvictsLeastRecentlyUsed() {
        val cache = SearchCache<SearchRequest, String>(capacity = 2)
        val videos = SearchRequest(Catalog.Youtube, "Teardrop")
        val albums = SearchRequest(Catalog.Albums, "Teardrop")
        val other = SearchRequest(Catalog.Youtube, "Roads")
        cache[videos] = "video"
        cache[albums] = "album"
        assertEquals("video", cache[videos])
        cache[other] = "second video"
        assertNull(cache[albums])
        assertEquals("video", cache[videos])
        assertEquals("second video", cache[other])
    }

    @Test fun hitsDoNotExtendExpiryAndRetryCanRemoveHit() {
        var time = 0L
        val cache = SearchCache<String, String>(ttlNanos = 10, now = { time })
        cache["query"] = "result"
        time = 9
        assertEquals("result", cache["query"])
        time = 10
        assertNull(cache["query"])
        cache["query"] = "fresh result"
        cache.remove("query")
        assertNull(cache["query"])
    }

    @Test fun configuredSourceUsesItsOwnExpiryAndSettingsRevision() {
        var time = 0L
        val cache = SearchCache<SearchRequest, String>(ttlNanos = 100, now = { time })
        val before = SearchRequest(Catalog.Computer, "Chopin", settingsRevision = 1)
        val after = before.copy(settingsRevision = 2)
        cache.put(before, "old server", ttlNanos = 30)
        assertNull(cache[after])
        time = 29
        assertEquals("old server", cache[before])
        time = 30
        assertNull(cache[before])
    }
}
