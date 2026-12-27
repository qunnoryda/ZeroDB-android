package app.zerodb.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/** The longest wait for the next exchange when nothing asks for one. The open device channel tells about changes itself. */
internal fun syncInterval(failed: Boolean, channelOpen: Boolean): Duration = when {
    failed -> 1.minutes
    channelOpen -> 15.minutes
    else -> 3.minutes
}

/**
 * Decides when [exchange] runs: one at a time, and a request made during one is followed by another.
 * [exchange] returns false when it has failed. Everything here is used from one thread.
 */
internal class SyncLoop(
    private val interval: (failed: Boolean, channelOpen: Boolean) -> Duration = ::syncInterval,
    private val exchange: suspend () -> Boolean,
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var asked = false
    private var urgent = false
    private var waiting = mutableListOf<CompletableDeferred<Boolean>>()

    var channelOpen = false
        set(value) {
            field = value
            wake.trySend(Unit)
        }

    /** Waits out the pause after a failure, unless it is [now]. */
    fun request(now: Boolean = false) {
        asked = true
        if (now) urgent = true
        wake.trySend(Unit)
    }

    /** The result of an exchange started after this call. */
    suspend fun exchangeNow(): Boolean {
        val result = CompletableDeferred<Boolean>()
        waiting += result
        request(now = true)
        return result.await()
    }

    suspend fun run() {
        try {
            while (true) {
                asked = false
                urgent = false
                val served = waiting
                waiting = mutableListOf()
                val done = try {
                    exchange().also { ok -> served.forEach { it.complete(ok) } }
                } finally {
                    served.forEach { it.complete(false) }
                }
                val ended = TimeSource.Monotonic.markNow()
                while (!urgent && !(asked && done)) {
                    val left = interval(!done, channelOpen) - ended.elapsedNow()
                    if (!left.isPositive()) break
                    withTimeoutOrNull(left) { wake.receive() }
                }
            }
        } finally {
            waiting.forEach { it.complete(false) }
        }
    }
}
