package app.zerodb.player

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.IOException

internal suspend fun collectArchiveTracks(
    ids: List<String>,
    limit: Int,
    publish: (List<Track>) -> Unit,
    load: suspend (String) -> List<Track>,
): List<Track> = coroutineScope {
    val pending = ArrayDeque<Deferred<Result<List<Track>>>>()
    val remaining = ids.iterator()
    fun enqueue() {
        val id = remaining.next()
        pending.addLast(async {
            try {
                Result.success(load(id))
            } catch (failure: IOException) {
                Result.failure(failure)
            }
        })
    }

    repeat(minOf(3, ids.size)) { enqueue() }
    val tracks = linkedMapOf<String, Track>()
    var failed = 0
    try {
        while (pending.isNotEmpty()) {
            val item = pending.removeFirst().await()
            val before = tracks.size
            for (track in item.getOrDefault(emptyList())) {
                tracks.putIfAbsent(track.externalId, track)
                if (tracks.size == limit) break
            }
            if (tracks.size != before) publish(tracks.values.toList())
            if (tracks.size == limit) break
            item.exceptionOrNull()?.let { if (++failed == ids.size) throw it }
            if (remaining.hasNext() && pending.firstOrNull()?.isCompleted != true) enqueue()
        }
        tracks.values.toList()
    } finally {
        pending.forEach { it.cancel() }
    }
}
