package app.zerodb.player

import org.junit.Assert.assertEquals
import org.junit.Test

class CompletedDownloadsTest {
    @Test fun keepsSharedPartsUntilTheirLastTrackIsRemoved() {
        val downloads = CompletedDownloads(mapOf(
            "first" to setOf("first-manifest", "shared"),
            "second" to setOf("second-manifest", "shared"),
        ))
        assertEquals(setOf("first-manifest"), downloads.remove("first"))
        assertEquals(setOf("shared", "second-manifest"), downloads.protectedParts)
        assertEquals(setOf("shared", "second-manifest"), downloads.remove("second"))
        assertEquals(emptySet<String>(), downloads.protectedParts)
    }

    @Test fun replacementReleasesOnlyPartsNoTrackUses() {
        val downloads = CompletedDownloads(mapOf("one" to setOf("unchanged", "old"), "two" to setOf("old")))
        assertEquals(emptySet<String>(), downloads.replace("one", setOf("unchanged", "new")))
        assertEquals(setOf("old"), downloads.remove("two"))
        assertEquals(setOf("unchanged", "new"), downloads.protectedParts)
        assertEquals(emptySet<String>(), downloads.replace("one", setOf("unchanged", "new")))
    }
}
