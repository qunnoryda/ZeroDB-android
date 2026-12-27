package app.zerodb.player

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.IOException

/** Catalogs with covers of songs, in the order of asking: MusicBrainz is slow and often busy, Genius knows no lengths. */
internal enum class CoverCatalog(val requests: Int, val perMs: Long) {
    Deezer(20, 5_000), ITunes(18, 60_000), MusicBrainz(1, 1_100), Genius(1, 1_000),
}

private const val DEEZER_API = "https://api.deezer.com"
/** MusicBrainz and Genius turn away programs that do not say who they are. */
internal const val APP_AGENT = "ZeroDB-Android/0.6 (personal music player)"
private const val BUSY_RETRIES = 4

internal fun albumArt(row: JsonObject): HttpUrl? {
    val album = row.obj("album")
    return listOf("cover_big", "cover_medium", "cover").firstNotNullOfOrNull { album.str(it).httpsOn("dzcdn.net") }
}

internal fun deezerCover(root: JsonObject, song: SongName): HttpUrl? =
    surest(song, root.entriesOf("data").mapNotNull { row -> albumArt(row)?.let { row to it } }) { (row, _) ->
        SongName(row.str("title"), row.obj("artist").str("name"), (row.str("duration").toLongOrNull() ?: 0) * 1000, row.str("isrc"))
    }?.second

internal fun itunesCover(root: JsonObject, song: SongName): HttpUrl? =
    surest(song, root.entriesOf("results").mapNotNull { row ->
        row.str("artworkUrl100").replace("100x100bb", "600x600bb").httpsOn("mzstatic.com")?.let { row to it }
    }) { (row, _) ->
        SongName(row.str("trackName"), row.str("artistName"), row.str("trackTimeMillis").toLongOrNull() ?: 0)
    }?.second

/** The release whose cover the archive is asked for. */
internal fun musicBrainzRelease(root: JsonObject, song: SongName): String? =
    surest(song, root.entriesOf("recordings")) { row ->
        SongName(row.str("title"), row.entriesOf("artist-credit").joinToString("") { it.str("name") + it.str("joinphrase") },
            row.str("length").toLongOrNull() ?: 0)
    }?.entriesOf("releases")?.firstOrNull()?.str("id")?.takeIf { it.matches(Regex("[0-9a-f-]{36}")) }

internal fun geniusCover(root: JsonObject, song: SongName): HttpUrl? =
    surest(song, root.obj("response").entriesOf("sections").flatMap { it.entriesOf("hits") }.map { it.obj("result") }
        .mapNotNull { row ->
            // Songs without a cover have a stub from another host or the photo of the artist.
            row.str("song_art_image_url").takeIf { it != row.obj("primary_artist").str("image_url") }
                ?.httpsOn("images.genius.com")?.let { row to it }
        }) { (row, _) -> SongName(row.str("title"), row.obj("primary_artist").str("name")) }?.second

private fun phrase(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

/** The image in Deezer, null if the song is not there. */
internal fun askDeezer(song: SongName): ByteArray? {
    val url = "$DEEZER_API/search".toHttpUrl().newBuilder()
        .addQueryParameter("q", "${song.artist} ${song.title}".take(200)).addQueryParameter("limit", "10").build()
    val answer = getJson(url)
    // Over the limit Deezer answers with an error and the code 200.
    if ("error" in answer) throw IOException("Deezer refused")
    return deezerCover(answer, song)?.let(::getBytes)
}

/** By a number of Deezer or by "isrc:…". */
internal fun askDeezerExactly(id: String): ByteArray? = albumArt(getJson("$DEEZER_API/track/$id".toHttpUrl()))?.let(::getBytes)

private suspend fun ask(catalog: CoverCatalog, song: SongName): ByteArray? {
    val words = "${song.artist} ${song.title}".take(200)
    return when (catalog) {
        CoverCatalog.Deezer -> askDeezer(song)
        CoverCatalog.ITunes -> itunesCover(getJson("https://itunes.apple.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("term", words).addQueryParameter("entity", "song").addQueryParameter("media", "music")
            .addQueryParameter("limit", "10").build()), song)?.let(::getBytes)
        CoverCatalog.MusicBrainz -> askMusicBrainz(song)
        CoverCatalog.Genius -> {
            val request = Request.Builder().header("User-Agent", APP_AGENT)
                .url("https://genius.com/api/search/song".toHttpUrl().newBuilder()
                    .addQueryParameter("q", words).addQueryParameter("per_page", "5").build()).build()
            fetchPublicBody(request)?.let { geniusCover(Json.parseToJsonElement(it).jsonObject, song) }?.let(::getBytes)
        }
    }
}

private suspend fun askMusicBrainz(song: SongName): ByteArray? {
    val query = buildString {
        append("recording:${phrase(song.title)} AND artist:${phrase(song.artist)}")
        if (song.durationMs > 0) append(" AND dur:[${(song.durationMs - 10_000).coerceAtLeast(0)} TO ${song.durationMs + 10_000}]")
    }
    val request = Request.Builder().header("User-Agent", APP_AGENT)
        .url("https://musicbrainz.org/ws/2/recording".toHttpUrl().newBuilder().addQueryParameter("query", query)
            .addQueryParameter("fmt", "json").addQueryParameter("limit", "10").build()).build()
    var tries = 0
    var body: String? = null
    while (body == null) {
        body = try {
            fetchPublicBody(request)
        } catch (busy: IOException) {
            // It turns away a part of the requests and asks to come back in a second.
            if (++tries == BUSY_RETRIES || busy.message?.endsWith("503") != true) throw busy
            delay(1_500)
            null
        }
    }
    val release = musicBrainzRelease(Json.parseToJsonElement(body).jsonObject, song) ?: return null
    val image = Request.Builder().url("https://coverartarchive.org/release/$release/front-500".toHttpUrl()).build()
    return musicHttp.newCall(image).readResponse(null) { response ->
        when {
            response.code == 404 -> null
            !response.isSuccessful || response.body.source().request(8 * MIB + 1) -> throw IOException("No cover: ${response.code}")
            else -> response.body.bytes()
        }
    }
}

/** An answer of the catalogs; not [complete] when one that could have the cover did not answer. */
internal class FoundCover(val image: ByteArray?, val complete: Boolean)

/** Goes through the names of the song and, for each of them, through the catalogs, until one has the cover. */
internal suspend fun findCover(song: SongName, ask: suspend (CoverCatalog, SongName) -> ByteArray?): FoundCover {
    val silent = mutableSetOf<CoverCatalog>()
    for (variant in song.variants()) for (catalog in CoverCatalog.entries) {
        if (catalog in silent) continue
        try {
            ask(catalog, variant)?.let { return FoundCover(it, true) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            silent += catalog
        }
    }
    return FoundCover(null, silent.isEmpty())
}

/** Asks one after another within the limits of the catalogs. One that fails is left alone for a while. */
internal class CoverCatalogs(private val clock: () -> Long = android.os.SystemClock::elapsedRealtime) {
    private val asked = CoverCatalog.entries.associateWith { ArrayDeque<Long>() }
    private val restUntil = HashMap<CoverCatalog, Long>()

    suspend fun find(song: SongName, valid: (ByteArray?) -> ByteArray?): FoundCover = findCover(song) { catalog, variant ->
        if ((restUntil[catalog] ?: 0) > clock()) throw IOException("$catalog rests")
        val times = asked.getValue(catalog)
        if (times.size == catalog.requests) delay(times.removeFirst() + catalog.perMs - clock())
        times += clock()
        try {
            valid(ask(catalog, variant)).also { if (it != null) Log.i(LOG, "Found by $catalog") }
        } catch (failure: Exception) {
            if (failure !is CancellationException) {
                Log.i(LOG, "$catalog did not answer: ${failure.message}")
                restUntil[catalog] = clock() + REST_MS
            }
            throw failure
        }
    }

    private companion object {
        const val REST_MS = 60_000L
        const val LOG = "ZeroDBCovers"
    }
}
