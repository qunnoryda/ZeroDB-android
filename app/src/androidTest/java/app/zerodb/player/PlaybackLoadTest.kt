package app.zerodb.player

import android.net.Uri
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackLoadTest {
    @Test fun selectedTrackOpensWhilePreloadIsWaitingForItsLink() {
        val preloadStarted = CountDownLatch(1)
        val releasePreload = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        val upstream = DataSource.Factory { ByteArrayDataSource(byteArrayOf(42)) }
            .withStreamResolver {
                object : ResolvingDataSource.Resolver {
                    @Synchronized override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
                        if (dataSpec.uri.lastPathSegment == "preload") {
                            preloadStarted.countDown()
                            check(releasePreload.await(10, TimeUnit.SECONDS))
                        }
                        return dataSpec
                    }
                }
            }

        fun read(path: String): Int {
            val source = upstream.createDataSource()
            try {
                source.open(DataSpec(Uri.parse("https://example.test/$path")))
                val data = ByteArray(1)
                check(source.read(data, 0, data.size) == 1)
                return data.single().toInt()
            } finally {
                source.close()
            }
        }

        try {
            val preload = workers.submit<Int> { read("preload") }
            check(preloadStarted.await(5, TimeUnit.SECONDS))
            val selected = workers.submit<Int> { read("selected") }
            check(selected.get(5, TimeUnit.SECONDS) == 42)
            check(!preload.isDone)
            releasePreload.countDown()
            check(preload.get(5, TimeUnit.SECONDS) == 42)
        } finally {
            releasePreload.countDown()
            workers.shutdownNow()
            workers.awaitTermination(5, TimeUnit.SECONDS)
        }
    }
}
