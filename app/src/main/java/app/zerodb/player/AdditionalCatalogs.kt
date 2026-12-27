package app.zerodb.player

import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

internal const val YOUTUBE_MUSIC = "adapter:zerodb-ytdlp/ytmusic"
internal const val JAMENDO = "jamendo"
internal const val AUDIUS = "audius"
internal const val ARCHIVE = "internet_archive"

private val jamendoApi = "https://api.jamendo.com/v3.0/tracks/".toHttpUrl()
private val audiusApi = "https://api.audius.co/v1/tracks".toHttpUrl()
private val archiveApi = "https://archive.org/".toHttpUrl()
private val archiveId = Regex("[A-Za-z0-9_.-]{1,200}")
private val jamendoId = Regex("[0-9]{1,20}")
private val audiusId = Regex("[A-Za-z0-9]{1,64}")
internal val jamendoClientIdPattern = Regex("[A-Za-z0-9_-]{1,80}")
private val publicCatalogHttp = musicHttp.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
internal class JamendoClientIdRejected : IOException("Jamendo rejected the Client ID")

internal fun fetchPublicBody(request: Request, missingIsEmpty: Boolean = false, network: SearchNetwork? = null): String? {
    require(request.url.isHttps)
    return publicCatalogHttp.newCall(request).readResponse(network) { response ->
        if (missingIsEmpty && response.code == 404) return@readResponse null
        if (!response.isSuccessful || response.body.source().request(4_194_305L)) {
            throw IOException("${request.url.host}: HTTP ${response.code}")
        }
        response.body.string()
    }
}

private fun catalogJson(url: HttpUrl, network: SearchNetwork? = null): JsonObject {
    val body = checkNotNull(fetchPublicBody(Request.Builder().url(url).build(), network = network))
    return Json.parseToJsonElement(body) as? JsonObject ?: throw IOException("Invalid ${url.host} response")
}

internal fun String.httpsOn(vararg domains: String): HttpUrl? = toHttpUrlOrNull()?.takeIf { url ->
    url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
        domains.any { url.host == it || url.host.endsWith(".$it") }
}

internal fun supportsPinnedOffline(provider: String) = provider !in setOf(JAMENDO, AUDIUS, ARCHIVE)

internal object AdditionalCatalogs {
    fun search(provider: String, query: String, limit: Int, jamendoClientId: String,
               network: SearchNetwork?): List<Track> = when (provider) {
        YOUTUBE_MUSIC -> youtubeMusic(query, limit, network)
        JAMENDO -> parseJamendo(jamendo(jamendoClientId, "search", query, limit, network))
        AUDIUS -> parseAudius(catalogJson(audiusApi.newBuilder().addPathSegment("search")
            .addQueryParameter("query", query).addQueryParameter("limit", limit.toString())
            .addQueryParameter("app_name", "ZeroDB").build(), network))
        else -> error("Unknown catalogue")
    }

    fun stream(provider: String, id: String, jamendoClientId: String): Stream {
        val url = when (provider) {
            JAMENDO -> {
                require(jamendoId.matches(id))
                jamendo(jamendoClientId, "id", id, 1).entriesOf("results").firstOrNull { it.str("id") == id }
                    ?.str("audio")?.httpsOn("jamendo.com")
            }
            AUDIUS -> audiusApi.newBuilder().addPathSegment(id.takeIf(audiusId::matches) ?: throw IOException())
                .addPathSegment("stream").addQueryParameter("app_name", "ZeroDB").build()
            ARCHIVE -> {
                val identifier = id.substringBefore('/')
                val target = archiveFileUrl(id) ?: throw IOException()
                target.takeIf { parseArchiveTracks(identifier, archiveMetadata(identifier)).any { it.externalId == id } }
            }
            else -> null
        } ?: throw IOException("Track is unavailable from its source")
        return Stream(url.toString())
    }

    private fun jamendo(clientId: String, param: String, value: String, limit: Int,
                        network: SearchNetwork? = null): JsonObject {
        require(jamendoClientIdPattern.matches(clientId))
        val result = catalogJson(jamendoApi.newBuilder().addQueryParameter("client_id", clientId)
            .addQueryParameter("format", "json").addQueryParameter("audioformat", "mp32")
            .addQueryParameter("limit", limit.toString()).addQueryParameter(param, value).build(), network)
        checkJamendoResponse(result)
        return result
    }

    private fun archiveMetadata(identifier: String, network: SearchNetwork? = null) = catalogJson(archiveApi.newBuilder()
        .addPathSegment("metadata").addPathSegment(identifier).build(), network)

    private val archiveTracks = SearchCache<String, List<Track>>(
        capacity = 40, ttlNanos = TimeUnit.MINUTES.toNanos(2),
    )

    suspend fun searchArchive(query: String, limit: Int, onResults: (List<Track>) -> Unit): List<Track> {
        val clean = buildString {
            for (char in query) {
                if (char in "+-&|!(){}[]^\"~*?:\\/") append('\\')
                append(char)
            }
        }
        val term = "(title:\"$clean\" OR creator:\"$clean\" OR description:\"$clean\")"
        val search = archiveApi.newBuilder().addPathSegment("advancedsearch.php")
            .addQueryParameter("q", "$term AND mediatype:audio AND licenseurl:(*creativecommons.org* OR *publicdomain*)")
            .addQueryParameter("fl[]", "identifier").addQueryParameter("rows", "8").addQueryParameter("output", "json")
        val url = search.build()
        val matches = runNetworkSearch { network ->
            catalogJson(url, network).obj("response").entriesOf("docs")
                .map { it.str("identifier") }.filter(::validArchiveId).distinct()
        }
        return collectArchiveTracks(matches, limit, onResults) { id ->
            synchronized(archiveTracks) { archiveTracks[id] } ?: runNetworkSearch { network ->
                parseArchiveTracks(id, archiveMetadata(id, network), limit = 40)
            }.also { tracks ->
                synchronized(archiveTracks) { archiveTracks[id] = tracks }
            }
        }
    }

    private fun youtubeMusic(query: String, limit: Int, network: SearchNetwork?): List<Track> {
        val body = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "WEB_REMIX")
                    put("clientVersion", "1.20251201.01.00")
                    put("hl", "en")
                }
            }
            put("query", query)
            put("params", "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D")
        }
        val request = Request.Builder().url("https://music.youtube.com/youtubei/v1/search?prettyPrint=false")
            .header("Origin", "https://music.youtube.com").header("Referer", "https://music.youtube.com/")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val response = checkNotNull(fetchPublicBody(request, network = network))
        return parseYoutubeMusic(Json.parseToJsonElement(response), limit)
    }
}

internal fun checkJamendoResponse(root: JsonObject) {
    when (root.obj("headers").str("code")) {
        "0" -> return
        "5", "11" -> throw JamendoClientIdRejected()
        else -> throw IOException("Jamendo request failed")
    }
}

internal fun parseJamendo(root: JsonObject): List<Track> = root.entriesOf("results").mapNotNull { item ->
    val id = item.str("id")
    val title = item.str("name")
    if (!jamendoId.matches(id) || title.isBlank() || item.str("audio").httpsOn("jamendo.com") == null) {
        return@mapNotNull null
    }
    networkTrack(JAMENDO, id, title, item.str("artist_name"), item.durationMs(), item.str("album_name"),
        item.str("album_image").ifBlank { item.str("image") })
}

internal fun parseAudius(root: JsonObject): List<Track> = root.entriesOf("data").mapNotNull { item ->
    val id = item.str("id")
    val title = item.str("title")
    if (!audiusId.matches(id) || title.isBlank() || item.str("is_streamable") == "false" ||
        item.str("is_available") == "false" || item.str("is_unlisted") == "true" ||
        item.str("streamable") == "false" || item.str("is_stream_gated") == "true" ||
        item.obj("stream_conditions").isNotEmpty()) return@mapNotNull null
    val art = item.obj("artwork")
    networkTrack(AUDIUS, id, title, item.obj("user").str("name"), item.durationMs(),
        art = art.str("480x480").ifBlank { art.str("150x150") })
}

internal fun archiveFileUrl(id: String): HttpUrl? {
    val parts = id.split('/')
    if (parts.size < 2 || !validArchiveId(parts.first()) ||
        parts.drop(1).any { it.isBlank() || it == "." || it == ".." || '\\' in it }) return null
    val builder = archiveApi.newBuilder().addPathSegment("download")
    parts.forEach(builder::addPathSegment)
    return builder.build()
}

private fun validArchiveId(id: String) = archiveId.matches(id) && id != "." && id != ".."

internal fun parseArchiveTracks(id: String, root: JsonObject, limit: Int = Int.MAX_VALUE): List<Track> {
    val metadata = root.obj("metadata")
    val licences = when (val raw = metadata["licenseurl"]) {
        is JsonArray -> raw.filterIsInstance<JsonPrimitive>().mapNotNull { it.contentOrNull }
        is JsonPrimitive -> listOfNotNull(raw.contentOrNull)
        else -> emptyList()
    }
    val open = licences.mapNotNull { it.toHttpUrlOrNull() }.any {
        it.host in setOf("creativecommons.org", "www.creativecommons.org") &&
            it.pathSegments.firstOrNull() in setOf("licenses", "publicdomain")
    }
    if (!validArchiveId(id) || metadata.str("identifier") != id || !open) return emptyList()
    return root.entriesOf("files").sortedBy { it.str("track").substringBefore('/').toIntOrNull() ?: Int.MAX_VALUE }
        .asSequence()
        .mapNotNull { file ->
            val name = file.str("name")
            val trackId = "$id/$name"
            val format = file.str("format").lowercase()
            if (archiveFileUrl(trackId) == null || file.str("private") == "true" ||
                listOf("mp3", "flac", "ogg vorbis").none { it in format }) return@mapNotNull null
            networkTrack(ARCHIVE, trackId, file.str("title").ifBlank { name.substringAfterLast('/').substringBeforeLast('.') },
                file.str("artist").ifBlank { metadata.str("creator") }, parseCatalogDuration(file.str("length")),
                file.str("album"), "https://archive.org/services/img/$id")
        }.distinctBy { it.externalId }.take(limit).toList()
}

internal fun parseCatalogDuration(text: String): Long {
    val parts = text.trim().split(':').map { it.toDoubleOrNull()?.takeIf { n -> n.isFinite() && n >= 0 } ?: return 0L }
    if (parts.size > 3) return 0L
    return (parts.fold(0.0) { total, part -> 60 * total + part } * 1000).toLong()
}

internal fun parseYoutubeMusic(root: JsonElement, limit: Int): List<Track> {
    fun items(json: JsonElement): Sequence<JsonObject> = when (json) {
        is JsonObject -> json.asSequence().flatMap { (key, value) ->
            if (key == "musicResponsiveListItemRenderer" && value is JsonObject) sequenceOf(value) else items(value)
        }
        is JsonArray -> json.asSequence().flatMap(::items)
        else -> emptySequence()
    }
    fun pageType(run: JsonObject) = run.obj("navigationEndpoint").obj("browseEndpoint")
        .obj("browseEndpointContextSupportedConfigs").obj("browseEndpointContextMusicConfig").str("pageType")
    return items(root).mapNotNull { row ->
        val columns = row.entriesOf("flexColumns").map {
            it.obj("musicResponsiveListItemFlexColumnRenderer").obj("text").entriesOf("runs")
        }
        val titleRuns = columns.firstOrNull().orEmpty()
        val id = row.obj("playlistItemData").str("videoId").ifBlank {
            titleRuns.firstOrNull()?.obj("navigationEndpoint")?.obj("watchEndpoint")?.str("videoId").orEmpty()
        }
        val title = titleRuns.joinToString("") { it.str("text") }.trim()
        if (!youtubeId.matches(id) || title.isEmpty()) return@mapNotNull null
        val meta = columns.getOrNull(1).orEmpty()
        val artists = meta.filter { pageType(it) == "MUSIC_PAGE_TYPE_ARTIST" }.joinToString(", ") { it.str("text") }
        val album = meta.firstOrNull { pageType(it) == "MUSIC_PAGE_TYPE_ALBUM" }?.str("text").orEmpty()
        val duration = meta.asSequence().map { parseCatalogDuration(it.str("text")) }.firstOrNull { it > 0 } ?: 0L
        val art = row.obj("thumbnail").obj("musicThumbnailRenderer").obj("thumbnail")
            .entriesOf("thumbnails").lastOrNull()?.str("url").orEmpty()
        networkTrack(YOUTUBE_MUSIC, id, title, artists.ifBlank { meta.firstOrNull()?.str("text").orEmpty() },
            duration, album, art)
    }.distinctBy { it.externalId }.take(limit).toList()
}
