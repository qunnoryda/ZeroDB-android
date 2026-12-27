package app.zerodb.player

import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.util.AtomicFile
import androidx.compose.runtime.mutableStateMapOf
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock

private val artworkReads = Dispatchers.IO.limitedParallelism(2)
private val artworkFetches = Dispatchers.IO.limitedParallelism(2)
internal val artworkDecoding = Dispatchers.Default.limitedParallelism(2)

/** YouTube has no covers: it gives a frame of the video, or the cover between two bars. */
internal fun showsVideoFrame(info: HttpUrl): Boolean = when (info.queryParameter("p")) {
    YOUTUBE -> true
    YOUTUBE_MUSIC -> info.queryParameter("art").orEmpty().httpsOn("googleusercontent.com") == null
    else -> false
}

private const val NOT_FOUND_MS = 30L * 24 * 60 * 60 * 1000
private const val SEARCH_RETRY_MS = 10 * 60_000L
private const val SEARCH_QUEUE = 300

internal fun soundArtworkRequest(id: String): HttpUrl? {
    val page = soundPage(id) ?: id.takeIf { it.matches(Regex("[0-9]{1,20}")) }
        ?.let { "https://api.soundcloud.com/tracks/$it" } ?: return null
    return "https://soundcloud.com/oembed".toHttpUrl().newBuilder()
        .addQueryParameter("format", "json").addQueryParameter("url", page).build()
}

internal fun soundThumbnail(data: JsonObject) = data.str("thumbnail_url").httpsOn("sndcdn.com")

internal class TrackArtwork(private val app: ZeroApplication) {
    private class ArtworkLock {
        val lock = ReentrantLock()
        var users = 0
    }

    private class Source(val uri: String, val info: HttpUrl?, val title: String, val artist: String,
                         val duration: Long = 0, val embedded: ByteArray? = null) {
        val frame = info != null && showsVideoFrame(info)
        val song get() = SongName(title, artist, duration, info?.queryParameter("isrc").orEmpty())
        val key by lazy { audioKey(if (info == null) "art:$uri|$title|$artist" else uri) }
    }

    private val dir = File(app.cacheDir, "track-art")
    private val locks = mutableMapOf<String, ArtworkLock>()
    private val misses = android.util.LruCache<String, Long>(400)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val pending = mutableStateMapOf<String, Deferred<Boolean>>()
    private val revisions = mutableStateMapOf<String, Int>()

    private val catalogs = CoverCatalogs()
    private val catalogsForRefresh = CoverCatalogs()
    /** Tracks to look for in the catalogs, those on the screen last. */
    private val wanted = LinkedHashMap<String, Source>()
    private val retryAt = HashMap<String, Long>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch(Dispatchers.IO) {
            for (signal in wake) while (true) {
                val source = synchronized(wanted) { wanted.keys.lastOrNull()?.let(wanted::remove) } ?: break
                search(source)
            }
        }
    }

    fun revision(uri: String) = revisions[uri] ?: 0
    fun refreshing(uri: String) = uri in pending

    fun refresh(uris: List<String>, finished: (updated: Int, total: Int) -> Unit): Job = scope.launch {
        val unique = uris.distinct()
        var updated = 0
        for (uri in unique) {
            val request = pending.getOrPut(uri) {
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        val found = loadForDisplay(uri, refresh = true) != null
                        if (found) revisions[uri] = revision(uri) + 1
                        found
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    } finally {
                        pending.remove(uri)
                    }
                }
            }
            if (request.await()) updated++
        }
        finished(updated, unique.size)
    }

    private fun source(uri: String): Source {
        val info = uri.onlineInfo()
        var title = info?.queryParameter("title").orEmpty()
        var artist = info?.queryParameter("artist").orEmpty()
        var duration = info?.queryParameter("ms")?.toLongOrNull() ?: 0L
        if (info == null) {
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(app, uri.toUri())
                reader.embeddedPicture?.let { return Source(uri, null, "", "", embedded = it) }
                title = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE).orEmpty()
                artist = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty()
                duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } finally { reader.release() }
        }
        return Source(uri, info, title, artist, duration)
    }

    private fun ready(source: Source, refresh: Boolean): ByteArray? {
        source.embedded?.let { return it }
        if (refresh) return null
        return listOf(source.cover, File(dir, source.key)).firstNotNullOfOrNull { file ->
            try {
                if (file.isFile) file.readBytes() else null
            } catch (_: IOException) {
                // The cache can evict a file between checking it and opening it.
                null
            }
        }
    }

    /** From the catalogs; stands before the picture of the source. */
    private val Source.cover get() = File(dir, "$key.cover")
    /** An empty file: the catalogs do not have the cover. */
    private val Source.absent get() = File(dir, "$key.none")

    /** Asks for a search in the catalogs if [shown] is not a proper cover. */
    private fun improve(source: Source, shown: ByteArray?) {
        if (source.embedded != null || (shown != null && !source.frame) || source.cover.isFile) return
        if (source.absent.lastModified() > System.currentTimeMillis() - NOT_FOUND_MS) return
        if (!app.collection.snapshot.onlineMetadata) return
        synchronized(wanted) {
            if ((retryAt[source.key] ?: 0L) > SystemClock.elapsedRealtime()) return
            wanted.remove(source.key)
            wanted[source.key] = source
            if (wanted.size > SEARCH_QUEUE) wanted.remove(wanted.keys.first())
        }
        wake.trySend(Unit)
    }

    private suspend fun search(source: Source) {
        if (source.cover.isFile || !app.collection.snapshot.onlineMetadata) return
        val found = catalogs.find(source.song, ::valid)
        val saved = found.image != null && try {
            save(source.cover, found.image)
            true
        } catch (_: IOException) {
            false
        }
        if (saved) withContext(Dispatchers.Main) { revisions[source.uri] = revision(source.uri) + 1 }
        else {
            synchronized(wanted) { retryAt[source.key] = SystemClock.elapsedRealtime() + SEARCH_RETRY_MS }
            if (found.complete && found.image == null) try { save(source.absent, ByteArray(0)) } catch (_: IOException) {}
        }
    }

    private fun valid(bytes: ByteArray?) = bytes?.takeIf { decodeSampledBitmap(it, 32) != null }

    suspend fun loadForDisplay(uri: String, refresh: Boolean = false): ByteArray? {
        val (source, bytes) = withContext(artworkReads) {
            val source = source(uri)
            source to ready(source, refresh)?.also { if (source.frame) improve(source, it) }
        }
        if (bytes != null) return bytes
        if (refresh) {
            source.absent.delete()
            synchronized(wanted) { retryAt.remove(source.key) }
        }
        if (refresh && (source.frame || source.cover.isFile)) {
            // Asked for by hand: the catalogs answer now, a frame of the video is not an update.
            val image = withContext(artworkFetches) { catalogsForRefresh.find(source.song, ::valid).image?.also { save(source.cover, it) } }
            if (image != null || source.cover.isFile) return image
        }
        return runInterruptible(artworkFetches) { fetch(source, refresh).also { improve(source, it) } }
    }

    fun load(uri: String): ByteArray? {
        val source = source(uri)
        return (ready(source, false) ?: fetch(source, false)).also { improve(source, it) }
    }

    private inline fun <T> withArtworkLock(key: String, work: () -> T): T {
        val entry = synchronized(locks) { locks.getOrPut(key, ::ArtworkLock).also { it.users++ } }
        try {
            entry.lock.lockInterruptibly()
            try {
                return work()
            } finally {
                entry.lock.unlock()
            }
        } finally {
            synchronized(locks) {
                if (--entry.users == 0) locks.remove(key)
            }
        }
    }

    private fun fetch(source: Source, refresh: Boolean): ByteArray? {
        val info = source.info
        val key = source.key
        withArtworkLock(key) {
            ready(source, refresh)?.let { return it }
            val file = File(dir, key)
            val now = SystemClock.elapsedRealtime()
            if (!refresh && (misses.get(key) ?: 0L) > now) return null
            val direct = info?.let { valid(runCatching { app.music.cover(it) }.getOrNull()) }
            val recovered = if (direct == null && info?.queryParameter("p") == SOUND) {
                runCatching {
                    val request = soundArtworkRequest(info.queryParameter("id").orEmpty())
                    request?.let { soundThumbnail(getJson(it)) }?.let { valid(getBytes(it)) }
                }.getOrNull()
            } else null
            val bytes = direct ?: recovered ?: valid(runCatching { lookup(info, source.song) }.getOrNull())
            if (bytes == null) {
                if (!file.isFile) misses.put(key, now + 30_000)
                return null
            }
            try { save(file, bytes) } catch (_: java.io.IOException) {
                // Refresh can only replace visible artwork after the new bytes are saved.
                if (refresh) return null
            }
            misses.remove(key)
            return bytes
        }
    }

    /** Only the fastest catalog: the others are asked later, when the row is already on the screen. */
    private fun lookup(info: HttpUrl?, song: SongName): ByteArray? {
        val id = info?.queryParameter("id")?.toLongOrNull()
        val exact = when {
            info?.queryParameter("p") == DEEZER && id != null -> id.toString()
            song.isrc.matches(Regex("[A-Za-z0-9]{12}")) -> "isrc:${song.isrc}"
            else -> null
        }
        if (exact != null) askDeezerExactly(exact)?.let { return it }
        return song.variants().firstNotNullOfOrNull(::askDeezer)
    }

    @Synchronized private fun save(file: File, bytes: ByteArray) {
        dir.mkdirs()
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(bytes)
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out)
            throw e
        }
        val files = dir.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total > 64 * MIB) for (old in files.sortedBy { it.lastModified() }) {
            val size = old.length()
            if (old.delete()) total -= size
            if (total <= 56 * MIB) break
        }
    }
}
