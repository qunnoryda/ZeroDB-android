package app.zerodb.player

import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

const val YOUTUBE = "adapter:zerodb-ytdlp/youtube"
const val SOUND = "adapter:zerodb-ytdlp/soundcloud"
const val DEEZER = "adapter:zerodb-ytdlp/deezer"
const val SERVER = "opensubsonic:"

internal fun JsonObject.str(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun JsonObject.obj(name: String) = get(name) as? JsonObject ?: JsonObject(emptyMap())
internal fun JsonObject.entriesOf(name: String) =
    (get(name) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
internal fun JsonObject.durationMs() = (str("duration").toDoubleOrNull()?.times(1000))?.toLong() ?: 0L
internal fun ByteArray.hex() = toHexString()

internal val musicHttp = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS)
    .callTimeout(30, TimeUnit.SECONDS).followSslRedirects(false).build()

internal fun getBytes(url: HttpUrl, limit: Long = 8_388_608, network: SearchNetwork? = null): ByteArray {
    require(url.isHttps)
    return musicHttp.newCall(Request.Builder().url(url).build()).readResponse(network) {
        if (!it.isSuccessful || it.body.source().request(limit + 1)) throw IOException("${url.host}: HTTP ${it.code}")
        it.body.bytes()
    }
}

internal fun getJson(url: HttpUrl, network: SearchNetwork? = null) =
    Json.parseToJsonElement(getBytes(url, network = network).decodeToString()).jsonObject

// The media ID contains public catalogue identifiers only. Signed URLs live in the data source.
fun networkTrack(provider: String, id: String, title: String, artist: String, duration: Long,
                 album: String = "", art: String = "", isrc: String = ""): Track {
    val url = HttpUrl.Builder().scheme("https").host("media.zerodb.invalid")
        .addPathSegment(if (provider == SOUND && soundPage(id) != null) "track.m3u8" else "track")
        .addQueryParameter("p", provider).addQueryParameter("id", id)
        .addQueryParameter("title", title).addQueryParameter("artist", artist)
        .addQueryParameter("ms", duration.toString()).addQueryParameter("art", art)
        .addQueryParameter("isrc", isrc).build()
    return Track(url.toString(), title, artist, album, 0, 0, 0, duration, provider, id, isrc)
}

internal fun String.isOnlineMediaId() = startsWith("https://media.zerodb.invalid/")

fun String.onlineInfo(): HttpUrl? = if (isOnlineMediaId()) toHttpUrlOrNull() else null

fun SyncRow.onlineTrack() = networkTrack(text("provider"), text("external_id"), text("title"),
    text("artist"), number("duration_ms"), text("album"), isrc = text("isrc"))

class MusicServer(val address: String, val username: String, private val password: String, val id: String) {
    private val base = address.trimEnd('/').toHttpUrl()
    init {
        require(base.isHttps && base.username.isEmpty() && base.password.isEmpty() &&
            base.query == null && base.fragment == null && username.isNotBlank() && password.isNotEmpty())
        require(id.matches(Regex("[A-Za-z0-9_-]{1,64}")))
    }

    fun encode() = buildJsonObject {
        put("url", address); put("user", username); put("password", password); put("id", id)
    }.toString()

    fun url(method: String, vararg args: Pair<String, String>): HttpUrl {
        val salt = UUID.randomUUID().toString().replace("-", "")
        val token = MessageDigest.getInstance("MD5").digest((password + salt).toByteArray()).hex()
        val builder = base.newBuilder().addPathSegment("rest").addPathSegment("$method.view")
        for ((key, value) in listOf("u" to username, "t" to token, "s" to salt,
            "v" to "1.16.1", "c" to "ZeroDB", "f" to "json") + args) builder.addQueryParameter(key, value)
        return builder.build()
    }

    private fun response(json: JsonObject): JsonObject {
        val body = json.obj("subsonic-response")
        if (body.str("status") != "ok") throw IOException()
        return body
    }

    fun ping() { response(getJson(url("ping"))) }

    fun search(query: String) = search(query, null)

    internal fun search(query: String, network: SearchNetwork?) = songs(getJson(url("search3", "query" to query,
        "songCount" to "40", "albumCount" to "0", "artistCount" to "0"), network))

    fun songs(json: JsonObject) = response(json).obj("searchResult3").entriesOf("song").mapNotNull { song ->
        if (song.str("id").isBlank() || song.str("title").isBlank()) return@mapNotNull null
        networkTrack(SERVER + id, song.str("id"), song.str("title"), song.str("artist"),
            song.durationMs(), song.str("album"), song.str("coverArt"), song.str("isrc"))
    }

    companion object {
        fun decode(raw: String): MusicServer {
            val json = Json.parseToJsonElement(raw).jsonObject
            return MusicServer(json.str("url"), json.str("user"), json.str("password"), json.str("id"))
        }
    }
}

data class Release(val id: String, val title: String, val artist: String, val cover: String,
                   val playlist: Boolean, val kind: String = "album", val date: String = "") {
    val uri get() = networkTrack(DEEZER, id, title, artist, 0, art = cover).uri
}

object Deezer {
    private const val ROOT = "https://api.deezer.com"
    internal fun matchImportTrack(entry: PlaylistEntry): Track? {
        val url = "$ROOT/search/track".toHttpUrl().newBuilder()
            .addQueryParameter("q", "${entry.artist} ${entry.title}".trim()).addQueryParameter("limit", "10").build()
        return matchImportTrack(entry, getJson(url))
    }

    internal fun matchImportTrack(entry: PlaylistEntry, results: JsonObject): Track? {
        check("error" !in results)
        val candidates = results.entriesOf("data").mapNotNull { song ->
            val id = song.str("id").takeIf { (it.toLongOrNull() ?: 0) > 0 } ?: return@mapNotNull null
            networkTrack(DEEZER, id, song.str("title"), song.obj("artist").str("name"), song.durationMs(),
                song.obj("album").str("title"), song.obj("album").str("cover_medium"))
        }
        return bestMatch(entry.title, entry.artist, entry.durationMs, candidates)
    }

    fun search(query: String, playlist: Boolean): List<Release> = search(query, playlist, null)

    internal fun search(query: String, playlist: Boolean, network: SearchNetwork?): List<Release> {
        val kind = if (playlist) "playlist" else "album"
        return releases(getJson("$ROOT/search/$kind".toHttpUrl().newBuilder()
            .addQueryParameter("q", query).addQueryParameter("limit","30").build(), network), playlist)
    }

    fun releases(json: JsonObject, playlist: Boolean): List<Release> {
        check("error" !in json)
        return json.entriesOf("data").mapNotNull {
            if (it.str("id").toLongOrNull() == null || it.str("title").isBlank()) return@mapNotNull null
            Release(it.str("id"), it.str("title"), it.obj(if (playlist) "user" else "artist").str("name"),
                it.str(if (playlist) "picture_medium" else "cover_medium"), playlist,
                it.str("record_type").ifBlank { "album" }, it.str("release_date"))
        }
    }

    internal fun recentReleases(artist: String): List<Release> {
        val search = "$ROOT/search/artist".toHttpUrl().newBuilder()
            .addQueryParameter("q", artist).addQueryParameter("limit", "10").build()
        val results = getJson(search)
        check("error" !in results)
        val key = trackKey("", artist)
        val match = results.entriesOf("data").firstOrNull { trackKey("", it.str("name")) == key }
            ?: return emptyList()
        val id = match.str("id").toLongOrNull() ?: return emptyList()
        val name = match.str("name")
        val albums = getJson("$ROOT/artist/$id/albums?limit=50".toHttpUrl())
        return releases(albums, false).map { it.copy(artist = name) }
    }

    fun tracks(release: Release): List<Track> {
        val kind = if (release.playlist) "playlist" else "album"
        val id = release.id.toLong()
        val rows = mutableListOf<Track>()
        var index = 0
        do {
            val page = getJson("$ROOT/$kind/$id/tracks?limit=100&index=$index".toHttpUrl())
            check("error" !in page)
            val items = page.entriesOf("data")
            if (items.isEmpty()) break
            for (song in items) {
                if (song.str("id").toLongOrNull() == null) continue
                rows += networkTrack(DEEZER, song.str("id"), song.str("title"), song.obj("artist").str("name"),
                    song.durationMs(), if (release.playlist) song.obj("album").str("title") else release.title,
                    song.obj("album").str("cover_medium").ifBlank { release.cover }, song.str("isrc"))
            }
            index += items.size
        } while (page.str("next").isNotBlank() && index < 10000)
        return rows
    }
}

fun bestMatch(title: String, artist: String, duration: Long, tracks: List<Track>): Track? {
    fun words(s: String) = s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotBlank() }.toSet()
    val name = words(title)
    val author = words(artist)
    if (name.isEmpty()) return null
    return tracks.filter {
        val all = words(it.title + " " + it.artist)
        all.containsAll(name) && (author.isEmpty() || author.any(all::contains)) &&
            (duration <= 0 || it.duration <= 0 || kotlin.math.abs(duration - it.duration) <= 15000) &&
            setOf("live", "remix", "cover", "karaoke", "sped", "slowed").none { word ->
                word in all && word !in name && word !in author
            }
    }.minByOrNull { kotlin.math.abs(it.duration - duration) }
}
