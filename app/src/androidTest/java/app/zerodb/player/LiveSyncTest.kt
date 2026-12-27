package app.zerodb.player

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The whole exchange with a database in memory and a server made here. */
@RunWith(AndroidJUnit4::class)
class LiveSyncTest {
    private class Memory(var data: String? = null) : Secrets {
        override fun read() = data
        override fun write(value: String) { data = value }
        override fun clear() { data = null }
    }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val db = Room.inMemoryDatabaseBuilder(instrumentation.targetContext, CollectionDatabase::class.java).build()
    private val pulls = LinkedBlockingQueue<Long>()
    private val pushes = LinkedBlockingQueue<Long>()
    private val announced = LinkedBlockingQueue<String>()
    @Volatile private var accepted = "1"
    private val api = Supabase(OkHttpClient.Builder().addInterceptor { chain ->
        val path = chain.request().url.encodedPath
        val body = when {
            path == "/auth/v1/token" ->
                """{"access_token":"t","refresh_token":"r","expires_in":3600,"user":{"id":"u","email":"e"}}"""
            path.endsWith("/push_rows") -> accepted.also { pushes.add(System.nanoTime()) }
            else -> "[]".also { pulls.add(System.nanoTime()) }
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("test")
            .body(body.toResponseBody()).build()
    }.build())
    private val sync = CollectionSync(db, AccountRepository(api, Memory("r"), Memory()), api, announced::add)

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun LinkedBlockingQueue<Long>.next() = checkNotNull(poll(6, TimeUnit.SECONDS)) { "no request" }
    private fun quiet() { while (pulls.poll(500, TimeUnit.MILLISECONDS) != null) Unit }

    @After fun close() {
        main { sync.attach(null) }
        db.close()
    }

    @Test fun editsInARowGoTogetherInTwoSecondsAndAreAnnounced() {
        main { sync.attach("u") }
        quiet()
        val edited = System.nanoTime()
        main { sync.edit { playlist("One") } }
        main { sync.edit { theme(ThemeMode.Dark) } }
        val millis = (pushes.next() - edited) / 1_000_000
        assertTrue("$millis ms", millis in 1_900..3_500)
        assertEquals("u", announced.poll(2, TimeUnit.SECONDS))
        assertNull("one batch", pushes.poll(3, TimeUnit.SECONDS))
    }

    @Test fun nothingAcceptedIsNotAnnounced() {
        accepted = "0"
        main { sync.attach("u") }
        quiet()
        main { sync.edit { playlist("One") } }
        pushes.next()
        assertNull(announced.poll(1, TimeUnit.SECONDS))
    }

    @Test fun goingToTheBackgroundSendsAtOnce() {
        main { sync.attach("u") }
        quiet()
        var guards = 0
        main { sync.sendBeforeSleep { guards++ } }
        assertNull("nothing to send", pulls.poll(500, TimeUnit.MILLISECONDS))
        val edited = System.nanoTime()
        main {
            sync.edit { playlist("One") }
            sync.sendBeforeSleep { guards++ }
        }
        val millis = (pushes.next() - edited) / 1_000_000
        assertTrue("$millis ms", millis < 1_500)
        main { assertEquals(1, guards) }
    }

    @Test fun signalAndOpenedChannelFetch() {
        main { sync.attach("u") }
        quiet()
        main { sync.request() }
        pulls.next()
        quiet()
        main { sync.setChannelOpen(true) }
        pulls.next()
        assertTrue(pushes.isEmpty())
    }
}
