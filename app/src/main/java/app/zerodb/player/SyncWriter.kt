package app.zerodb.player

import kotlinx.serialization.json.*

private val supported = setOf("recording", "playlist", "playlist_item", "history", "favorite",
    "setting", "saved_release")
private val extensionKinds = setOf("setting", "saved_release")

fun SyncRow.wire() = buildJsonObject {
    require(kind in supported && uid.length in 1..64)
    require(kind != "setting" || isSyncedSetting(uid))
    put("kind", kind)
    put("uid", uid)
    put("updated_at", updated)
    put("deleted", deleted)
    put("data", JsonObject(data - setOf("path", "abs_path", "rel_path", "local_path", "content_uri")))
}

fun nextMark(previous: Long, sent: Long, started: Long) = maxOf(previous, minOf(sent, started))

/** [onAccepted] is called when the server has taken at least one row: the other devices have something to fetch. */
class SyncWriter(private val db: CollectionDatabase, private val api: Supabase, private val onAccepted: () -> Unit = {}) {
    private val dao = db.rows()

    // Persistent dirty flags also cover late history entries, equal timestamps and edits during a push.
    fun push(session: Session, active: () -> Boolean = { true }): Boolean {
        val owner = session.userId
        val started = System.currentTimeMillis()
        val dirty = dao.pending(owner)
        val links = dirty.filterNot { it.deleted }.map { it.text("recording") }.filter { it.isNotBlank() }.toSet()
        val recordings = dao.rowsById(owner, "recording", links)
        val records = links.mapNotNull(recordings::get)
        val rows = (dirty + records).distinctBy { it.kind to it.uid }.sortedBy {
            when (it.kind) { "recording" -> 0; "playlist" -> 1; else -> 2 }
        }
        var outdated = false
        for (batch in rows.chunked(500)) {
            if (!active()) return false
            var send = if (outdated) batch.filterNot { it.kind in extensionKinds } else batch
            try {
                post(session, send)
            } catch (e: HttpFailure) {
                if (e.code != "old_schema" || send.none { it.kind in extensionKinds }) throw e
                outdated = true
                send = send.filterNot { it.kind in extensionKinds }
                post(session, send)
            }
            db.runInTransaction {
                val sent = send.filter { it.pending }
                for ((kind, group) in sent.groupBy { it.kind }) {
                    val stored = dao.rowsById(owner, kind, group.map { it.uid })
                    val acknowledged = group.mapNotNull { row ->
                        row.takeIf { stored[it.uid] == it }?.copy(pending = false)
                    }
                    if (acknowledged.isNotEmpty()) dao.putBatch(acknowledged)
                }
                for ((kind, group) in sent.groupBy { if (it.deleted && it.kind != "saved_release")
                    "tombstone" else it.kind }) {
                    val mark = nextMark(dao.point(owner, kind) ?: 0, group.maxOf { it.updated }, started)
                    dao.put(SyncPoint(owner, kind, mark))
                }
            }
        }
        return outdated
    }

    private fun post(session: Session, rows: List<SyncRow>) {
        if (rows.isEmpty()) return
        val body = buildJsonObject { put("rows", JsonArray(rows.map { it.wire() })) }
        val result = api.request("rest/v1/rpc/push_rows", session.access, body)
        val accepted = result.decodeToString().trim().toInt()
        require(accepted in 0..rows.size)
        if (accepted > 0) onAccepted()
    }
}
