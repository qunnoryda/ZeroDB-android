package app.zerodb.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ArchiveSearchTest {
    @Test fun metadataLoadsInParallelButResultsKeepSearchRank() = runBlocking {
        withTimeout(5_000) {
            val first = networkTrack(ARCHIVE, "first/song.mp3", "First", "", 0)
            val second = networkTrack(ARCHIVE, "second/song.mp3", "Second", "", 0)
            val started = Channel<String>(Channel.UNLIMITED)
            val updates = mutableListOf<List<Track>>()
            val releaseFirst = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val result = async {
                collectArchiveTracks(listOf("first", "second", "third"), 2, { updates += it }) { id ->
                    started.send(id)
                    when (id) {
                        "first" -> {
                            releaseFirst.await()
                            listOf(first)
                        }
                        "second" -> listOf(first, second)
                        "third" -> try {
                            awaitCancellation()
                        } finally {
                            stopped.complete(Unit)
                        }
                        else -> error("Unexpected item")
                    }
                }
            }
            assertEquals(setOf("first", "second", "third"), List(3) { started.receive() }.toSet())
            assertTrue(updates.isEmpty())
            releaseFirst.complete(Unit)
            assertEquals(listOf(first, second), result.await())
            assertEquals(listOf(listOf(first), listOf(first, second)), updates)
            stopped.await()
        }
    }

    @Test fun allFailedRequestsReportTheLastFailureInSearchOrder() = runBlocking {
        val failure = runCatching {
            collectArchiveTracks(listOf("first", "second"), 2, {}) { throw IOException(it) }
        }.exceptionOrNull()
        assertEquals("second", failure?.message)
    }
}
