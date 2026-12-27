package app.zerodb.player

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.IOException
import kotlin.math.abs

internal enum class LyricsSource(val label: Int) {
    Auto(R.string.lyrics_auto), Lrclib(R.string.lyrics_lrclib), Netease(R.string.lyrics_netease),
    Ovh(R.string.lyrics_ovh), Genius(R.string.lyrics_genius), Custom(R.string.lyrics_custom),
}

internal const val CUSTOM_LYRICS_LIMIT = 40_000
private const val NETEASE = "NetEase"
/** "Pure music, enjoy": NetEase puts it in place of the lyrics of an instrumental. */
private const val NETEASE_INSTRUMENTAL = "纯音乐"
private const val OVH = "lyrics.ovh"
private const val GENIUS = "Genius"
internal const val CUSTOM_LYRICS_SOURCE = "custom"

internal fun lyricsFromText(raw: String, source: String): TrackLyrics? {
    val text = raw.replace("\r\n", "\n").trim()
    if (text.isEmpty()) return null
    val lines = parseLrc(text)
    return if (lines.isEmpty()) TrackLyrics(plain = text, synced = emptyList(), source = source)
        else TrackLyrics(plain = null, synced = lines, syncedRaw = text, source = source).takeIf { it.hasContent }
}

/** An answer of the sources; not [complete] when one that could have a better text did not answer. */
internal class FoundLyrics(val lyrics: TrackLyrics?, val complete: Boolean)

internal suspend fun fetchLyrics(source: LyricsSource, track: Track): FoundLyrics {
    if (track.title.isBlank()) return FoundLyrics(null, true)
    val ask: suspend (LyricsSource) -> TrackLyrics? = { provider -> runNetworkSearch { askSource(provider, track, it) } }
    return if (source == LyricsSource.Auto) findLyrics(track.duration, ask) else FoundLyrics(ask(source), true)
}

private fun askSource(source: LyricsSource, track: Track, network: SearchNetwork): TrackLyrics? {
    val title = track.title.trim()
    val artist = track.artist.trim()
    return when (source) {
        LyricsSource.Lrclib -> fetchLrclib(title, artist, track.album, track.duration, network)
        LyricsSource.Netease -> fetchNetease(title, artist, track.duration, network)
        LyricsSource.Ovh -> fetchOvh(title, artist, network)
        LyricsSource.Genius -> fetchGenius(title, artist, network)
        LyricsSource.Auto, LyricsSource.Custom -> null
    }
}

/**
 * LRCLIB and NetEase are asked together, because either may be the one that has words. The sources of plain text are
 * asked only when neither has any text, and "instrumental" counts only when no one has a text.
 */
internal suspend fun findLyrics(durationMs: Long, ask: suspend (LyricsSource) -> TrackLyrics?): FoundLyrics = coroutineScope {
    val lrclib = async { attempt { ask(LyricsSource.Lrclib) } }
    val netease = async { attempt { ask(LyricsSource.Netease) } }
    val answers = arrayListOf(lrclib.await())
    answers[0].getOrNull()?.takeIf { it.hasWords && it.fits(durationMs) }?.let {
        netease.cancel()
        return@coroutineScope FoundLyrics(it, true)
    }
    answers += netease.await()
    val complete = answers.all { it.isSuccess }
    chooseLyrics(answers.mapNotNull { it.getOrNull() }, durationMs)?.let { return@coroutineScope FoundLyrics(it, complete) }
    for (provider in listOf(LyricsSource.Ovh, LyricsSource.Genius)) {
        val answer = attempt { ask(provider) }
        answers += answer
        answer.getOrNull()?.takeIf { it.hasSynced || it.hasPlain }?.let { return@coroutineScope FoundLyrics(it, complete) }
    }
    if (answers.all { it.isFailure }) throw checkNotNull(answers.last().exceptionOrNull())
    FoundLyrics(answers.firstNotNullOfOrNull { answer -> answer.getOrNull()?.takeIf { it.instrumental } }, complete)
}

private suspend fun attempt(request: suspend () -> TrackLyrics?): Result<TrackLyrics?> = try {
    Result.success(request())
} catch (e: IOException) {
    currentCoroutineContext().ensureActive()
    Result.failure(e)
} catch (e: IllegalArgumentException) {
    Result.failure(e)
}

/** The text was made for a recording of the same length; an unknown length is not held against it. */
internal fun TrackLyrics.fits(durationMs: Long) =
    durationMs <= 0 || lengthMs <= 0 || abs(lengthMs - durationMs) <= SAME_RECORDING_MS

/** A text with words may end this much further from the end of the track than the best one without them. */
private const val WORDS_SLACK_MS = 5_000L

/**
 * As `choose_lyrics` on the desktop: a synced text beats a plain one, the closest by its last sung line wins, and one
 * with words is taken instead of a slightly closer one without them. [found] goes in the order of the sources.
 */
internal fun chooseLyrics(found: List<TrackLyrics>, durationMs: Long): TrackLyrics? {
    fun away(lyrics: TrackLyrics): Long {
        val length = if (durationMs > 0) durationMs else lyrics.lengthMs
        return if (length > 0) abs(lyrics.synced.last { it.text.isNotBlank() }.timeMs - length) else 0L
    }
    val synced = found.filter { it.hasSynced }.sortedBy(::away)
    val best = synced.firstOrNull() ?: return found.firstOrNull { it.hasPlain }
    return synced.firstOrNull { it.hasWords && away(it) <= away(best) + WORDS_SLACK_MS } ?: best
}

/** How much the text gives: nothing, "instrumental", plain, by line, by word. */
private fun TrackLyrics?.rank() = when {
    this == null -> 0
    hasWords -> 4
    hasSynced -> 3
    hasPlain -> 2
    instrumental -> 1
    else -> 0
}

/** What stays saved after a refresh: never a worse text, and no equal one while some source has not answered. */
internal fun keepBetterLyrics(saved: TrackLyrics?, found: FoundLyrics): TrackLyrics? {
    val gain = found.lyrics.rank() - saved.rank()
    return if (gain > 0 || gain == 0 && found.complete) found.lyrics else saved
}

private fun lyricsRequest(url: HttpUrl, network: SearchNetwork, referer: String? = null): String? {
    val request = Request.Builder().url(url)
    if (url.host == "genius.com") request.header("User-Agent", APP_AGENT)
    if (referer != null) request.header("Referer", referer)
    return fetchPublicBody(request.build(), missingIsEmpty = true, network = network)
}

private fun fetchNetease(title: String, artist: String, duration: Long, network: SearchNetwork): TrackLyrics? {
    val site = "https://music.163.com/"
    val url = "${site}api/search/get".toHttpUrl().newBuilder()
        .addQueryParameter("s", "$artist $title".trim()).addQueryParameter("type", "1")
        .addQueryParameter("limit", "8").build()
    val results = lyricsRequest(url, network, site) ?: return null
    val id = findNeteaseSong(Json.parseToJsonElement(results).jsonObject, title, artist, duration) ?: return null
    val lyricUrl = "${site}api/song/lyric/v1".toHttpUrl().newBuilder()
        .addQueryParameter("id", id).addQueryParameter("lv", "1").addQueryParameter("tv", "-1")
        .addQueryParameter("yv", "1").build()
    val lyric = lyricsRequest(lyricUrl, network, site) ?: return null
    return parseNeteaseLyrics(Json.parseToJsonElement(lyric).jsonObject)
}

private fun matchesLyricName(candidate: String, expected: String): Boolean =
    expected.isNotBlank() && normalizeLyricTitle(candidate) == normalizeLyricTitle(expected)

internal fun findNeteaseSong(root: JsonObject, title: String, artist: String, duration: Long): String? {
    if (root.str("code") != "200") throw IOException("NetEase search failed")
    return root.obj("result").entriesOf("songs").filter { song ->
        matchesLyricName(song.str("name"), title) &&
            (artist.isBlank() || song.entriesOf("artists").any { matchesLyricName(it.str("name"), artist) })
    }.mapNotNull { song ->
        val id = song.str("id").toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        val length = song.str("duration").toLongOrNull() ?: 0L
        val difference = if (duration > 0 && length > 0) abs(duration - length) else 0L
        if (difference > 20_000L) null else id.toString() to difference
    }.minByOrNull { it.second }?.first
}

internal fun parseNeteaseLyrics(root: JsonObject): TrackLyrics? {
    if (root.str("code") != "200") throw IOException("NetEase lyrics failed")
    val instrumental = TrackLyrics(null, emptyList(), instrumental = true, source = NETEASE)
    if (root.str("nolyric") == "true") return instrumental
    parseYrc(root.obj("yrc").str("lyric"))?.let {
        return TrackLyrics(plain = null, synced = it, syncedRaw = it.toLrc(), source = NETEASE)
    }
    // The authors come as JSON lines among the text, or as its first lines.
    val text = root.obj("lrc").str("lyric").lineSequence().filterNot { it.trimStart().startsWith("{\"t\":") }.joinToString("\n")
    val lyrics = lyricsFromText(text, NETEASE) ?: return null
    val content = if (lyrics.hasSynced) lyrics.synced.map { it.text } else lyrics.plain.orEmpty().lines()
    if (content.filter { it.isNotBlank() }.all { NETEASE_INSTRUMENTAL in it }) return instrumental
    val sung = lyrics.synced.withoutCredits()
    return if (sung.size == lyrics.synced.size) lyrics
        else lyrics.copy(synced = sung, syncedRaw = sung.toLrc()).takeIf { it.hasContent }
}

private fun fetchOvh(title: String, artist: String, network: SearchNetwork): TrackLyrics? {
    if (artist.isBlank()) return null
    val url = "https://api.lyrics.ovh/v1".toHttpUrl().newBuilder()
        .addPathSegment(artist).addPathSegment(title).build()
    val body = lyricsRequest(url, network) ?: return null
    return parseOvhLyrics(Json.parseToJsonElement(body).jsonObject)
}

internal fun parseOvhLyrics(root: JsonObject) = lyricsFromText(root.str("lyrics"), OVH)

private fun fetchGenius(title: String, artist: String, network: SearchNetwork): TrackLyrics? {
    val url = "https://genius.com/api/search/song".toHttpUrl().newBuilder()
        .addQueryParameter("q", "$artist $title".trim()).addQueryParameter("per_page", "7").build()
    val result = lyricsRequest(url, network) ?: return null
    val page = findGeniusPage(Json.parseToJsonElement(result).jsonObject, title, artist) ?: return null
    return lyricsRequest(page, network)?.let(::parseGeniusLyrics)
}

internal fun geniusSearchPage(track: Track): String = "https://genius.com/search".toHttpUrl().newBuilder()
    .addQueryParameter("q", "${track.artist} ${track.title}".trim()).build().toString()

internal fun findGeniusPage(root: JsonObject, title: String, artist: String): HttpUrl? =
    root.obj("response").entriesOf("sections").asSequence().flatMap { it.entriesOf("hits").asSequence() }
        .map { it.obj("result") }
        .filter { matchesLyricName(it.str("title"), title) &&
            (artist.isBlank() || matchesLyricName(it.obj("primary_artist").str("name"), artist)) }
        .mapNotNull { it.str("url").httpsOn("genius.com") }
        .firstOrNull { it.host in setOf("genius.com", "www.genius.com") && it.encodedPath.endsWith("-lyrics") }

internal fun parseGeniusLyrics(html: String): TrackLyrics? {
    val containers = Jsoup.parse(html).select("[data-lyrics-container=true]")
    containers.select("[class*=LyricsHeader], [class*=LyricsFooter], script, style, button").remove()
    return lyricsFromText(containers.joinToString("\n") { it.wholeText().trim() }, GENIUS)
}
