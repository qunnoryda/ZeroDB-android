package app.zerodb.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.edit
import androidx.compose.runtime.*
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.*
import androidx.media3.datasource.cache.*
import androidx.media3.exoplayer.hls.offline.HlsDownloader
import androidx.media3.exoplayer.offline.Downloader
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal fun likedSongsOfflineId(owner: String) = "$owner/system:liked-songs"

@androidx.annotation.OptIn(UnstableApi::class)
class MusicStorage(private val app: ZeroApplication) {
    private val prefs = app.getSharedPreferences("offline", Context.MODE_PRIVATE)
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private fun keys(name: String) = prefs.getStringSet(name, emptySet()).orEmpty()
    private val completed = CompletedDownloads(prefs.all.keys.filter { it.startsWith("done:") }
        .associate { it.removePrefix("done:") to keys(it) })
    @Volatile private var savedCacheKeys = completed.tracks.mapValues { (root, parts) -> downloadCacheKey(root, parts) }
    private val policy = MusicEvictor(prefs.getInt("limit", 512) * MIB, completed.protectedParts)
    private val cache = SimpleCache(File(app.noBackupFilesDir, "audio"), policy, StandaloneDatabaseProvider(app))
    private val http = DefaultHttpDataSource.Factory()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val requestSignals = Channel<Unit>(Channel.CONFLATED)
    private val nextDownload = MutableStateFlow<String?>(null)
    @Volatile private var lists = emptyMap<String, List<String>>()
    private val pending = mutableSetOf<String>()
    private val recoveredStreams = ConcurrentHashMap<String, String>()
    private val replacements = ConcurrentHashMap.newKeySet<String>()
    // User selection and worker status must agree before a failure can be published.
    private val requestLock = Any()
    private var scanRequested = false
    private val manualRetries = linkedSetOf<String>()
    private var activeInvalidated = false
    private var failedRoots by mutableStateOf<Map<String, Set<String>>>(emptyMap())
    private val hlsWorkers = Dispatchers.IO.limitedParallelism(3).asExecutor()
    @Volatile private var restored = false
    @Volatile private var current: Downloader? = null
    @Volatile private var activeList: String? = null
    @Volatile internal var lastFailure: String? = null
    var selected by mutableStateOf(keys("selected"))
        private set
    var available by mutableStateOf(emptySet<String>())
        private set
    internal val failedLists: Set<String>
        get() {
            val savedRoots = available
            return failedRoots.filterValues { roots -> roots.any { it !in savedRoots } }.keys
        }
    internal fun failedTrackKeys(list: String): Set<String> {
        val savedRoots = available
        return failedRoots[list].orEmpty().filterNotTo(mutableSetOf()) { it in savedRoots }
    }

    var working by mutableStateOf<String?>(null)
        private set
    var percent by mutableIntStateOf(-1)
        private set
    var limit by mutableIntStateOf(prefs.getInt("limit", 512))
        private set
    var temporary by mutableLongStateOf(0L)
        private set
    var saved by mutableLongStateOf(0L)
        private set

    init {
        // Resolve just one upcoming track while the previous file is still transferring.
        // Only the serial download worker writes playlist membership and pins cache spans.
        scope.launch(Dispatchers.IO) {
            nextDownload.collect { uri ->
                val info = uri?.onlineInfo() ?: return@collect
                if (activeList?.let { it in selected } != true || audioKey(uri) in available) return@collect
                try {
                    if (app.music.server() == null || info.queryParameter("p") in setOf(YOUTUBE, SOUND))
                        app.music.stream(info, downloading = true)
                } catch (_: Exception) {
                    // The normal download path will retry when this item reaches the front.
                }
            }
        }
        scope.launch {
            val valid = completed.tracks.filter { (root, parts) ->
                cache.validateDownload(downloadCacheKey(root, parts), parts)
            }
            savedCacheKeys = savedCacheKeys.filterKeys { it in valid }
            available = valid.keys
            prune()
            measure()
            restored = true
            for (signal in requestSignals) {
                val batch = synchronized(requestLock) {
                    val scheduled = if (scanRequested) lists.toMutableMap() else mutableMapOf()
                    scanRequested = false
                    scheduled
                }
                while (true) {
                    val (list, uris) = synchronized(requestLock) {
                        val retry = manualRetries.firstOrNull()
                        if (retry != null) {
                            manualRetries.remove(retry)
                            batch.remove(retry)
                            retry to lists[retry]
                        } else {
                            batch.keys.firstOrNull()?.let { it to batch.remove(it) }
                        }
                    } ?: break
                    if (uris == null || list !in selected || lists[list] != uris) continue
                    val tracks = linkedMapOf<String, String>()
                    for (uri in uris) tracks.putIfAbsent(audioKey(uri), uri)
                    if (keys("list:$list") != tracks.keys) {
                        prefs.edit(commit = true) { putStringSet("list:$list", tracks.keys.toSet()) }
                        prune()
                    }
                    val missing = tracks.filterKeys(::needsDownload).entries.toList()
                    val started = synchronized(requestLock) {
                        if (list !in selected || lists[list] != uris) false
                        else if (missing.isEmpty()) {
                            failedRoots = failedRoots - list
                            false
                        } else {
                            activeInvalidated = false
                            activeList = list
                            working = list
                            true
                        }
                    }
                    if (!started) continue
                    val failures = mutableSetOf<String>()
                    try {
                        for ((index, entry) in missing.withIndex()) {
                            if (!synchronized(requestLock) { activeRequest(list, uris) }) break
                            val (root, uri) = entry
                            if (!needsDownload(root)) continue
                            nextDownload.value = missing.getOrNull(index + 1)?.value
                            try {
                                download(uri, list)
                            } catch (error: Exception) {
                                currentCoroutineContext().ensureActive()
                                replacements.remove(root)
                                synchronized(requestLock) {
                                    if (activeRequest(list, uris) && root !in available) {
                                        failures += root
                                        // URLs or headers from exceptions must never appear in logs.
                                        lastFailure = generateSequence<Throwable>(error) { it.cause }
                                            .joinToString(" / ") { it.javaClass.simpleName }
                                    }
                                }
                            }
                        }
                    } finally {
                        nextDownload.value = null
                        synchronized(requestLock) {
                            if (activeRequest(list, uris)) {
                                failedRoots = if (failures.isEmpty()) failedRoots - list
                                    else failedRoots + (list to failures.toSet())
                            }
                            activeList = null
                            working = null
                        }
                    }
                }
                prune()
            }
        }
    }

    private fun activeRequest(list: String, uris: List<String>) =
        !activeInvalidated && activeList == list && list in selected && lists[list] == uris

    private fun needsDownload(root: String) = root !in available || root in replacements

    private fun hasValidatedNetwork(): Boolean {
        val network = connectivity?.activeNetwork ?: return false
        return connectivity.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    private fun queueReplacement(root: String) {
        if (savedCacheKeys[root] == root && replacements.add(root)) requestScan()
    }

    private fun factory(
        record: Boolean = false,
        resolver: StreamResolver? = null,
    ) = CacheDataSource.Factory()
        .setCache(cache)
        .apply { if (record) setCacheWriteDataSinkFactory(downloadCacheSink(this@MusicStorage.cache)) }
        .setCacheKeyFactory(musicCacheKeys(cache, policy, pending, record) { key ->
            restored && key !in available
        })
        .setUpstreamDataSourceFactory(DataSource.Factory {
            val upstream = resolver ?: StreamResolver(app.music)
            ResolvingDataSource(ProgressiveHttpSource(http.createDataSource(), upstream::refreshRange), upstream)
        })

    fun playback(): DataSource.Factory = DefaultDataSource.Factory(app, DataSource.Factory {
        val resolver = StreamResolver(app.music)
        factory(resolver = resolver).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .withStreamResolver {
                object : ResolvingDataSource.Resolver {
                    override fun resolveDataSpec(dataSpec: DataSpec): DataSpec =
                        resolver.cacheSpec(dataSpec, { savedCacheKeys[it] }, { recoveredStreams[it] },
                            ::hasValidatedNetwork, ::queueReplacement, cache::playedRendition)
                }
            }.createDataSource()
    })

    internal fun offlineOnly(): DataSource.Factory = factory().setUpstreamDataSourceFactory(null).withStreamResolver {
        object : ResolvingDataSource.Resolver {
            override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
                val key = savedCacheKeys[audioKey(dataSpec.uri.toString())] ?: return dataSpec
                return dataSpec.buildUpon().setKey(key).build()
            }
        }
    }

    internal fun retryProgressiveStream(uri: String): Boolean {
        val info = uri.onlineInfo() ?: return false
        if (info.encodedPath != "/track") return false
        val root = audioKey(uri)
        return recoveredStreams.putIfAbsent(root, UUID.randomUUID().toString()) == null
    }

    internal fun download(uri: String) = download(uri, list = null)

    @android.annotation.SuppressLint("UseKtx") // Need commit's boolean result before publishing completion.
    private fun download(uri: String, list: String?) {
        require(uri.onlineInfo() != null)
        val item = MediaItem.fromUri(uri)
        val resolver = StreamResolver(app.music, downloading = true)
        val source = factory(true, resolver)
        val downloader: Downloader = if (item.localConfiguration?.uri?.lastPathSegment == "track.m3u8")
            HlsDownloader.Factory(source).setExecutor(hlsWorkers).create(item)
        else RangeDownload(uri, cache, source, resolver)
        synchronized(requestLock) {
            if (list != null && (activeInvalidated || activeList != list || list !in selected)) return
            current = downloader
        }
        var retiredParts = emptySet<String>()
        try {
            downloader.download { _, _, progress ->
                percent = if (progress in 0f..100f) progress.toInt() else -1
            }
            val root = audioKey(uri)
            val parts = synchronized(cache) { pending.toSet() }
            val key = downloadCacheKey(root, parts)
            check(cache.validateDownload(key, parts))
            // Publish completion only after a cold start can recover the entire track.
            check(prefs.edit().putStringSet("done:$root", parts).commit())
            retiredParts = completed.replace(root, parts)
            savedCacheKeys = savedCacheKeys + (root to key)
            replacements.remove(root)
            available = available + root
        } finally {
            synchronized(requestLock) { current = null }
            percent = -1
            synchronized(cache) {
                // Keep completed ranges of an interrupted track under the normal LRU limit.
                val keepPartial = activeList?.let { it in selected } == true
                for (key in pending) {
                    if (key in completed.protectedParts) continue
                    if (keepPartial) policy.unpin(cache, key) else policy.discard(cache, key)
                }
                retiredParts.forEach { policy.unpin(cache, it) }
                pending.clear()
            }
            measure()
        }
    }

    private fun prune() {
        val picks = selected
        val wanted = picks.flatMap { keys("list:$it") }.toSet()
        val keep = available.intersect(wanted)
        val removed = completed.tracks.keys - keep
        val staleLists = prefs.all.keys.filter { it.startsWith("list:") && it.removePrefix("list:") !in picks }
        if (removed.isEmpty() && staleLists.isEmpty()) return
        prefs.edit(commit = true) {
            removed.forEach { remove("done:$it") }
            staleLists.forEach { remove(it) }
        }
        val resumableParts = removed.filter { it in wanted }.flatMap { completed.tracks[it].orEmpty() }.toSet()
        val retiredParts = removed.flatMap { completed.remove(it) }
        savedCacheKeys = savedCacheKeys - removed
        replacements.removeAll(removed)
        available = keep
        synchronized(cache) {
            for (key in retiredParts) {
                if (key in pending) continue
                if (key in resumableParts) policy.unpin(cache, key) else policy.discard(cache, key)
            }
        }
        measure()
    }

    fun select(list: String, enabled: Boolean) {
        val cancel = synchronized(requestLock) {
            selected = if (enabled) selected + list else selected - list
            prefs.edit { putStringSet("selected", selected) }
            if (!enabled) {
                failedRoots = failedRoots - list
                manualRetries.remove(list)
            }
            if (!enabled && activeList == list) {
                activeInvalidated = true
                current
            } else null
        }
        cancel?.cancel()
        requestScan()
    }

    private fun requestScan() {
        synchronized(requestLock) { scanRequested = true }
        requestSignals.trySend(Unit)
    }

    fun retry(list: String) {
        synchronized(requestLock) {
            if (list !in selected || list !in lists || activeList == list || !manualRetries.add(list)) return
            failedRoots = failedRoots - list
        }
        requestSignals.trySend(Unit)
    }

    fun removeDownloads() {
        val cancel = synchronized(requestLock) {
            selected = emptySet()
            prefs.edit { remove("selected") }
            failedRoots = emptyMap()
            manualRetries.clear()
            activeInvalidated = true
            current
        }
        cancel?.cancel()
        requestScan()
    }

    internal fun updateLists(next: Map<String, List<String>>) {
        val cancel = synchronized(requestLock) {
            val previous = lists
            if (next == previous) return
            failedRoots = failedRoots.filterKeys { next[it] == previous[it] }
            lists = next
            val active = activeList
            if (active != null && previous[active] != next[active]) {
                activeInvalidated = true
                if (active !in next) current else null
            } else null
        }
        cancel?.cancel()
        requestScan()
    }

    suspend fun watch(sync: CollectionSync) = coroutineScope {
        launch {
            val localIndex = app.deviceLibrary.state
                .filter { !it.granted || it.library != null || it.failed }
                .map { it.library?.index }.distinctUntilChanged()
            snapshotFlow { Triple(sync.owner, sync.snapshot, selected) }
                .combine(localIndex) { (user, cloud, picks), index ->
                    if (user == null) return@combine emptyMap()
                    buildMap {
                        fun include(list: String, links: List<SyncRow>) {
                            if (list !in picks) return
                            val uris = links.mapNotNull { link ->
                                cloud.records[link.text("recording")]?.takeIf {
                                    index?.match(it) == null && supportsPinnedOffline(it.text("provider"))
                                }?.onlineTrack()?.uri
                            }.distinct()
                            put(list, uris)
                        }
                        cloud.playlists.forEach { include("$user/${it.uid}", cloud.items[it.uid].orEmpty()) }
                        include(likedSongsOfflineId(user), cloud.favorites)
                    }
                }.distinctUntilChanged().flowOn(Dispatchers.Default).collect(::updateLists)
        }
        while (isActive) {
            delay(180_000)
            val retry = synchronized(requestLock) {
                working == null && manualRetries.addAll(failedLists.filter { it in selected && it in lists })
            }
            if (retry) requestSignals.trySend(Unit)
        }
    }

    fun resize(mb: Int) {
        limit = mb
        prefs.edit { putInt("limit", mb) }
        scope.launch(Dispatchers.IO) { synchronized(cache) { policy.limit = limit * MIB; policy.trim(cache) }; measure() }
    }

    fun clear() { scope.launch(Dispatchers.IO) { synchronized(cache) { policy.trim(cache, 0) }; measure() } }

    internal fun measure() {
        synchronized(cache) {
            temporary = policy.temporaryBytes()
            saved = cache.cacheSpace - temporary
        }
    }
}
