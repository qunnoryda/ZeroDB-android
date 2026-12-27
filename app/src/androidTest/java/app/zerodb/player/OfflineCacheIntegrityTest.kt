package app.zerodb.player

import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import java.io.File
import java.util.UUID

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class OfflineCacheIntegrityTest {
    @Test fun rejectsIncompleteDownloadsAfterRestartAndKeepsReadableRanges() = withCache { folder, database ->
        val key = "audio"
        SimpleCache(folder, NoOpCacheEvictor(), database).let { cache ->
            try {
                cache.writeRange(key, 0)
                cache.writeRange(key, 20)
                cache.applyContentMetadataMutations(key,
                    ContentMetadataMutations.setContentLength(ContentMetadataMutations(), 30))
            } finally {
                cache.release()
            }
        }

        val cache = SimpleCache(folder, NoOpCacheEvictor(), database)
        try {
            check(!cache.validateDownload(key, setOf(key)))
            check(cache.isCached(key, 0, 10) && cache.isCached(key, 20, 10))
            cache.writeRange(key, 10)
            check(cache.validateDownload(key, setOf(key)))

            val middle = cache.getCachedSpans(key).single { it.position == 10L }
            checkNotNull(middle.file).writeBytes(ByteArray(2))
            check(!cache.validateDownload(key, setOf(key)))
            check(!cache.isCached(key, 10, 10))
            check(cache.isCached(key, 0, 10) && cache.isCached(key, 20, 10))
        } finally {
            cache.release()
        }
    }

    @Test fun acceptsHlsDownloadsWithSegmentsStoredAsByteRanges() = withCache { folder, database ->
        val cache = SimpleCache(folder, NoOpCacheEvictor(), database)
        try {
            cache.writeRange("manifest", 0)
            cache.writeRange("segment", 20)
            check(cache.validateDownload("manifest", setOf("manifest", "segment")))
            check(!cache.validateDownload("manifest", setOf("manifest", "missing segment")))
        } finally {
            cache.release()
        }
    }

    private fun withCache(test: (File, StandaloneDatabaseProvider) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(context.cacheDir, "offline-integrity-${UUID.randomUUID()}")
        val database = StandaloneDatabaseProvider(context)
        try {
            test(folder, database)
        } finally {
            SimpleCache.delete(folder, database)
            database.close()
        }
    }

    private fun SimpleCache.writeRange(key: String, position: Long) {
        val hole = startReadWrite(key, position, 10)
        try {
            val file = startFile(key, position, 10)
            file.writeBytes(ByteArray(10))
            commitFile(file, 10)
        } finally {
            releaseHoleSpan(hole)
        }
    }
}
