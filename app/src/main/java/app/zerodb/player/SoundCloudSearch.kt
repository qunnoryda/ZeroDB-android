package app.zerodb.player

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

private val soundCloudClientId = Regex("[A-Za-z0-9]{32}")
private val soundCloudSearchUrl = "https://api-v2.soundcloud.com/search/tracks".toHttpUrl()
private val soundCloudSearchHttp = musicHttp.newBuilder().callTimeout(1800, TimeUnit.MILLISECONDS).build()

internal fun cachedSoundCloudSearchClient(extractorCache: File): String? = try {
    val file = File(extractorCache, "soundcloud/client_id.json")
    if (file.length() in 1L..4096L) parseSoundCloudSearchClient(file.readText()) else null
} catch (_: SerializationException) {
    null
} catch (_: IOException) {
    null
}

internal fun searchSoundCloud(query: String, limit: Int, clientId: String,
                              network: SearchNetwork): List<Track> = try {
    val url = soundCloudSearchUrl.newBuilder().addQueryParameter("q", query)
        .addQueryParameter("limit", limit.toString()).addQueryParameter("client_id", clientId).build()
    val request = Request.Builder().url(url).header("Origin", "https://soundcloud.com").build()
    soundCloudSearchHttp.newCall(request).readResponse(network) { response ->
        if (!response.isSuccessful || response.body.source().request(2_097_153L)) throw IOException()
        val json = Json.parseToJsonElement(response.body.string()) as? JsonObject ?: throw IOException()
        parseSoundCloudSearch(json, limit)
    }
} catch (_: SerializationException) {
    emptyList()
} catch (_: IOException) {
    network.ensureActive()
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
    emptyList()
}

// yt-dlp already caches the public web client identifier when it performs a search.
internal fun parseSoundCloudSearchClient(raw: String): String? {
    val root = Json.parseToJsonElement(raw)
    val id = when (root) {
        is JsonObject -> root.str("data")
        is JsonPrimitive -> root.contentOrNull.orEmpty()
        else -> ""
    }
    return id.takeIf(soundCloudClientId::matches)
}

internal fun parseSoundCloudSearch(root: JsonObject, limit: Int): List<Track> =
    root.entriesOf("collection").asSequence().mapNotNull { item ->
        if (item.str("kind") != "track" || item.str("sharing") == "private" ||
            item.str("policy") == "BLOCK" || item.str("streamable") == "false") return@mapNotNull null
        val id = soundPage(item.str("permalink_url")) ?: return@mapNotNull null
        val label = item.str("title").takeIf(String::isNotBlank) ?: return@mapNotNull null
        val user = item.obj("user")
        val artist = item.obj("publisher_metadata").str("artist").ifBlank {
            if (" - " in label) label.substringBefore(" - ") else user.str("username")
        }
        val art = item.str("artwork_url").httpsOn("sndcdn.com") ?: user.str("avatar_url").httpsOn("sndcdn.com")
        val duration = item.str("duration").toLongOrNull()?.coerceAtLeast(0) ?: 0L
        networkTrack(SOUND, id, label, artist, duration, art = art?.toString().orEmpty())
    }.distinctBy { it.externalId }.take(limit).toList()
