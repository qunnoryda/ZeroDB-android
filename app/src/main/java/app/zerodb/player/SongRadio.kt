package app.zerodb.player

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** Tracks alike to one song, the closest first. They come from the radio of YouTube Music and play from there as well. */
internal object SongRadio {
    private val requests = Semaphore(4)
    private val songs = SearchCache<SongKey, String>(300, TimeUnit.HOURS.toNanos(24))
    private val radios = SearchCache<String, List<Track>>(60, TimeUnit.HOURS.toNanos(6))

    /** Empty if YouTube Music does not know the song. Throws an IOException if it does not answer. */
    suspend fun around(song: Track): List<Track> {
        val key = songKey(song.title, song.artist)
        val id = synchronized(songs) { songs[key] } ?: requests.withPermit {
            // A video of the collection may be anything: the radio of the song itself is better.
            val artist = mainArtist(song.artist)
            val found = runNetworkSearch { AdditionalCatalogs.search(YOUTUBE_MUSIC, "$artist ${song.title}".trim(), 5, "", it) }
            bestMatch(song.title, artist, song.duration, found)?.externalId
                ?: song.externalId.takeIf { song.provider == YOUTUBE || song.provider == YOUTUBE_MUSIC }.orEmpty()
        }.also { synchronized(songs) { songs[key] = it } }
        if (!youtubeId.matches(id)) return emptyList()
        synchronized(radios) { radios[id] }?.let { return it }
        val tracks = requests.withPermit { runNetworkSearch { load(id, it) } }
            .filterNot { it.externalId == id || songKey(it.title, it.artist) == key }
        synchronized(radios) { radios[id] = tracks }
        return tracks
    }

    private fun load(id: String, network: SearchNetwork): List<Track> {
        val body = buildJsonObject {
            putJsonObject("context") { putJsonObject("client") {
                put("clientName", "WEB_REMIX"); put("clientVersion", "1.20260706.01.00"); put("hl", "en")
            } }
            put("videoId", id)
            put("playlistId", "RDAMVM$id")
            put("isAudioOnly", true)
        }
        val request = Request.Builder().url("https://music.youtube.com/youtubei/v1/next?prettyPrint=false")
            .header("Origin", "https://music.youtube.com")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        return parseSongRadio(Json.parseToJsonElement(checkNotNull(fetchPublicBody(request, network = network))))
    }
}

internal fun parseSongRadio(root: JsonElement): List<Track> {
    fun rows(json: JsonElement): Sequence<JsonObject> = when (json) {
        is JsonObject -> json.asSequence().flatMap { (key, value) ->
            if (key == "playlistPanelVideoRenderer" && value is JsonObject) sequenceOf(value) else rows(value)
        }
        is JsonArray -> json.asSequence().flatMap(::rows)
        else -> emptySequence()
    }
    fun JsonObject.text(name: String) = obj(name).entriesOf("runs").joinToString("") { it.str("text") }.trim()
    fun JsonObject.isAlbum() = obj("navigationEndpoint").obj("browseEndpoint")
        .obj("browseEndpointContextSupportedConfigs").obj("browseEndpointContextMusicConfig").str("pageType") ==
        "MUSIC_PAGE_TYPE_ALBUM"
    return rows(root).mapNotNull { row ->
        val id = row.str("videoId").takeIf(youtubeId::matches) ?: return@mapNotNull null
        val title = row.text("title").ifEmpty { return@mapNotNull null }
        val line = row.obj("longBylineText").entriesOf("runs")
        // "A, B & C", then the album and the year after dots. The main artist has to stay apart from the others.
        val artist = line.takeWhile { it.str("text").trim() != "•" }.map { it.str("text") }
            .filterNot { it.trim() in setOf(",", "&", "") }.joinToString(", ") { it.trim() }
        if (artist.isEmpty()) return@mapNotNull null
        networkTrack(YOUTUBE_MUSIC, id, title, artist, parseCatalogDuration(row.text("lengthText")),
            line.firstOrNull { it.isAlbum() }?.str("text").orEmpty(),
            row.obj("thumbnail").entriesOf("thumbnails").lastOrNull()?.str("url").orEmpty())
    }.distinctBy { it.externalId }.toList()
}
