package app.zerodb.player

import android.content.Context
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.math.abs

const val LYRICS_OFFSET_LIMIT_MS = 60_000L
const val LYRICS_OFFSET_STEP_MS = 500L
const val LYRICS_SOURCE_LRCLIB = "LRCLIB"

private const val MAX_LRC_MINUTES = 100_000L
private const val LRCLIB_HOST = "lrclib.net"
private const val LRCLIB_USER_AGENT = "ZeroDB-Android/0.6 (https://github.com/qunnoryda/ZeroDB-android)"

/** [words] are empty when only the start of the line is known. */
data class LrcLine(val timeMs: Long, val text: String, val words: List<LrcWord> = emptyList())

data class TrackLyrics(
    val plain: String?,
    val synced: List<LrcLine>,
    val syncedRaw: String? = null,
    val instrumental: Boolean = false,
    val source: String = LYRICS_SOURCE_LRCLIB,
    /** Length of the recording this text was made for; 0 when unknown. */
    val lengthMs: Long = 0L,
) {
    val hasSynced: Boolean get() = synced.any { it.text.isNotBlank() }
    val hasWords: Boolean get() = synced.haveWords()
    val hasPlain: Boolean get() = !plain.isNullOrBlank()
    val hasContent: Boolean get() = hasSynced || hasPlain || instrumental
}

fun clampLyricsOffset(offsetMs: Long): Long =
    offsetMs.coerceIn(-LYRICS_OFFSET_LIMIT_MS, LYRICS_OFFSET_LIMIT_MS)

fun parseLrc(text: String): List<LrcLine> {
    val cleaned = text.removePrefix("\uFEFF")
    val out = ArrayList<LrcLine>()
    for (rawLine in cleaned.lineSequence()) {
        var rest = rawLine.trimStart()
        val stamps = ArrayList<Long>(2)
        while (rest.startsWith('[')) {
            val end = rest.indexOf(']')
            if (end <= 0) break
            parseLrcTimestamp(rest.substring(1, end))?.let(stamps::add)
            rest = rest.substring(end + 1)
        }
        if (stamps.isEmpty()) continue
        val (content, words) = parseLrcWords(rest.trim(), stamps.first())
        for (ms in stamps) {
            // A repeated line takes its words along.
            val shift = ms - stamps.first()
            out.add(LrcLine(ms, content, if (shift == 0L) words else words.map {
                it.copy(startMs = (it.startMs + shift).coerceAtLeast(0L), endMs = it.endMs?.let { end -> (end + shift).coerceAtLeast(0L) })
            }))
        }
    }
    out.sortBy { it.timeMs }
    return out
}

internal fun parseLrcTimestamp(tag: String): Long? {
    val colon = tag.indexOf(':')
    if (colon <= 0 || colon != tag.lastIndexOf(':')) return null
    val minutes = tag.substring(0, colon).toLongOrNull() ?: return null
    if (minutes !in 0..MAX_LRC_MINUTES) return null
    val secPart = tag.substring(colon + 1)
    val dot = secPart.indexOf('.')
    val wholeSec: Long
    val millis: Long
    if (dot < 0) {
        wholeSec = secPart.toLongOrNull() ?: return null
        millis = 0L
    } else {
        wholeSec = secPart.substring(0, dot).toLongOrNull() ?: return null
        val frac = secPart.substring(dot + 1)
        if (frac.isEmpty() || frac.length > 3 || !frac.all(Char::isDigit)) return null
        millis = when (frac.length) {
            1 -> frac.toLong() * 100L
            2 -> frac.toLong() * 10L
            else -> frac.toLong()
        }
    }
    if (wholeSec !in 0..59) return null
    return minutes * 60_000L + wholeSec * 1_000L + millis
}

internal fun normalizeLyricTitle(value: String): String = buildString(value.length) {
    var needSpace = false
    for (ch in value.lowercase()) {
        if (ch.isLetterOrDigit()) {
            if (needSpace && isNotEmpty()) append(' ')
            append(ch)
            needSpace = false
        } else {
            needSpace = true
        }
    }
}

fun parseLrclibRecord(json: String): TrackLyrics? =
    (Json.parseToJsonElement(json) as? JsonObject)?.toTrackLyrics()

/** The same song within this difference is the same recording. */
internal const val SAME_RECORDING_MS = 2_000L

/**
 * The best record of a search. Among records of the same recording one timed by word wins, then one timed by line;
 * [artist] is checked when known, so that a namesake of the song is not taken.
 */
fun pickLrclibSearch(json: String, title: String, durationMs: Long, artist: String = ""): TrackLyrics? {
    val array = Json.parseToJsonElement(json) as? JsonArray ?: return null
    val wantTitle = normalizeLyricTitle(title)
    val wantArtist = normalizeLyricTitle(artist)
    class Hit(val record: JsonObject, val away: Long) {
        val recording = if (away <= SAME_RECORDING_MS) 0L else away
        val detail = when {
            record.hasWordSync() -> 0
            record.str("syncedLyrics").isNotBlank() -> 1
            else -> 2
        }
    }
    return array.filterIsInstance<JsonObject>().filter { record ->
        val gotArtist = normalizeLyricTitle(record.str("artistName"))
        normalizeLyricTitle(record.str("trackName")) == wantTitle &&
            (wantArtist.isEmpty() || gotArtist.isNotEmpty() && (wantArtist in gotArtist || gotArtist in wantArtist)) &&
            (record.str("syncedLyrics").isNotBlank() || record.str("plainLyrics").isNotBlank())
    }.map { record ->
        val length = record.durationMs()
        Hit(record, if (durationMs <= 0) 0L else if (length > 0) abs(length - durationMs) else Long.MAX_VALUE)
    }.sortedWith(compareBy(Hit::recording, Hit::detail, Hit::away)).firstNotNullOfOrNull { it.record.toTrackLyrics() }
}

private fun JsonObject.hasWordSync() = (get("hasWordSync") as? JsonPrimitive)?.booleanOrNull == true

private fun JsonObject.toTrackLyrics(): TrackLyrics? {
    // Words come only in the Lyricsfile.
    val words = if (hasWordSync()) parseLyricsfile(str("lyricsfile")) else null
    val syncedRaw = words?.toLrc() ?: str("syncedLyrics").trim().ifEmpty { null }
    return TrackLyrics(
        plain = str("plainLyrics").trim().ifEmpty { null },
        synced = words ?: syncedRaw?.let(::parseLrc).orEmpty(),
        syncedRaw = syncedRaw,
        instrumental = (get("instrumental") as? JsonPrimitive)?.booleanOrNull == true,
        source = LYRICS_SOURCE_LRCLIB,
        lengthMs = durationMs(),
    ).takeIf { it.hasContent }
}

internal fun lrclibGetUrl(title: String, artist: String, album: String, durationMs: Long): HttpUrl {
    val builder = HttpUrl.Builder()
        .scheme("https")
        .host(LRCLIB_HOST)
        .addPathSegments("api/get")
        .addQueryParameter("track_name", title)
        .addQueryParameter("artist_name", artist)
    if (album.isNotBlank()) builder.addQueryParameter("album_name", album)
    if (durationMs > 0) builder.addQueryParameter("duration", ((durationMs + 500L) / 1000L).toString())
    return builder.build()
}

internal fun lrclibSearchUrl(title: String, artist: String): HttpUrl =
    HttpUrl.Builder()
        .scheme("https")
        .host(LRCLIB_HOST)
        .addPathSegments("api/search")
        .addQueryParameter("track_name", title)
        .addQueryParameter("artist_name", artist)
        .build()

private fun lrclibRequest(url: HttpUrl, network: SearchNetwork?): String? {
    val req = Request.Builder().url(url).header("User-Agent", LRCLIB_USER_AGENT).build()
    return fetchPublicBody(req, missingIsEmpty = true, network = network)
}

internal fun fetchLrclib(title: String, artist: String, album: String, durationMs: Long, network: SearchNetwork?): TrackLyrics? {
    val cleanTitle = title.trim()
    val cleanArtist = artist.trim()
    if (cleanTitle.isEmpty()) return null
    val exact = if (cleanArtist.isEmpty()) null
        else lrclibRequest(lrclibGetUrl(cleanTitle, cleanArtist, album.trim(), durationMs), network)?.let(::parseLrclibRecord)
    if (exact?.hasWords == true) return exact
    val found = try {
        lrclibRequest(lrclibSearchUrl(cleanTitle, cleanArtist), network)
            ?.let { pickLrclibSearch(it, cleanTitle, durationMs, cleanArtist) }
    } catch (e: IOException) {
        // The exact record is good enough without the search for its version with words.
        if (exact == null) throw e
        null
    }
    if (exact == null || found == null) return found ?: exact
    val better = found.hasWords || found.hasSynced && !exact.hasSynced
    return if (better && found.fits(durationMs)) found else exact
}

internal fun lyricsTrackKey(title: String, artist: String, durationMs: Long): String {
    val raw = "${normalizeLyricTitle(title)}|${normalizeLyricTitle(artist)}|${durationMs / 1000L}"
    return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).hex().take(24)
}

/** Texts saved by an older version were searched without words and are asked for again once. */
private const val SAVED_LYRICS_VERSION = "2"

internal fun encodeSavedLyrics(lyrics: TrackLyrics, current: Boolean): String = buildJsonObject {
    lyrics.plain?.let { put("plain", it) }
    lyrics.syncedRaw?.let { put("synced", it) }
    put("instrumental", lyrics.instrumental)
    put("source", lyrics.source)
    if (current) put("version", SAVED_LYRICS_VERSION)
}.toString()

internal fun decodeSavedLyrics(text: String): LyricsStore.Saved? {
    val obj = Json.parseToJsonElement(text).jsonObject
    val syncedRaw = obj.str("synced").ifEmpty { null }
    val lyrics = TrackLyrics(
        plain = obj.str("plain").ifEmpty { null },
        synced = syncedRaw?.let(::parseLrc).orEmpty(),
        syncedRaw = syncedRaw,
        instrumental = (obj["instrumental"] as? JsonPrimitive)?.booleanOrNull == true,
        source = obj.str("source").ifEmpty { LYRICS_SOURCE_LRCLIB },
    )
    return if (lyrics.hasContent) LyricsStore.Saved(lyrics, obj.str("version") == SAVED_LYRICS_VERSION) else null
}

internal object LyricsStore {
    private const val PREFS = "lyrics_offsets"

    private fun cacheFile(context: Context, key: String): File {
        val dir = File(context.cacheDir, "lyrics")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "$key.json")
    }

    /** A saved text; [current] is false when it has to be asked for once more. */
    class Saved(val lyrics: TrackLyrics, val current: Boolean)

    fun readCache(context: Context, key: String): Saved? {
        val file = cacheFile(context, key)
        if (!file.isFile) return null
        return try {
            decodeSavedLyrics(file.readText())
        } catch (_: Exception) {
            null
        }
    }

    fun writeCache(context: Context, key: String, lyrics: TrackLyrics, current: Boolean) {
        try {
            cacheFile(context, key).writeText(encodeSavedLyrics(lyrics, current))
        } catch (_: Exception) {
        }
    }

    fun readOffset(context: Context, key: String): Long =
        clampLyricsOffset(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(key, 0L))

    fun writeOffset(context: Context, key: String, offsetMs: Long): Long {
        val clamped = clampLyricsOffset(offsetMs)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(key, clamped).apply()
        return clamped
    }

    private fun choices(context: Context) = context.getSharedPreferences("lyrics_choices", Context.MODE_PRIVATE)

    fun source(context: Context, key: String): LyricsSource {
        val value = choices(context).getString("source:$key", null)
        return LyricsSource.entries.firstOrNull { it.name == value } ?: LyricsSource.Auto
    }

    fun select(context: Context, key: String, source: LyricsSource) {
        choices(context).edit().putString("source:$key", source.name).apply()
    }

    fun custom(context: Context, key: String): String = choices(context).getString("custom:$key", "").orEmpty()

    fun saveCustom(context: Context, key: String, value: String?) {
        val edit = choices(context).edit()
        if (value == null) edit.remove("custom:$key").putString("source:$key", LyricsSource.Auto.name)
        else edit.putString("custom:$key", value).putString("source:$key", LyricsSource.Custom.name)
        edit.apply()
    }
}
