package app.zerodb.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.*
import java.security.MessageDigest
import java.util.TreeSet

const val MIB = 1024L * 1024
internal const val DOWNLOAD_FRAGMENT_BYTES = 256L * 1024

@androidx.annotation.OptIn(UnstableApi::class)
internal fun downloadCacheSink(cache: Cache) = CacheDataSink.Factory()
    .setCache(cache)
    .setFragmentSize(DOWNLOAD_FRAGMENT_BYTES)

@androidx.annotation.OptIn(UnstableApi::class)
internal fun Cache.validateDownload(root: String, parts: Set<String>): Boolean = synchronized(this) {
    if (root !in parts) return@synchronized false
    var readable = true
    for (key in parts) {
        val spans = getCachedSpans(key)
        if (spans.isEmpty()) readable = false
        for (span in spans) {
            if (span.file?.length() != span.length) {
                removeSpan(span)
                readable = false
            }
        }
    }
    if (!readable) return@synchronized false

    // The root is a complete audio file or an HLS playlist. HLS segments can use byte ranges.
    val recordedLength = ContentMetadata.getContentLength(getContentMetadata(root))
    val length = if (recordedLength > 0) recordedLength else {
        val last = getCachedSpans(root).last()
        last.position + last.length
    }
    isCached(root, 0, length)
}

/** A resolved link comes within seconds; this much audio lasts longer. */
private const val HEAD_START_BYTES = 256 * 1024L

/** The cache key of an already played rendition that can go on from [position] at once, a complete one first. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun Cache.playedRendition(root: String, position: Long): String? = synchronized(this) {
    keys.filter { it.startsWith("$root:format:") }.mapNotNull { key ->
        val length = ContentMetadata.getContentLength(getContentMetadata(key))
        if (length <= position) return@mapNotNull null
        val ready = getCachedLength(key, position, length - position)
        val whole = isCached(key, 0, length)
        if (whole || ready >= minOf(HEAD_START_BYTES, length - position)) Triple(key, whole, ready) else null
    }.maxWithOrNull(compareBy({ it.second }, { it.third }))?.first
}

private val keyedProviders = setOf(YOUTUBE, SOUND, DEEZER, YOUTUBE_MUSIC, JAMENDO, AUDIUS, ARCHIVE)

internal fun audioKey(uri: String): String = audioKey(uri, uri.onlineInfo())

internal fun onlineAudioKey(uri: String): String? = uri.onlineInfo()?.let { audioKey(uri, it) }

private fun audioKey(uri: String, info: okhttp3.HttpUrl?): String {
    val provider = info?.queryParameter("p").orEmpty()
    val id = info?.queryParameter("id").orEmpty()
    val identity = if (id.isNotEmpty() && (provider in keyedProviders || provider.startsWith(SERVER))) "$provider\u0000$id" else uri
    return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).hex()
}

// Transient entries written before bounded range reads can contain incomplete HTTP responses.
internal fun renditionCacheKey(root: String, identity: String): String = "$root:format:3:${audioKey(identity)}"

internal fun downloadCacheKey(root: String, parts: Set<String>): String =
    parts.firstOrNull { it.startsWith("$root:format:") } ?: root

internal fun Track.availableOffline(saved: Set<String>): Boolean =
    supportsPinnedOffline(provider) && (onlineKey?.let { it in saved } ?: true)

@androidx.annotation.OptIn(UnstableApi::class)
internal fun musicCacheKeys(
    cache: Cache,
    policy: MusicEvictor,
    pending: MutableSet<String>,
    record: Boolean,
    shouldRefresh: (String) -> Boolean,
) = CacheKeyFactory { spec ->
    val key = spec.key ?: audioKey(spec.uri.toString())
    synchronized(cache) {
        if (spec.uri.lastPathSegment == "track.m3u8" && key !in pending && shouldRefresh(key)) {
            // An interrupted stream or download can leave a manifest with expired segment URLs.
            cache.removeResource(key)
        }
        if (record) {
            pending.add(key)
            policy.protect(cache, key)
        }
    }
    key
}

// All changes, including pin transitions, run under SimpleCache's monitor.
@androidx.annotation.OptIn(UnstableApi::class)
internal class MusicEvictor(var limit: Long, initial: Set<String>) : CacheEvictor {
    private val pinned = initial.toMutableSet()
    private val recent = TreeSet(compareBy<CacheSpan>({ it.lastTouchTimestamp }, { it.key }, { it.position }))
    private var bytes = 0L
    override fun requiresCacheSpanTouches() = true
    override fun onCacheInitialized() = Unit
    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) = Unit
    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        if (span.key !in pinned && recent.add(span)) bytes += span.length
        trim(cache)
    }
    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        if (recent.remove(span)) bytes -= span.length
    }
    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        onSpanRemoved(cache, oldSpan)
        onSpanAdded(cache, newSpan)
    }
    fun protect(cache: Cache, key: String) {
        if (pinned.add(key)) cache.getCachedSpans(key).forEach { onSpanRemoved(cache, it) }
    }
    fun unpin(cache: Cache, key: String) {
        if (pinned.remove(key)) cache.getCachedSpans(key).forEach { onSpanAdded(cache, it) }
    }
    fun discard(cache: Cache, key: String) {
        if (pinned.remove(key)) cache.removeResource(key)
    }
    fun trim(cache: Cache, target: Long = limit) {
        while (bytes > target && recent.isNotEmpty()) cache.removeSpan(recent.first())
    }
    fun temporaryBytes() = bytes
}
