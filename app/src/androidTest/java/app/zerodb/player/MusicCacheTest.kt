package app.zerodb.player

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.hls.offline.HlsDownloader
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MusicCacheTest {
    @Test fun manualRetryAttemptsOnlyTheRequestedPlaylist() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ZeroApplication
        val storage = app.storage
        val id = UUID.randomUUID().toString()
        val requested = "test/$id-requested"
        val other = "test/$id-other"
        val streamingOnly = networkTrack(JAMENDO, id, "Streaming only", "Test", 2_000).uri
        val invalid = "https://audio.example/$id"

        fun waitForFailure(vararg lists: String) {
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (SystemClock.elapsedRealtime() < deadline) {
                if (lists.all { it in storage.failedLists } && storage.working == null) return
                Thread.sleep(25)
            }
            error("Expected failures for: ${lists.toList()}")
        }

        try {
            storage.select(requested, true)
            storage.updateLists(mapOf(requested to listOf(streamingOnly)))
            waitForFailure(requested)
            val requestedFailure = checkNotNull(storage.lastFailure)

            storage.select(other, true)
            storage.updateLists(linkedMapOf(requested to listOf(streamingOnly), other to listOf(invalid)))
            waitForFailure(requested, other)
            check(storage.lastFailure != requestedFailure)
            check(storage.failedTrackKeys(requested) == setOf(audioKey(streamingOnly)))
            check(storage.failedTrackKeys(other) == setOf(audioKey(invalid)))

            storage.lastFailure = null
            storage.retry(requested)
            waitForFailure(requested, other)
            // Let the worker complete any incorrectly scheduled additional attempts.
            Thread.sleep(200)
            check(storage.lastFailure == requestedFailure) { "Unexpected attempt: ${storage.lastFailure}" }
        } finally {
            storage.select(requested, false)
            storage.select(other, false)
            storage.updateLists(emptyMap())
        }
    }

    @Test fun hlsRetryRefreshesManifestAndReusesDownloadedSegment() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(app.cacheDir, "test-${java.util.UUID.randomUUID()}")
        val database = StandaloneDatabaseProvider(app)
        val policy = MusicEvictor(MIB, emptySet())
        val cache = SimpleCache(folder, policy, database)
        val pending = mutableSetOf<String>()
        val track = networkTrack(SOUND, "https://soundcloud.com/test/retry", "Retry", "Test", 2_000)
        val root = audioKey(track.uri)
        val firstSegment = "https://audio.example/first.aac"
        val expiredSegment = "https://audio.example/second.aac?signature=expired"
        val freshSegment = "https://audio.example/second.aac?signature=fresh"
        val requests = mutableListOf<String>()
        var manifestSegment = expiredSegment
        var available = false
        val upstream = DataSource.Factory {
            object : DataSource {
                private var data: ByteArrayDataSource? = null

                override fun open(dataSpec: DataSpec): Long {
                    val uri = dataSpec.uri.toString()
                    requests += uri
                    val bytes = when (uri) {
                        track.uri -> """
                            #EXTM3U
                            #EXT-X-VERSION:3
                            #EXT-X-TARGETDURATION:1
                            #EXTINF:1,
                            $firstSegment
                            #EXTINF:1,
                            $manifestSegment
                            #EXT-X-ENDLIST
                        """.trimIndent().encodeToByteArray()
                        firstSegment, freshSegment -> ByteArray(64)
                        expiredSegment -> throw IOException("Expired segment")
                        else -> error("Unexpected URI: $uri")
                    }
                    val source = ByteArrayDataSource(bytes)
                    data = source
                    return source.open(dataSpec)
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    checkNotNull(data).read(buffer, offset, length)

                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = data?.uri
                override fun close() {
                    data?.close()
                    data = null
                }
            }
        }
        val downloadSource = CacheDataSource.Factory()
            .setCache(cache)
            .setCacheKeyFactory(musicCacheKeys(cache, policy, pending, record = true) { !available })
            .setUpstreamDataSourceFactory(upstream)
        fun download() {
            HlsDownloader.Factory(downloadSource).setExecutor { it.run() }
                .create(MediaItem.fromUri(track.uri)).download(null)
        }
        try {
            val failure = runCatching { download() }.exceptionOrNull()
            check(failure is IOException && failure.message == "Expired segment") { "${failure?.stackTraceToString()}" }
            check(cache.getCachedSpans(root).isNotEmpty())
            check(cache.isCached(audioKey(firstSegment), 0, 64))
            synchronized(cache) {
                pending.forEach { policy.unpin(cache, it) }
                pending.clear()
            }

            manifestSegment = freshSegment
            download()
            check(requests == listOf(track.uri, firstSegment, expiredSegment, track.uri, freshSegment)) { "$requests" }
            check(cache.isCached(audioKey(freshSegment), 0, 64))

            available = true
            pending.clear()
            val offlineSource = CacheDataSource.Factory()
                .setCache(cache)
                .setCacheKeyFactory(musicCacheKeys(cache, policy, pending, record = false) { !available })
                .createDataSource()
            try {
                check(offlineSource.open(DataSpec(Uri.parse(track.uri))) > 0)
            } finally {
                offlineSource.close()
            }
        } finally {
            cache.release()
            SimpleCache.delete(folder, database)
            database.close()
        }
    }

    @Test fun playedRenditionStartsFromTheCache() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(app.cacheDir, "test-${UUID.randomUUID()}")
        val database = StandaloneDatabaseProvider(app)
        val cache = SimpleCache(folder, MusicEvictor(MIB * 16, emptySet()), database)
        fun write(key: String, bytes: Int, length: Long) {
            val hole = cache.startReadWrite(key, 0, bytes.toLong())
            try {
                val file = cache.startFile(key, 0, bytes.toLong())
                file.writeBytes(ByteArray(bytes))
                cache.commitFile(file, bytes.toLong())
            } finally { cache.releaseHoleSpan(hole) }
            cache.applyContentMetadataMutations(key, ContentMetadataMutations().also {
                ContentMetadataMutations.setContentLength(it, length)
            })
        }
        val root = audioKey("https://audio.example/track")
        val part = renditionCacheKey(root, "part")
        val whole = renditionCacheKey(root, "whole")
        try {
            check(cache.playedRendition(root, 0) == null)
            write(part, 1_000, MIB)
            check(cache.playedRendition(root, 0) == null) { "Too little to last until the link is found" }
            write(renditionCacheKey(audioKey("another"), "whole"), 1_000, 1_000)
            check(cache.playedRendition(root, 0) == null) { "Another track" }
            val start = renditionCacheKey(root, "start")
            write(start, 512 * 1024, MIB)
            check(cache.playedRendition(root, 0) == start)
            check(cache.playedRendition(root, 400 * 1024L) == null) { "The part ends soon after the position" }
            write(whole, 300 * 1024, 300 * 1024L)
            check(cache.playedRendition(root, 0) == whole) { "A complete one goes first" }
            check(cache.playedRendition(root, 299 * 1024L) == whole)
        } finally {
            cache.release()
            SimpleCache.delete(folder, database)
            database.close()
        }
    }

    @Test fun recentAndPinnedSurviveEvictionAndRestart() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(app.cacheDir, "test-${java.util.UUID.randomUUID()}")
        val database = StandaloneDatabaseProvider(app)
        val policy = MusicEvictor(20, setOf("saved"))
        var cache = SimpleCache(folder, policy, database)
        fun write(key: String) {
            val hole = cache.startReadWrite(key, 0, 10)
            try {
                val file = cache.startFile(key, 0, 10)
                file.writeBytes(ByteArray(10))
                cache.commitFile(file, 10)
            } finally { cache.releaseHoleSpan(hole) }
        }
        try {
            write("saved")
            write("a")
            write("b")
            Thread.sleep(25)
            cache.startReadWrite("a", 0, 10)
            Thread.sleep(25)
            write("c")
            check(cache.keys == setOf("saved", "a", "c"))
            synchronized(cache) { policy.trim(cache, 0) }
            check(cache.cacheSpace == 10L)
            cache.release()
            val next = MusicEvictor(0, setOf("saved"))
            cache = SimpleCache(folder, next, database)
            check(cache.isCached("saved", 0, 10))
            synchronized(cache) { next.discard(cache, "saved") }
            check(cache.cacheSpace == 0L)
        } finally {
            cache.release()
            SimpleCache.delete(folder, database)
            database.close()
        }
    }
}
