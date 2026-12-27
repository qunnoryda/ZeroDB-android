package app.zerodb.player

import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class PlaybackConnectionTest {
    @Test fun retriesRejectedConnectionAndReplacesDisconnectedController() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val id = UUID.randomUUID().toString()
        val rejected = CountDownLatch(1)
        val states = LinkedBlockingQueue<String>()
        val sessions = mutableMapOf<MediaSession, ExoPlayer>()
        lateinit var activeToken: SessionToken
        lateinit var job: Job

        fun newSession(label: String, reject: Boolean = false): MediaSession {
            val player = ExoPlayer.Builder(context).build()
            player.setMediaItem(MediaItem.Builder().setMediaId(label).setUri("asset:///test.wav").build())
            val builder = MediaSession.Builder(context, player).setId("$id-$label")
            if (reject) builder.setCallback(object : MediaSession.Callback {
                override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo):
                    MediaSession.ConnectionResult {
                    rejected.countDown()
                    return MediaSession.ConnectionResult.reject()
                }
            })
            return builder.build().also { sessions[it] = player }
        }

        lateinit var first: MediaSession
        instrumentation.runOnMainSync {
            activeToken = newSession("rejected", reject = true).token
            job = CoroutineScope(Dispatchers.Main.immediate).launch {
                maintainPlaybackConnection(context, { activeToken }) {
                    states.add(it?.let { playback -> playback.current?.mediaId ?: "empty session" } ?: "disconnected")
                }
            }
        }
        try {
            assertTrue(rejected.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                first = newSession("first")
                activeToken = first.token
            }
            assertEquals("first", states.poll(5, TimeUnit.SECONDS))

            instrumentation.runOnMainSync {
                activeToken = newSession("second").token
                first.release()
                sessions.remove(first)?.release()
            }
            assertEquals("disconnected", states.poll(5, TimeUnit.SECONDS))
            assertEquals("second", states.poll(5, TimeUnit.SECONDS))
        } finally {
            runBlocking { withTimeout(5_000) { job.cancelAndJoin() } }
            instrumentation.runOnMainSync {
                sessions.forEach { (session, player) ->
                    session.release()
                    player.release()
                }
            }
        }
    }
}
