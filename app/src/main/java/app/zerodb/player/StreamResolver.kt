package app.zerodb.player

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.io.EOFException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal fun soundPage(raw: String): String? {
    val page = raw.toHttpUrlOrNull() ?: return null
    if (!page.isHttps || page.host !in setOf("soundcloud.com", "www.soundcloud.com", "m.soundcloud.com")
        || page.port != 443 || page.username.isNotEmpty() || page.password.isNotEmpty()) return null
    val parts = page.pathSegments.filter(String::isNotEmpty)
    if (parts.size != 2 || parts.any { !it.matches(Regex("[A-Za-z0-9_-]+")) }) return null
    return "https://soundcloud.com/${parts[0]}/${parts[1]}"
}

internal val youtubeId = Regex("[A-Za-z0-9_-]{11}")

fun parseVideos(provider: String, raw: String): List<Track> = raw.lineSequence()
    .mapNotNull { parseVideo(provider, it) }.distinctBy { it.externalId }.toList()

internal fun parseVideo(provider: String, line: String): Track? {
    val item = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
    val id = if (provider == YOUTUBE) item.str("id").takeIf(youtubeId::matches)
        else soundPage(item.str("webpage_url")) ?: soundPage(item.str("url"))
    if (id == null || item.str("title").isBlank()) return null
    val label = item.str("title")
    val title = item.str("track").ifBlank { label.substringAfter(" - ") }
    val artist = item.str("artist").ifBlank {
        if (" - " in label) label.substringBefore(" - ")
        else item.str("channel").ifBlank { item.str("uploader") }.removeSuffix(" - Topic")
    }
    val art = if (provider == YOUTUBE) "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        else item.str("thumbnail").ifBlank { item.entriesOf("thumbnails").lastOrNull()?.str("url").orEmpty() }
    return networkTrack(provider, id, title, artist, item.durationMs(), item.str("album"), art)
}

data class Stream(val url: String, val headers: Map<String, String> = emptyMap(), val identity: String = url) {
    internal val fetchedAt = System.nanoTime()
}

internal fun youtubeRendition(id: String, url: HttpUrl): String {
    val format = url.queryParameter("itag")
    val length = url.queryParameter("clen")?.toLongOrNull()
    val modified = url.queryParameter("lmt")?.toLongOrNull()
    return if (!format.isNullOrBlank() && length != null && modified != null) {
        "youtube:$id:$format:$length:$modified"
    } else url.toString()
}

internal data class SearchSettingsRevision(val server: Int = 0, val jamendo: Int = 0)

class OnlineMusic(private val context: Context) {
    private val vault = AccountVault(context, "subsonic")
    private val sourcePrefs = context.getSharedPreferences("music_sources", Context.MODE_PRIVATE)
    private val extractorCache = File(context.cacheDir, "extractor")
    private val searchSettingsRevision = MutableStateFlow(SearchSettingsRevision())
    internal val searchSettings = searchSettingsRevision.asStateFlow()

    fun jamendoClientId(): String = sourcePrefs.getString("jamendo_client_id", "").orEmpty()

    fun setJamendoClientId(value: String) {
        require(value.isEmpty() || jamendoClientIdPattern.matches(value))
        sourcePrefs.edit().putString("jamendo_client_id", value).apply()
        searchSettingsRevision.update { it.copy(jamendo = it.jamendo + 1) }
    }

    internal fun playlistProfile(source: PlaylistSource): String =
        sourcePrefs.getString("playlist_profile_${source.name}", "").orEmpty()

    internal fun setPlaylistProfile(source: PlaylistSource, profile: String) {
        require(profile.isEmpty() || source.profileUrl(profile) == profile)
        sourcePrefs.edit().putString("playlist_profile_${source.name}", profile).apply()
    }

    internal fun profilePlaylists(source: PlaylistSource, profile: String): List<ImportCollection> {
        require(source.profileUrl(profile) == profile)
        val tab = if (source == PlaylistSource.YouTube) "playlists" else "sets"
        val raw = execute(YoutubeDLRequest("$profile/$tab").addOption("--dump-single-json")
            .addOption("--flat-playlist").addOption("--playlist-end", "100"))
        return source.parseCollections(Json.parseToJsonElement(raw).jsonObject)
    }
    @Volatile private var configured: MusicServer? = null
    @Volatile private var loaded = false

    @Synchronized fun server(): MusicServer? {
        if (!loaded) {
            configured = vault.read()?.let(MusicServer::decode)
            loaded = true
        }
        return configured
    }

    @Synchronized fun configure(server: MusicServer?) {
        if (server == null) vault.clear() else {
            server.ping()
            vault.write(server.encode())
        }
        configured = server
        loaded = true
        searchSettingsRevision.update { it.copy(server = it.server + 1) }
    }

    private fun execute(request: YoutubeDLRequest, onLine: ((String) -> Unit)? = null): String {
        YoutubeDL.init(context)
        request.addOption("--ignore-config").addOption("--socket-timeout", "10")
            .addOption("--cache-dir", extractorCache.absolutePath)
            .addOption("--retries", "1").addOption("--extractor-retries", "1")
            .addOption("--no-warnings").addOption("--skip-download")
        val callback = onLine?.let { receive -> { _: Float, _: Long, line: String -> receive(line) } }
        return YoutubeDL.execute(request, callback = callback).out
    }

    fun search(provider: String, query: String, limit: Int = 20): List<Track> =
        if (provider == ARCHIVE) {
            runBlocking { AdditionalCatalogs.searchArchive(query, limit.coerceIn(1, 40)) {} }
        } else {
            search(provider, query, limit) {}
        }

    internal fun search(provider: String, query: String, limit: Int = 20, network: SearchNetwork? = null,
                        onResults: (List<Track>) -> Unit): List<Track> {
        if (provider == SERVER) return checkNotNull(server()).search(query, network)
        if (provider != YOUTUBE && provider != SOUND) {
            val clientId = if (provider == JAMENDO) jamendoClientId() else ""
            return AdditionalCatalogs.search(provider, query, limit.coerceIn(1, 40), clientId, network)
        }
        if (network != null) {
            val tracks = if (provider == YOUTUBE) {
                searchYoutube(query, limit, network, onResults)
            } else {
                var clientId = cachedSoundCloudSearchClient(extractorCache)
                if (clientId == null && limit > 1) {
                    // A first result lets yt-dlp populate its client cache without probing every thumbnail.
                    searchWithExtractor(provider, query, 1, onResults)
                    network.ensureActive()
                    clientId = cachedSoundCloudSearchClient(extractorCache)
                }
                clientId?.let { searchSoundCloud(query, limit, it, network) }.orEmpty()
            }
            if (tracks.isNotEmpty()) return tracks
            network.ensureActive()
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
        }
        return searchWithExtractor(provider, query, limit, onResults)
    }

    private fun searchWithExtractor(provider: String, query: String, limit: Int,
                                    onResults: (List<Track>) -> Unit): List<Track> {
        val prefix = if (provider == SOUND) "scsearch" else "ytsearch"
        val request = YoutubeDLRequest("$prefix$limit:$query").addOption("--dump-json")
            .addOption("--flat-playlist").addOption("--lazy-playlist").addOption("--ignore-errors")
        val results = linkedMapOf<String, Track>()
        val raw = execute(request) { line ->
            val track = parseVideo(provider, line) ?: return@execute
            if (results.putIfAbsent(track.externalId, track) == null) onResults(results.values.toList())
        }
        // The callback normally receives all stdout lines. Read the buffered output only as a fallback.
        return if (results.isNotEmpty()) results.values.toList() else parseVideos(provider, raw)
    }

    internal fun publicPlaylist(value: String): Pair<String, List<PlaylistEntry>> {
        val url = value.toHttpUrlOrNull() ?: throw IOException("Invalid playlist link")
        require(url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty())
        val parts = url.pathSegments.filter(String::isNotEmpty)
        if (url.host in setOf("open.spotify.com", "www.deezer.com", "deezer.com")) {
            val type = parts.dropLast(1).lastOrNull()
            val id = parts.lastOrNull().orEmpty()
            require(type == "playlist" || type == "album")
            return if (url.host == "open.spotify.com") {
                require(id.matches(Regex("[A-Za-z0-9]{22}")))
                val embed = Request.Builder().url("https://open.spotify.com/embed/$type/$id").build()
                val (name, entries) = parseSpotifyEmbed(checkNotNull(fetchPublicBody(embed)))
                check(entries.isNotEmpty())
                name to entries.map { entry -> entry.copy(remote = Deezer.matchImportTrack(entry)) }
            } else {
                require(id.toLongOrNull()?.let { it > 0 } == true)
                val release = getJson("https://api.deezer.com/$type/$id".toHttpUrl())
                check("error" !in release)
                release.str("title") to Deezer.tracks(Release(id, release.str("title"), "", "", type == "playlist"))
                    .take(500).map { PlaylistEntry("", it.title, it.artist, it) }
            }
        }
        val provider = when (url.host) {
            "www.youtube.com", "youtube.com", "music.youtube.com", "m.youtube.com" -> YOUTUBE
            "soundcloud.com", "www.soundcloud.com", "m.soundcloud.com" -> SOUND
            else -> throw IOException("Unsupported playlist link")
        }
        val selected = if (provider == YOUTUBE) {
            val id = url.queryParameter("list").orEmpty()
            require(id.matches(Regex("[A-Za-z0-9_-]{2,100}")))
            "https://www.youtube.com/playlist?list=$id"
        } else {
            requireNotNull(PlaylistSource.SoundCloud.playlistUrl(value))
        }
        val request = YoutubeDLRequest(selected).addOption("--dump-json")
            .addOption("--ignore-errors").addOption("--playlist-end", "500")
        if (provider == YOUTUBE) request.addOption("--flat-playlist")
        val raw = execute(request)
        val title = raw.lineSequence().mapNotNull { line ->
            runCatching { Json.parseToJsonElement(line).jsonObject.str("playlist_title") }.getOrNull()
        }.firstOrNull(String::isNotBlank).orEmpty()
        return title to parseVideos(provider, raw).map { PlaylistEntry("", it.title, it.artist, it) }
    }

    private val videoLocks = Array(64) { Any() }
    private val matches = TrackMatches()
    private data class Recent(val id: String, val until: Long, val stream: Stream, val fast: Boolean)
    private val recent = LinkedHashMap<String, Recent>(16, .75f, true)

    private fun video(id: String, sound: Boolean = false, download: Boolean = false, fresh: Boolean = false): Stream {
        // Playback and a simultaneous playlist download can share the same short-lived URL.
        val slot = id.hashCode().and(Int.MAX_VALUE) % videoLocks.size
        synchronized(videoLocks[slot]) {
            val known = synchronized(recent) { recent[id] }?.takeIf { !fresh && System.nanoTime() < it.until }
            if (known != null && (!download || !known.fast || known.stream.size in 1L..MIB))
                return known.stream
            var fast = !sound && !download
            val stream = try {
                extractVideo(id, sound, fast)
            } catch (e: Exception) {
                if (e is InterruptedException || e is java.util.concurrent.CancellationException) throw e
                if (known != null) return known.stream
                if (!fast || e.message?.contains("sign in", ignoreCase = true) == true) throw e
                fast = false
                extractVideo(id, false)
            }
            if (known != null && known.stream.identity != stream.identity)
                return known.stream
            synchronized(recent) {
                recent[id] = Recent(id, System.nanoTime() + 90_000_000_000L, stream, fast)
                if (recent.size > 16) recent.remove(recent.keys.first())
            }
            return stream
        }
    }

    private fun extractVideo(id: String, sound: Boolean, fast: Boolean = false): Stream {
        val page = if (sound) requireNotNull(soundPage(id)) else {
            require(youtubeId.matches(id))
            "https://www.youtube.com/watch?v=$id"
        }
        val m4a = "bestaudio[protocol=https][ext=m4a]"
        val format = when {
            sound -> "bestaudio[protocol^=m3u8]/best[protocol^=m3u8]"
            fast -> m4a
            else -> "$m4a/bestaudio[protocol=https]/best[protocol=https]"
        }
        val request = YoutubeDLRequest(page).addOption("--no-playlist").addOption("--dump-single-json")
            .addOption("-f", format)
        if (fast) request.addOption("--extractor-args",
            "youtube:player_client=visionos;skip=hls,dash,translated_subs")
        val info = Json.parseToJsonElement(execute(request)).jsonObject
        val url = info.str("url").toHttpUrl()
        require(url.isHttps && (if (sound) url.host.endsWith(".sndcdn.com") ||
            url.host == "playback.media-streaming.soundcloud.cloud" else url.host.endsWith(".googlevideo.com"))) {
            "Unexpected media host: ${url.host}"
        }
        val headers = info.obj("http_headers").filterKeys {
            it.lowercase() in setOf("user-agent", "origin", "referer", "accept-language")
        }.mapValues { it.value.jsonPrimitive.content }
        return Stream(url.toString(), headers, if (sound) url.toString() else youtubeRendition(id, url))
    }

    private val Stream.size get() = url.toHttpUrl().queryParameter("clen")?.toLongOrNull()

    fun stream(info: HttpUrl, downloading: Boolean = false, fresh: Boolean = false): Stream {
        val provider = info.queryParameter("p").orEmpty()
        val id = info.queryParameter("id").orEmpty()
        if (provider in setOf(JAMENDO, AUDIUS, ARCHIVE)) {
            if (downloading) throw IOException("This source is available for streaming only")
            return AdditionalCatalogs.stream(provider, id, jamendoClientId())
        }
        val server = server()
        if (server != null && provider == SERVER + server.id && id.isNotBlank())
            return Stream(server.url("stream", "id" to id).toString())
        if (provider == SOUND && soundPage(id) != null) return video(id, true)
        val bulk = downloading && info.queryParameter("ms")?.toLongOrNull() !in 1L..55_000L
        if ((provider == YOUTUBE || provider == YOUTUBE_MUSIC) && youtubeId.matches(id)) {
            return video(id, download = bulk, fresh = fresh)
        }
        val title = info.queryParameter("title").orEmpty()
        val artist = info.queryParameter("artist").orEmpty()
        val ms = info.queryParameter("ms")?.toLongOrNull() ?: 0L
        require(title.isNotBlank())
        val query = "$artist $title".trim()
        if (server != null) {
            val matches = runCatching { server.search(query) }.getOrDefault(emptyList())
            val isrc = info.queryParameter("isrc").orEmpty()
            val hit = matches.firstOrNull { isrc.isNotBlank() && it.isrc == isrc }
                ?: bestMatch(title, artist, ms, matches)
            if (hit != null) return Stream(server.url("stream", "id" to hit.externalId).toString())
        }
        return matches.resolve(audioKey(info.toString()), {
            bestMatch(title, artist, ms, search(YOUTUBE, query, 8))?.externalId ?: throw IOException()
        }) { video(it, download = bulk, fresh = fresh) }
    }

    fun cover(info: HttpUrl): ByteArray? {
        val art = info.queryParameter("art").orEmpty()
        val provider = info.queryParameter("p").orEmpty()
        val url = when {
            provider.startsWith(SERVER) -> {
                val server = server() ?: return null
                if (provider != SERVER + server.id) return null
                val id = art.ifBlank { info.queryParameter("id").orEmpty() }
                server.url("getCoverArt", "id" to id, "size" to "640")
            }
            provider == YOUTUBE_MUSIC -> art.httpsOn("googleusercontent.com", "ytimg.com")
                ?: youtubeCover(info) ?: return null
            provider == YOUTUBE -> youtubeCover(info) ?: return null
            provider == JAMENDO -> art.httpsOn("jamendo.com") ?: return null
            provider == AUDIUS -> art.httpsOn("audius.co", "audius-content.org") ?: return null
            provider == ARCHIVE -> art.httpsOn("archive.org") ?: return null
            else -> art.httpsOn("dzcdn.net", "sndcdn.com") ?: return null
        }
        return getBytes(url)
    }

    private fun youtubeCover(info: HttpUrl): HttpUrl? =
        if (youtubeId.matches(info.queryParameter("id").orEmpty()))
                "https://i.ytimg.com/vi/${info.queryParameter("id")}/hqdefault.jpg".toHttpUrl()
        else null

    // The local APK uses only the official cross-platform Python asset. Check the release digest first.
    @Synchronized fun update(): String {
        YoutubeDL.init(context)
        val release = getJson("https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest".toHttpUrl())
        val asset = release.entriesOf("assets").single { it.str("name") == "yt-dlp" }
        val tag = release.str("tag_name")
        require(tag.matches(Regex("[0-9.]+")))
        val expected = asset.str("digest")
        require(expected.matches(Regex("sha256:[0-9a-f]{64}")))
        val url = "https://github.com/yt-dlp/yt-dlp/releases/download/$tag/yt-dlp".toHttpUrl()
        val bytes = getBytes(url, 32L * 1024 * 1024)
        check("sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes).hex() == expected)
        val dir = File(File(context.noBackupFilesDir, YoutubeDL.baseName), YoutubeDL.ytdlpDirName)
        val file = File(dir, YoutubeDL.ytdlpBin)
        check(file.isFile)
        val temp = File(dir, "yt-dlp.new")
        temp.writeBytes(bytes)
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return tag
    }
}

// Coalesce simultaneous playback/download lookups. Keep public IDs only, never signed URLs.
internal class TrackMatches {
    private val locks = Array(16) { Any() }
    private val ids = LinkedHashMap<String, String>(128, .75f, true)

    fun resolve(key: String, search: () -> String, open: (String) -> Stream): Stream {
        synchronized(locks[key.hashCode() and 15]) {
            val known = synchronized(ids) { ids[key] }
            if (known != null) {
                try { return open(known) } catch (e: Exception) {
                    if (e is InterruptedException || e is java.util.concurrent.CancellationException) throw e
                    synchronized(ids) { ids.remove(key) }
                }
            }
            val id = search()
            val stream = open(id)
            synchronized(ids) {
                ids[key] = id
                if (ids.size > 128) ids.remove(ids.keys.first())
            }
            return stream
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun DataSource.Factory.withStreamResolver(createResolver: () -> ResolvingDataSource.Resolver): DataSource.Factory =
    DataSource.Factory { ResolvingDataSource(createDataSource(), createResolver()) }

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class StreamResolver(private val music: OnlineMusic, private val downloading: Boolean = false) : ResolvingDataSource.Resolver {
    /** [played]: known from the cache only, the link is asked for when a part of the file is missing. */
    private data class Progressive(val uri: String, val key: String, val stream: Stream?, val played: Boolean = false)
    private var progressive: Progressive? = null
    private var last: Pair<String, Stream>? = null
    private var expires = 0L

    @Synchronized internal fun cacheSpec(
        dataSpec: DataSpec,
        savedKey: (String) -> String? = { null },
        retryKey: (String) -> String? = { null },
        replaceLegacy: () -> Boolean = { false },
        queueReplacement: (String) -> Unit = {},
        playedKey: (String, Long) -> String? = { _, _ -> null },
    ): DataSpec {
        val uri = dataSpec.uri.toString()
        val info = uri.onlineInfo()?.takeIf { it.encodedPath == "/track" }
        if (info == null) {
            progressive = null
            return dataSpec
        }
        val selected = progressive?.takeIf { it.uri == uri } ?: run {
            val root = audioKey(uri)
            val retry = retryKey(root)
            val saved = if (retry == null) savedKey(root) else null
            val legacy = saved == root && replaceLegacy()
            val played = if (retry == null && saved == null) playedKey(root, dataSpec.position) else null
            if (played != null) Progressive(uri, played, null, played = true)
            else if (saved != null && !legacy) Progressive(uri, saved, null)
            else {
                val stream = try {
                    load(info)
                } catch (e: IOException) {
                    if (!legacy || Thread.currentThread().isInterrupted) throw e
                    return@run Progressive(uri, root, null)
                }
                val key = renditionCacheKey(root, stream.identity)
                if (legacy) queueReplacement(root)
                Progressive(uri, if (retry != null) "$key:$retry" else key, stream)
            }
        }.also { progressive = it }
        return dataSpec.buildUpon().setKey(selected.key).build()
    }

    @Synchronized override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
        val uri = dataSpec.uri.toString()
        val info = uri.onlineInfo() ?: return dataSpec
        val selected = progressive?.takeIf { it.uri == uri && it.key == dataSpec.key }
        val stream = if (selected != null) {
            // A saved file must never fill a hole with bytes from another rendition.
            selected.stream ?: if (selected.played) rest(selected, info) else throw IOException("Saved audio is incomplete")
        } else {
            val cached = last?.takeIf { it.first == uri && System.nanoTime() < expires }?.second
            cached ?: load(info).also {
                last = uri to it
                expires = System.nanoTime() + 120_000_000_000L
            }
        }
        return dataSpec.withUri(stream.url.toUri()).withAdditionalHeaders(stream.headers)
    }

    /** The link to the same file as in the cache. The player starts anew at the same place if there is another one now. */
    private fun rest(selected: Progressive, info: HttpUrl): Stream {
        val stream = load(info)
        val key = renditionCacheKey(audioKey(selected.uri), stream.identity)
        if (selected.key != key && !selected.key.startsWith("$key:")) throw EOFException("Audio rendition changed")
        progressive = selected.copy(stream = stream)
        return stream
    }

    @Synchronized internal fun refreshRange(dataSpec: DataSpec, rejected: Boolean): DataSpec {
        val selected = progressive?.takeIf { it.key == dataSpec.key } ?: return dataSpec
        val previous = selected.stream ?: return dataSpec
        if (!previous.url.toHttpUrl().host.endsWith(".googlevideo.com")) return dataSpec
        val withinLifetime = System.nanoTime() - previous.fetchedAt < 75_000_000_000L
        val current = if (withinLifetime && (!rejected || previous.url != dataSpec.uri.toString())) previous else {
            val refreshed = try {
                load(checkNotNull(selected.uri.onlineInfo()), fresh = true)
            } catch (e: IOException) {
                if (rejected || Thread.currentThread().isInterrupted) throw e
                null
            }
            when {
                refreshed?.identity == previous.identity -> refreshed.also { progressive = selected.copy(stream = it) }
                rejected -> throw EOFException("Audio rendition changed")
                else -> previous
            }
        }
        return dataSpec.withUri(current.url.toUri()).withAdditionalHeaders(current.headers)
    }

    // Keep signed media and server credentials out of CacheDataSource redirect metadata.
    @Synchronized override fun resolveReportedUri(uri: Uri): Uri =
        progressive?.takeIf { it.stream != null }?.uri?.toUri() ?: uri

    private fun load(info: HttpUrl, fresh: Boolean = false): Stream = try {
        music.stream(info, downloading, fresh)
    } catch (e: Exception) {
        throw IOException("Stream unavailable", e)
    }
}
