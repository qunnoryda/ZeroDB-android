package app.zerodb.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class SearchTrackUpdatesTest {
    private val first = networkTrack(YOUTUBE, "abcdefghijk", "First", "Band", 0)
    private val second = networkTrack(YOUTUBE, "abcdefghijl", "Second", "Band", 0)

    @Test
    fun deliversFirstRowsWhileSourceIsStillWorking() = runBlocking {
        withTimeout(5_000) {
            val release = CompletableDeferred<Unit>()
            val updates = mutableListOf<List<Track>>()
            val collection = launch {
                searchTrackUpdates { publish ->
                    publish(listOf(first))
                    release.await()
                    listOf(first, second, first)
                }.collect {
                    updates += it
                    release.complete(Unit)
                }
            }
            collection.join()
            assertEquals(listOf(listOf(first), listOf(first, second)), updates)
        }
    }

    @Test
    fun keepsPartialRowsOnFailure() = runBlocking {
        withTimeout(5_000) {
            val updates = mutableListOf<List<Track>>()
            val failure = IOException("Interrupted response")
            var received: Throwable? = null
            searchTrackUpdates { publish ->
                publish(listOf(first))
                throw failure
            }.catch { received = it }.collect { updates += it }

            assertEquals(listOf(listOf(first)), updates)
            assertEquals(IOException::class.java, received?.javaClass)
            assertEquals(failure.message, received?.message)
        }
    }

    @Test
    fun cancellationInterruptsTheOldSearch() = runBlocking {
        withTimeout(5_000) {
            val visible = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val collection = launch {
                searchTrackUpdates { publish ->
                    try {
                        publish(listOf(first))
                        kotlinx.coroutines.awaitCancellation()
                    } finally {
                        stopped.complete(Unit)
                    }
                }.collect { visible.complete(Unit) }
            }
            visible.await()
            collection.cancelAndJoin()
            stopped.await()
        }
    }
}
