package app.zerodb.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistItemRemovalsTest {
    private val first = item("first", "a")
    private val second = item("second", "a")
    private val other = item("other", "b")

    @Test
    fun undoRestoresOnlyTheTracksInThatPlaylistAndLeavesNothingToCommit() {
        val state = PlaylistItemRemovals().stage(first).stage(other).stage(second).undo("a")

        assertTrue(state.forPlaylist("a").isEmpty())
        assertEquals(setOf("other"), state.hiddenIds)
    }

    @Test
    fun trackStaysHiddenUntilTheLocalDeletionIsObserved() {
        val staged = PlaylistItemRemovals().stage(first)
        val committing = staged.beginCommit(staged.forPlaylist("a"))

        assertTrue(committing.undo("a").pending.isEmpty())
        assertEquals(setOf("first"), committing.observe(CollectionSnapshot(listOf(first))).hiddenIds)
        assertTrue(committing.observe(CollectionSnapshot(listOf(first.copy(deleted = true)))).hiddenIds.isEmpty())
    }

    @Test
    fun aRemoteDeletionClearsUndoAndAFailedLocalWriteRevealsTheTrackAgain() {
        val staged = PlaylistItemRemovals().stage(first)
        assertTrue(staged.observe(CollectionSnapshot(emptyList())).forPlaylist("a").isEmpty())

        val writing = staged.beginCommit(staged.forPlaylist("a"))
        assertTrue(writing.onWriteFailed(setOf("first")).hiddenIds.isEmpty())
    }

    private fun item(uid: String, playlist: String) =
        SyncRow("owner", "playlist_item", uid, """{"playlist":"$playlist"}""", updated = 1L)
}
