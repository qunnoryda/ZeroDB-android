package app.zerodb.player

internal data class PlaylistItemRemovals(
    val pending: Map<String, SyncRow> = emptyMap(),
    private val writing: Map<String, SyncRow> = emptyMap(),
) {
    val hiddenIds = pending.keys + writing.keys

    fun stage(row: SyncRow) = copy(pending = pending + (row.uid to row))

    fun forPlaylist(playlistUid: String) = pending.filterValues { it.text("playlist") == playlistUid }

    fun undo(playlistUid: String) = copy(pending = pending - forPlaylist(playlistUid).keys)

    fun beginCommit(rows: Map<String, SyncRow>) =
        copy(pending = pending - rows.keys, writing = writing + rows)

    fun onWriteFailed(ids: Set<String>) = copy(writing = writing - ids)

    fun observe(snapshot: CollectionSnapshot): PlaylistItemRemovals {
        if (hiddenIds.isEmpty()) return this
        return copy(
            pending = pending.filterValues(snapshot::containsPlaylistItem),
            writing = writing.filterValues(snapshot::containsPlaylistItem),
        )
    }
}

internal fun CollectionSnapshot.containsPlaylistItem(row: SyncRow) =
    items[row.text("playlist")]?.any { it.uid == row.uid } == true
