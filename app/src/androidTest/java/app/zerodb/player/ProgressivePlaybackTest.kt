package app.zerodb.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.C
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.offline.ProgressiveDownloader
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ProgressivePlaybackTest {
    @Test fun resumesAShortHttpResponseFromTheFirstMissingByte() {
        val audio = ByteArray(128) { it.toByte() }
        val bytes = ByteArrayDataSource(audio)
        val requests = mutableListOf<DataSpec>()
        val upstream = object : DataSource by bytes {
            override fun open(dataSpec: DataSpec): Long {
                requests.add(dataSpec)
                bytes.open(dataSpec)
                return if (requests.size == 1) 48 else dataSpec.length
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                // The first HTTP response reports a shorter body than the rendition's full length.
                return when (requests.size) {
                    1 -> if (offset >= 48) C.RESULT_END_OF_INPUT else bytes.read(buffer, offset, minOf(length, 48 - offset))
                    else -> bytes.read(buffer, offset, length)
                }
            }
        }
        val source = ProgressiveHttpSource(upstream)
        val uri = Uri.parse("https://cdn.googlevideo.com/videoplayback?clen=${audio.size}")
        val spec = DataSpec.Builder().setUri(uri).setKey("track:format:rendition").build()
        try {
            check(source.open(spec) == audio.size.toLong())
            val result = ByteArray(audio.size)
            var read = 0
            while (read < result.size) {
                val count = source.read(result, read, result.size - read)
                check(count > 0)
                read += count
            }
            check(source.read(result, 0, 1) == C.RESULT_END_OF_INPUT)
            check(result.contentEquals(audio))
            val resume = requests.drop(1).single()
            check(resume.position == 48L && resume.length == 80L && resume.uri == uri)
        } finally {
            source.close()
        }
    }

    @Test fun readsBoundedRangesAndRefreshesARejectedLinkWithoutSkippingBytes() {
        val chunk = 512 * 1024
        val audio = ByteArray(2 * chunk + 17) { (it % 239).toByte() }
        val bytes = ByteArrayDataSource(audio)
        val requests = mutableListOf<DataSpec>()
        val uri = Uri.parse("https://cdn.googlevideo.com/videoplayback?clen=${audio.size}")
        val fresh = uri.buildUpon().appendQueryParameter("sig", "new").build()
        val source = ProgressiveHttpSource(object : DataSource by bytes {
            override fun open(dataSpec: DataSpec): Long {
                check(dataSpec.length in 1L..chunk.toLong())
                requests.add(dataSpec)
                if (requests.size == 2) throw InvalidResponseCodeException(
                    403, "Forbidden", null, emptyMap(), dataSpec, byteArrayOf(),
                )
                return bytes.open(dataSpec)
            }
        }) { spec, rejected ->
            if (rejected || requests.size >= 2) spec.withUri(fresh) else spec
        }
        val spec = DataSpec.Builder().setUri(uri).setKey("track:format:rendition").build()
        try {
            check(source.open(spec) == audio.size.toLong())
            val result = ByteArray(audio.size)
            var read = 0
            while (read < result.size) {
                val count = source.read(result, read, result.size - read)
                check(count > 0)
                read += count
            }
            check(source.read(result, 0, 1) == C.RESULT_END_OF_INPUT)
            check(result.contentEquals(audio))
            check(requests.map { it.position to it.length } == listOf(
                0L to chunk.toLong(), chunk.toLong() to chunk.toLong(), chunk.toLong() to chunk.toLong(), 2L * chunk to 17L,
            ))
            check(requests.map { it.uri } == listOf(uri, uri, fresh, fresh))
        } finally {
            source.close()
        }
    }

    @Test fun playsCommittedAudioBeforeDownloadFinishes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val folder = File(context.cacheDir, "progressive-${UUID.randomUUID()}")
        val database = StandaloneDatabaseProvider(context)
        val cache = SimpleCache(folder, NoOpCacheEvictor(), database)
        val audio = wav()
        val downloadWaiting = CountDownLatch(1)
        val allowRest = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val uri = Uri.parse("https://example.test/recording.wav")
        val item = MediaItem.fromUri(uri)
        val prefix = DOWNLOAD_FRAGMENT_BYTES
        var player: ExoPlayer? = null

        fun source(downloading: Boolean): DataSource {
            val bytes = ByteArrayDataSource(audio)
            return object : DataSource by bytes {
                private var position = 0L
                private val stopAt = prefix + 16_384

                override fun open(dataSpec: DataSpec): Long {
                    position = dataSpec.position
                    check(downloading || position >= prefix) { "Playback fetched the cached prefix again" }
                    return bytes.open(dataSpec)
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val count = if (position < stopAt) {
                        minOf(length.toLong(), stopAt - position).toInt()
                    } else {
                        if (downloading) downloadWaiting.countDown()
                        check(allowRest.await(15, TimeUnit.SECONDS)) { "The rest of the track was never released" }
                        length
                    }
                    val read = bytes.read(buffer, offset, count)
                    if (read > 0) position += read
                    return read
                }
            }
        }

        val downloadFactory = CacheDataSource.Factory().setCache(cache)
            .setCacheWriteDataSinkFactory(downloadCacheSink(cache))
            .setUpstreamDataSourceFactory { source(downloading = true) }
        val playbackFactory = CacheDataSource.Factory().setCache(cache)
            .setUpstreamDataSourceFactory { source(downloading = false) }
        val downloader = ProgressiveDownloader(item, downloadFactory)
        val download = executor.submit { downloader.download(null) }

        try {
            check(downloadWaiting.await(5, TimeUnit.SECONDS)) { "Download did not reach the simulated stall" }
            check(cache.isCached(uri.toString(), 0, prefix)) { "The beginning was not readable during download" }
            check(!cache.isCached(uri.toString(), 0, audio.size.toLong()))
            val playbackStarted = CountDownLatch(1)
            var failure: PlaybackException? = null
            instrumentation.runOnMainSync {
                player = ExoPlayer.Builder(context)
                    .setLoadControl(streamingBuffer())
                    .setMediaSourceFactory(DefaultMediaSourceFactory(playbackFactory))
                    .build().apply {
                        volume = 0f
                        addListener(object : Player.Listener {
                            override fun onIsPlayingChanged(isPlaying: Boolean) {
                                if (isPlaying) playbackStarted.countDown()
                            }

                            override fun onPlayerError(error: PlaybackException) {
                                failure = error
                                playbackStarted.countDown()
                            }
                        })
                        setMediaItem(item)
                        prepare()
                        play()
                    }
            }
            check(playbackStarted.await(5, TimeUnit.SECONDS)) { "Playback waited for the rest of the download" }
            check(failure == null) { failure.toString() }
            check(!download.isDone) { "Download finished before playback started" }
            allowRest.countDown()
            download.get(5, TimeUnit.SECONDS)
            check(cache.isCached(uri.toString(), 0, audio.size.toLong()))
        } finally {
            allowRest.countDown()
            instrumentation.runOnMainSync { player?.release() }
            downloader.cancel()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            cache.release()
            SimpleCache.delete(folder, database)
            database.close()
        }
    }

    private fun wav(): ByteArray {
        val sampleRate = 16_000
        val bytesPerSecond = sampleRate * 2
        val dataSize = bytesPerSecond * 30
        return ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".encodeToByteArray()).putInt(dataSize + 36)
            .put("WAVEfmt ".encodeToByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(sampleRate).putInt(bytesPerSecond)
            .putShort(2).putShort(16).put("data".encodeToByteArray()).putInt(dataSize)
            .array()
    }
}
