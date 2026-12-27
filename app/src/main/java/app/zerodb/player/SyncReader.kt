package app.zerodb.player

private const val SELECT = "rest/v1/sync_rows?select=kind,uid,data,deleted,updated_at,server_seq&"
private val safeId = Regex("[A-Za-z0-9_-]{1,64}")

class SyncReader(private val db: CollectionDatabase, private val api: Supabase) {
    private val dao = db.rows()

    fun pull(session: Session) {
        val owner = session.userId
        var cursor = dao.point(owner, "cursor") ?: 0L
        while (true) {
            val bytes = api.request(SELECT + "server_seq=gt.$cursor&order=server_seq.asc&limit=1000", session.access)
            val page = parsePage(owner, bytes, cursor)
            if (page.cursor == cursor) break
            db.runInTransaction {
                merge(owner, page.rows)
                dao.put(SyncPoint(owner, "cursor", page.cursor))
            }
            cursor = page.cursor
            if (page.count < 1000) break
        }
        fetchMissing(session)
    }

    private fun merge(owner: String, rows: List<SyncRow>) {
        for ((kind, group) in rows.groupBy { it.kind }) {
            val stored = dao.rowsById(owner, kind, group.mapTo(linkedSetOf()) { it.uid })
            val winners = linkedMapOf<String, SyncRow>()
            for (incoming in group) {
                if (incoming.wins(winners[incoming.uid] ?: stored[incoming.uid])) {
                    winners[incoming.uid] = incoming
                }
            }
            if (winners.isNotEmpty()) dao.putBatch(winners.values.toList())
        }
    }

    private fun fetchMissing(session: Session) {
        val owner = session.userId
        val links = listOf("playlist_item", "favorite", "history").flatMap { dao.active(owner, it) }
        for (kind in listOf("recording", "playlist")) {
            val needed = links.map { it.text(kind) }.filter { safeId.matches(it) }.toSet()
            val missing = needed - dao.known(owner, kind)
            for (chunk in missing.chunked(100)) {
                val query = "kind=eq.$kind&uid=in.(${chunk.joinToString(",")})"
                val page = parsePage(owner, api.request(SELECT + query, session.access))
                db.runInTransaction { merge(owner, page.rows) }
            }
        }
    }
}
