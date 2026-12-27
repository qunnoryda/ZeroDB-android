package app.zerodb.player

data class Track(
    val uri: String, val title: String, val artist: String, val album: String,
    val artistId: Long, val albumId: Long, val number: Int, val duration: Long,
    val provider: String = "", val externalId: String = "", val isrc: String = "",
    /** Known only for the music of the phone. */
    val genre: String = "",
) {
    internal val onlineKey: String? by lazy { onlineAudioKey(uri) }
}

data class Group(val id: Long, val name: String, val tracks: List<Track>)

class Library(items: List<Track>) {
    val index = TrackIndex(items)
    val tracks = items.sortedBy { it.title.lowercase() }
    val albums = tracks.groupBy { it.albumId }.map { (id, rows) ->
        Group(id, rows.first().album, rows.sortedBy { it.number })
    }.sortedBy { it.name.lowercase() }
    val artists = tracks.groupBy { it.artistId }.map { (id, rows) ->
        Group(id, rows.first().artist, rows)
    }.sortedBy { it.name.lowercase() }
}

fun clockText(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}
