package app.zerodb.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import okhttp3.Call
import okhttp3.Response

internal class SearchNetwork {
    private var cancelled = false
    private var activeCall: Call? = null

    fun <T> read(call: Call, readBody: (Response) -> T): T {
        synchronized(this) {
            if (cancelled) throw CancellationException()
            check(activeCall == null)
            activeCall = call
        }
        try {
            return call.execute().use(readBody)
        } finally {
            synchronized(this) { activeCall = null }
        }
    }

    fun cancel() {
        val call = synchronized(this) {
            cancelled = true
            activeCall
        }
        call?.cancel()
    }

    @Synchronized fun ensureActive() {
        if (cancelled) throw CancellationException()
    }
}

internal fun <T> Call.readResponse(network: SearchNetwork?, readBody: (Response) -> T): T =
    if (network == null) execute().use(readBody) else network.read(this, readBody)

internal suspend fun <T> runNetworkSearch(search: (SearchNetwork) -> T): T = coroutineScope {
    val network = SearchNetwork()
    val cancelCalls = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            network.cancel()
        }
    }
    try {
        runInterruptible(Dispatchers.IO) { search(network) }
    } catch (e: Exception) {
        // OkHttp can report cancellation as an IOException from the blocked read.
        coroutineContext.ensureActive()
        throw e
    } finally {
        cancelCalls.cancel()
    }
}
