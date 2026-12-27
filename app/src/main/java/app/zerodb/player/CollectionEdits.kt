package app.zerodb.player

import kotlinx.serialization.json.*
import java.util.UUID

private fun newUid() = UUID.randomUUID().toString().replace("-", "")

fun SyncRow.change(now: Long, fields: JsonObject = buildJsonObject {}, remove: Boolean = false) =
    copy(payload = JsonObject(data + fields).toString(), updated = maxOf(updated + 1, now),
        deleted = remove, pending = true)

enum class PlaylistInsertPosition { End, Start }

class CollectionEdits(private val dao: CollectionDao, private val user: String,
                      private val now: Long = System.currentTimeMillis(),
                      private val local: TrackIndex? = null) {
    private fun insert(kind: String, data: JsonObject, uid: String = newUid(), time: Long = now): SyncRow {
        val row = SyncRow(user, kind, uid, data.toString(), time, pending = true)
        dao.put(row)
        return row
    }

    private fun live(kind: String, uid: String) = dao.get(user, kind, uid)?.takeUnless { it.deleted }

    fun playlist(name: String, uid: String? = null): String {
        val title = name.trim()
        require(title.isNotEmpty())
        val fields = buildJsonObject {
            put("name", title)
            if (uid == null) put("imported", false)
        }
        if (uid == null) return insert("playlist", fields).uid
        live("playlist", uid)?.let { dao.put(it.change(now, fields)) }
        return uid
    }

    fun remove(row: SyncRow) {
        require(row.owner == user && row.kind in setOf("playlist", "playlist_item", "saved_release", "favorite"))
        val current = live(row.kind, row.uid) ?: return
        dao.put(current.change(now, remove = true))
        if (row.kind == "playlist") {
            dao.active(user, "playlist_item").filter { it.text("playlist") == row.uid }
                .forEach { dao.put(it.change(now, remove = true)) }
        }
    }

    fun recording(track: Track): SyncRow {
        val rows = dao.active(user, "recording")
        val key = trackKey(track.title, track.artist)
        val found = rows.firstOrNull { track.provider.isNotBlank() && track.externalId.isNotBlank() &&
            it.text("provider") == track.provider && it.text("external_id") == track.externalId }
            ?: rows.firstOrNull { track.isrc.isNotBlank() && it.text("isrc") == track.isrc }
            ?: rows.filter { trackKey(it.text("title"), it.text("artist")) == key }
                .minByOrNull { kotlin.math.abs(it.number("duration_ms") - track.duration) }
        return found ?: insert("recording", buildJsonObject {
            put("title", track.title)
            put("artist", track.artist)
            put("album", track.album)
            put("duration_ms", track.duration)
            put("isrc", track.isrc.ifBlank { null })
            put("provider", track.provider.ifBlank { null })
            put("external_id", track.externalId.ifBlank { null })
            put("rating", 0)
        })
    }

    fun add(playlist: String, record: String, placement: PlaylistInsertPosition = PlaylistInsertPosition.End) {
        if (live("playlist", playlist) == null || live("recording", record) == null) return
        val items = playlistItems(playlist)
        val position = when (placement) {
            PlaylistInsertPosition.Start -> when (val first = items.minOfOrNull { it.number("position") }) {
                null -> 0L
                Long.MIN_VALUE -> {
                    writePlaylistPositions(items.sortedWith(playlistOrder))
                    -1L
                }
                else -> first - 1
            }
            PlaylistInsertPosition.End -> when (val last = items.maxOfOrNull { it.number("position") }) {
                null -> 0L
                Long.MAX_VALUE -> {
                    writePlaylistPositions(items.sortedWith(playlistOrder))
                    items.size.toLong()
                }
                else -> last + 1
            }
        }
        insert("playlist_item", buildJsonObject {
            put("playlist", playlist)
            put("recording", record)
            put("position", position)
            put("added_at", now)
        })
    }

    fun movePlaylistItem(playlistUid: String, itemUid: String, targetUid: String) {
        if (live("playlist", playlistUid) == null) return
        movedItems(playlistItems(playlistUid).sortedWith(playlistOrder), itemUid, targetUid)
            ?.let(::writePlaylistPositions)
    }

    fun moveFavorite(itemUid: String, targetUid: String) {
        val aliases = RecordingAliases(dao.active(user, "recording"), local)
        val saved = live("setting", FAVORITE_ORDER_SETTING)
        val favorites = orderedFavorites(dao.active(user, "favorite"), aliases, saved.favoriteOrder())
        val moved = movedItems(favorites, itemUid, targetUid) ?: return
        val fields = buildJsonObject { putJsonArray("order") { moved.forEach { add(it.uid) } } }
        // Moving a favorite must never rewrite a like or compete with its deletion on another device.
        if (saved == null) insert("setting", fields, FAVORITE_ORDER_SETTING)
        else dao.put(saved.change(now, fields))
    }

    private fun movedItems(rows: List<SyncRow>, itemUid: String, targetUid: String): List<SyncRow>? {
        if (itemUid == targetUid) return null
        val from = rows.indexOfFirst { it.uid == itemUid }
        val to = rows.indexOfFirst { it.uid == targetUid }
        if (from < 0 || to < 0) return null
        return rows.toMutableList().apply { add(to, removeAt(from)) }
    }

    private fun playlistItems(uid: String) =
        dao.active(user, "playlist_item").filter { it.text("playlist") == uid }

    private fun writePlaylistPositions(items: List<SyncRow>) {
        // Unique integer positions also preserve order on desktop, whose tie-breaker is local ID.
        items.forEachIndexed { index, row ->
            if (row.number("position") != index.toLong()) {
                dao.put(row.change(now, buildJsonObject { put("position", index) }))
            }
        }
    }

    private companion object {
        val playlistOrder = compareBy<SyncRow> { it.number("position") }.thenBy { it.uid }
    }

    fun favorite(record: String, enabled: Boolean) {
        if (live("recording", record) == null) return
        val aliases = RecordingAliases(dao.active(user, "recording"), local)
        val previous = dao.active(user, "favorite").filter { aliases.target(it) == aliases.id(record) }
        if (!enabled) previous.forEach(::remove)
        else if (previous.isEmpty()) insert("favorite", buildJsonObject {
            put("recording", record)
            put("created_at", now)
        })
    }

    fun rating(record: String, stars: Int) {
        val clamped = stars.coerceIn(0, 5)
        val current = live("recording", record) ?: return
        if (current.number("rating").toInt() == clamped) return
        dao.put(current.change(now, buildJsonObject { put("rating", clamped) }))
    }

    fun deduplicateFavorites() {
        val aliases = RecordingAliases(dao.active(user, "recording"), local)
        val groups = dao.active(user, "favorite").groupBy(aliases::target)
        for ((key, group) in groups) {
            if (key.isNotBlank() && group.size > 1) group.sortedBy { it.uid }.drop(1).forEach(::remove)
        }
    }

    fun theme(mode: ThemeMode) = setting("ui.theme", mode.name.lowercase())

    fun reduceMotion(enabled: Boolean) = setting("ui.reduce_motion", if (enabled) "1" else "0")

    internal fun setting(key: String, value: String) {
        require(isSyncedSetting(key))
        val old = dao.get(user, "setting", key)
        if (old?.text("value") == value) return
        val fields = buildJsonObject { put("value", value) }
        if (old == null) insert("setting", fields, key)
        else dao.put(old.change(now, fields))
    }

    fun saveAlbum(album: Release) {
        require(!album.playlist)
        val uid = "deezer:${album.id.toLong()}"
        val fields = buildJsonObject {
            put("id", album.id.toLong())
            put("title", album.title)
            put("artist", album.artist)
            put("kind", album.kind)
            put("date", album.date)
            put("cover", album.cover.ifBlank { null })
        }
        val old = dao.get(user, "saved_release", uid)
        if (old == null) insert("saved_release", fields, uid) else dao.put(old.change(now, fields))
    }

    fun history(track: Track, started: Long, listened: Long, ended: Boolean) {
        if (!countsAsPlay(track.duration, listened, ended)) return
        val rec = recording(track)
        insert("history", buildJsonObject {
            put("recording", rec.uid)
            put("played_at", started)
            put("listened_ms", listened)
            put("completed", ended || (track.duration > 0 && listened * 10 >= track.duration * 9))
        }, time = started)
    }
}

fun countsAsPlay(duration: Long, listened: Long, ended: Boolean): Boolean {
    if (duration <= 0) return listened >= 30_000
    val threshold = minOf(duration, (duration / 2).coerceIn(10_000, 240_000))
    return listened >= threshold || ended && listened * 2 >= duration
}
