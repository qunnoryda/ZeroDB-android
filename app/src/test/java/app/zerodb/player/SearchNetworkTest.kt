package app.zerodb.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

class SearchNetworkTest {
    @Test
    fun cancellingSearchCancelsCallWhileReadingBody() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("{}".toResponseBody()).build()
        }.build()
        val call = client.newCall(Request.Builder().url("https://example.test/search").build())

        withTimeout(5_000) {
            val search = launch {
                runNetworkSearch { network ->
                    call.readResponse(network) {
                        reading.complete(Unit)
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                        // Simulate a body read that only stops when the HTTP call is cancelled.
                        while (!call.isCanceled() && System.nanoTime() < deadline) {
                            Thread.interrupted()
                            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5))
                        }
                        assertTrue("The in-flight HTTP call was still open", call.isCanceled())
                        throw IOException("Cancelled")
                    }
                }
            }
            reading.await()
            search.cancelAndJoin()
            assertTrue(call.isCanceled())
        }
    }
}
