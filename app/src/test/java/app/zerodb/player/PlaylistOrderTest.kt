package app.zerodb.player

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.*
import org.junit.Test

class PlaylistOrderTest {
    private class FakeDao : CollectionDao {
        val rows = mutableListOf<SyncRow>()
        override fun observe(owner: String): Flow<List<SyncRow>> = flowOf(rows.filter { it.owner == owner && !it.deleted })
        override fun get(owner: String, kind: String, uid: String) = rows.find { it.owner == owner && it.kind == kind && it.uid == uid }
        override fun getBatch(owner: String, kind: String, ids: List<String>) = ids.mapNotNull { get(owner, kind, it) }
        override fun active(owner: String, kind: String) = rows.filter { it.owner == owner && it.kind == kind && !it.deleted }
        override fun known(owner: String, kind: String) = rows.filter { it.owner == owner && it.kind == kind }.map { it.uid }
        override fun pending(owner: String) = rows.filter { it.owner == owner && it.pending }
        override fun put(row: SyncRow) { rows.removeAll { it.owner == row.owner && it.kind == row.kind && it.uid == row.uid }; rows.add(row) }
        override fun putBatch(rows: List<SyncRow>) { rows.forEach(::put) }
        override fun point(owner: String, key: String): Long? = null
        override fun put(point: SyncPoint) = Unit
        override fun resetPoints(owner: String) = Unit
        override fun clearActive() = Unit
    }

    private fun item(uid: String, position: Long, playlist: String = "p", deleted: Boolean = false, owner: String = "alice") =
        SyncRow(owner, "playlist_item", uid, """{"playlist":"$playlist","recording":"r","position":$position,"added_at":7}""", 10, deleted)
    private fun setup(vararg items: SyncRow) = FakeDao().apply {
        put(SyncRow("alice", "playlist", "p", "{}", 10))
        items.forEach(::put)
    }
    private fun ordered(dao: FakeDao) = CollectionSnapshot(dao.rows.filter { it.owner == "alice" }).items["p"].orEmpty().map { it.uid }

    @Test fun newTracksCanBeAddedAtBothEndsWithoutChangingExistingPositions() {
        val dao = setup(item("a", 9), item("b", 30), item("deleted", -100, deleted = true))
        val ids = listOf("top", "new-top", "end")
        for (id in ids) dao.put(SyncRow("alice", "recording", id, "{}", 1))
        val edits = CollectionEdits(dao, "alice", 100)
        edits.add("p", "top", PlaylistInsertPosition.Start)
        edits.add("p", "new-top", PlaylistInsertPosition.Start)
        edits.add("p", "end")
        val tracks = CollectionSnapshot(dao.rows).items.getValue("p")
        assertEquals(listOf("new-top", "top", "r", "r", "end"), tracks.map { it.text("recording") })
        assertEquals(listOf(7L, 8L, 9L, 30L, 31L), tracks.map { it.number("position") })
        assertFalse(dao.get("alice", "playlist_item", "a")!!.pending)
        assertFalse(dao.get("alice", "playlist_item", "b")!!.pending)
    }

    @Test fun emptyAndExtremePlaylistsKeepValidSignedPositions() {
        val empty = setup()
        empty.put(SyncRow("alice", "recording", "new", "{}", 1))
        CollectionEdits(empty, "alice", 100).add("p", "new", PlaylistInsertPosition.Start)
        assertEquals(0L, empty.active("alice", "playlist_item").single().number("position"))

        val extreme = setup(item("first", Long.MIN_VALUE), item("last", Long.MAX_VALUE))
        extreme.put(SyncRow("alice", "recording", "new", "{}", 1))
        CollectionEdits(extreme, "alice", 100).add("p", "new", PlaylistInsertPosition.Start)
        val rows = CollectionSnapshot(extreme.rows).items.getValue("p")
        assertEquals(listOf(-1L, 0L, 1L), rows.map { it.number("position") })
        assertEquals(listOf("first", "last"), rows.drop(1).map { it.uid })
    }

    @Test fun movesBothDirectionsAndMarksChangedRowsForSync() {
        val dao = setup(item("a", 0), item("b", 1), item("c", 2), item("d", 3))
        CollectionEdits(dao, "alice", 100).movePlaylistItem("p", "a", "c")
        assertEquals(listOf("b", "c", "a", "d"), ordered(dao))
        assertEquals(setOf("a", "b", "c"), dao.pending("alice").map { it.uid }.toSet())
        assertEquals(7L, dao.get("alice", "playlist_item", "a")!!.number("added_at"))
        assertEquals(100L, dao.get("alice", "playlist_item", "a")!!.updated)
        CollectionEdits(dao, "alice", 101).movePlaylistItem("p", "d", "b")
        assertEquals(listOf("d", "b", "c", "a"), ordered(dao))
    }

    @Test fun duplicatePositionsBecomeUniqueAndUidBreaksInitialTies() {
        val dao = setup(item("c", 9), item("b", 5), item("a", 5))
        CollectionEdits(dao, "alice", 5).movePlaylistItem("p", "c", "a")
        assertEquals(listOf("c", "a", "b"), ordered(dao))
        assertEquals(listOf(0L, 1L, 2L), ordered(dao).map { dao.get("alice", "playlist_item", it)!!.number("position") })
        assertTrue(dao.pending("alice").all { it.updated == 11L })
    }

    @Test fun invalidMovesAndInactiveRowsDoNotChangeAnything() {
        val dao = setup(item("a", 0), item("b", 1), item("deleted", 2, deleted = true), item("other", 0, "q"), item("foreign", 0, owner = "bob"))
        val original = dao.rows.toList()
        val edit = CollectionEdits(dao, "alice", 100)
        edit.movePlaylistItem("p", "a", "a")
        edit.movePlaylistItem("p", "a", "deleted")
        edit.movePlaylistItem("p", "other", "a")
        edit.movePlaylistItem("p", "foreign", "a")
        edit.movePlaylistItem("missing", "a", "b")
        assertEquals(original, dao.rows)
        dao.put(dao.get("alice", "playlist", "p")!!.copy(deleted = true))
        val deletedPlaylist = dao.rows.toList()
        edit.movePlaylistItem("p", "a", "b")
        assertEquals(deletedPlaylist, dao.rows)
    }

    @Test fun favoritesKeepCustomOrderAcrossSyncWithNewLikesAboveIt() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/collection/favorite-order-page.json"))
            .use { it.readBytes() }
        val rows = parsePage("alice", bytes).rows
        val originalLikes = rows.filter { it.kind == "favorite" }
        val previousOrder = rows.single { it.kind == "setting" }
        val dao = setup(*rows.toTypedArray())
        assertEquals(listOf("new", "first", "second"), CollectionSnapshot(rows).favorites.map { it.uid })

        CollectionEdits(dao, "alice", 100).moveFavorite("second", "first")
        val pending = dao.pending("alice").single()
        assertEquals(FAVORITE_ORDER_SETTING, pending.uid)
        assertEquals(listOf("new", "second", "first"), pending.favoriteOrder())
        assertEquals(pending.data, pending.wire()["data"])
        assertEquals(originalLikes, dao.rows.filter { it.kind == "favorite" })

        val removedLater = originalLikes.single { it.uid == "second" }.change(90, remove = true)
        val recreated = CollectionSnapshot(
            originalLikes.filterNot { it.uid == "second" } + removedLater + pending,
        )
        assertTrue(pending.wins(previousOrder))
        assertEquals(listOf("new", "first"), recreated.favorites.map { it.uid })
    }

    @Test fun favoritesWithoutCustomOrderKeepNewestFirstUntilMoved() {
        val first = SyncRow("alice", "favorite", "a", """{"recording":"r1","created_at":10}""", 100)
        val second = SyncRow("alice", "favorite", "b", """{"recording":"r2","created_at":20}""", 20)
        val dao = setup(first, second)
        assertEquals(listOf("b", "a"), CollectionSnapshot(dao.rows).favorites.map { it.uid })
        val edits = CollectionEdits(dao, "alice", 110)
        edits.moveFavorite("a", "missing")
        assertTrue(dao.pending("alice").isEmpty())
        edits.moveFavorite("a", "b")
        assertEquals(listOf("a", "b"), CollectionSnapshot(dao.rows).favorites.map { it.uid })
    }
}
