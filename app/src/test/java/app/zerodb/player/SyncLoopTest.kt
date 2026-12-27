package app.zerodb.player

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.*
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class SyncLoopTest {
    /** Exchanges stop at the start until the test finishes them with a result. */
    private class Exchanges(interval: (Boolean, Boolean) -> Duration = { _, _ -> 1.hours }) {
        private val started = Channel<CompletableDeferred<Boolean>>(Channel.UNLIMITED)
        val loop = SyncLoop(interval) { CompletableDeferred<Boolean>().also { started.send(it) }.await() }
        suspend fun next() = withTimeout(5_000) { started.receive() }
        suspend fun none() = assertNull("an exchange nobody asked for", withTimeoutOrNull(100) { started.receive() })
    }

    private fun check(exchanges: Exchanges = Exchanges(), steps: suspend Exchanges.(CoroutineScope) -> Unit) = runBlocking {
        val running = launch { exchanges.loop.run() }
        exchanges.steps(this)
        running.cancel()
    }

    @Test fun openChannelMakesTheSafetyExchangeRare() {
        assertEquals(15.minutes, syncInterval(failed = false, channelOpen = true))
        assertEquals(3.minutes, syncInterval(failed = false, channelOpen = false))
        assertEquals(1.minutes, syncInterval(failed = true, channelOpen = true))
        assertEquals(1.minutes, syncInterval(failed = true, channelOpen = false))
    }

    @Test fun signalsDuringAnExchangeAreFollowedByExactlyOneMore() = check {
        val first = next()
        repeat(3) { loop.request() }
        none()
        first.complete(true)
        next().complete(true)
        none()
        loop.request()
        next()
    }

    @Test fun signalWaitsOutThePauseAfterAFailureButTheUserDoesNot() = check {
        next().complete(false)
        loop.request()
        none()
        loop.request(now = true)
        next().complete(true)
        none()
    }

    @Test fun signalReceivedDuringAFailingExchangeIsNotLost() = check(Exchanges { failed, _ ->
        if (failed) 200.milliseconds else 1.hours
    }) {
        val first = next()
        loop.request()
        first.complete(false)
        none()
        next().complete(true)
        none()
    }

    @Test fun closedChannelShortensTheWaitAlreadyStarted() = check(Exchanges { _, open ->
        if (open) 1.hours else 50.milliseconds
    }) {
        loop.channelOpen = true
        next().complete(true)
        none()
        loop.channelOpen = false
        next()
    }

    @Test fun callerWaitsForAnExchangeStartedAfterTheCall() = check { scope ->
        val first = next()
        val result = scope.async { loop.exchangeNow() }
        yield()
        first.complete(true)
        val second = next()
        assertFalse(result.isCompleted)
        second.complete(false)
        assertFalse(result.await())
    }

    @Test fun callerIsReleasedWhenTheLoopStops() = runBlocking {
        val exchanges = Exchanges()
        val running = launch { exchanges.loop.run() }
        exchanges.next()
        val result = async { exchanges.loop.exchangeNow() }
        yield()
        running.cancel()
        assertFalse(withTimeout(5_000) { result.await() })
    }
}
