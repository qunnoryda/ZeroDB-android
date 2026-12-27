package app.zerodb.player

import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.*
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.offline.ProgressiveDownloader
import kotlinx.coroutines.*
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

internal fun audioRanges(size: Long): List<LongRange> {
    require(size > 0)
    val count = minOf(4L, 1 + (size - 1) / 65536).toInt()
    return List(count) { i -> size * i / count until size * (i + 1) / count }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class RangeDownload(
    private val uri: String,
    private val cache: Cache,
    private val factory: CacheDataSource.Factory,
    private val resolver: StreamResolver
) : Downloader {
    @Volatile private var fallback: ProgressiveDownloader? = null
    private val writers = CopyOnWriteArrayList<CacheWriter>()
    @Volatile private var canceled = false

    override fun cancel() {
        canceled = true
        writers.forEach { it.cancel() }
        fallback?.cancel()
    }

    override fun remove() { fallback?.remove() }

    override fun download(listener: Downloader.ProgressListener?) {
        val spec = resolver.cacheSpec(DataSpec.Builder().setUri(uri.toUri())
            .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION).build())
        val key = checkNotNull(spec.key)
        val item = MediaItem.Builder().setUri(uri).setCustomCacheKey(key).build()
        val fallback = ProgressiveDownloader(item, factory).also { this.fallback = it }
        if (canceled) throw InterruptedException()
        val existing = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        if (existing > 0 && cache.isCached(key, 0, existing)) {
            factory.cacheKeyFactory.buildCacheKey(spec)
            return
        }
        val url = resolver.resolveDataSpec(spec).uri
        val length = url.getQueryParameter("clen")?.toLongOrNull()
        if (length == null || length !in 65537L..(512 * MIB) ||
            url.host?.endsWith(".googlevideo.com") != true) {
            fallback.download(listener)
            return
        }
        val progress = AtomicLong()
        try {
            runBlocking {
                audioRanges(length).map { range ->
                    launch(Dispatchers.IO) {
                        val part = spec.subrange(range.first, range.last - range.first + 1)
                        val writer = CacheWriter(factory.createDataSourceForDownloading(), part, null) { _, _, delta ->
                            val bytes = progress.addAndGet(delta)
                            listener?.onProgress(length, bytes, 100f * bytes / length)
                        }
                        writers.add(writer)
                        if (!canceled) writer.cache()
                    }
                }.joinAll()
            }
            if (canceled) throw InterruptedException()
            if (!cache.isCached(key, 0, length)) throw IOException("Incomplete audio")
            cache.applyContentMetadataMutations(key,
                ContentMetadataMutations.setContentLength(ContentMetadataMutations(), length))
        } catch (failure: IOException) {
            if (canceled) throw InterruptedException()
            fallback.download(listener)
        }
    }
}
