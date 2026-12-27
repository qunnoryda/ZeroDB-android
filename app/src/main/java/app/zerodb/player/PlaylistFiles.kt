package app.zerodb.player

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

internal data class PlaylistEntry(val location: String, val title: String = "", val artist: String = "",
                                  val remote: Track? = null, val durationMs: Long = 0)
internal const val PLAYLIST_FILE_LIMIT = 2 * 1024 * 1024
private const val PLAYLIST_TRACK_LIMIT = 1_000

internal fun parsePlaylistFile(name: String, text: String): List<PlaylistEntry> {
    val raw = text.removePrefix("\uFEFF")
    return when {
        name.endsWith(".xspf", true) || raw.trimStart().startsWith('<') ->
            Jsoup.parse(raw, "", Parser.xmlParser()).select("trackList > track").map { track ->
                fun field(name: String) = track.selectFirst(name)?.text().orEmpty()
                PlaylistEntry(field("location"), field("title"), field("creator"))
            }
        name.endsWith(".csv", true) -> parsePlaylistCsv(raw)
        else -> parseM3u(raw)
    }.filter { it.title.isNotBlank() || it.location.isNotBlank() }.take(PLAYLIST_TRACK_LIMIT)
}

private fun parseM3u(text: String): List<PlaylistEntry> = buildList {
    var title = ""
    var artist = ""
    for (line in text.lineSequence().map(String::trim).filter(String::isNotEmpty)) {
        if (line.startsWith("#EXTINF:", ignoreCase = true)) {
            val label = line.substringAfter(',', "")
            title = label.substringAfter(" - ")
            artist = if (" - " in label) label.substringBefore(" - ") else ""
        } else if (!line.startsWith('#')) {
            add(PlaylistEntry(line, title, artist))
            title = ""
            artist = ""
        }
    }
}

private fun parsePlaylistCsv(text: String): List<PlaylistEntry> {
    val separator = if ('\t' in text.lineSequence().first()) '\t'
        else if (';' in text.lineSequence().first() && ',' !in text.lineSequence().first()) ';' else ','
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var index = 0
    while (index < text.length) {
        val char = text[index++]
        when {
            char == '"' && quoted && text.getOrNull(index) == '"' -> { field.append('"'); index++ }
            char == '"' -> quoted = !quoted
            !quoted && (char == separator || char == '\n' || char == '\r') -> {
                row.add(field.toString().trim())
                field.clear()
                if (char != separator) {
                    rows += row
                    row = mutableListOf()
                    if (char == '\r' && text.getOrNull(index) == '\n') index++
                }
            }
            else -> field.append(char)
        }
    }
    require(!quoted) { "Unclosed CSV field" }
    if (row.isNotEmpty() || field.isNotEmpty()) rows += row + field.toString().trim()
    val fields = rows.firstOrNull().orEmpty().map { it.lowercase() }
    val title = fields.indexOfFirst { it in setOf("track name", "title", "track", "name", "song") }
    val artist = fields.indexOfFirst { it in setOf("artist name(s)", "artist name", "artist", "artists", "creator") }
    val location = fields.indexOfFirst { it in setOf("track uri", "track url", "url", "uri", "location", "path") }
    require(title >= 0 || location >= 0) { "CSV requires a track name or location column" }
    return rows.drop(1).map { PlaylistEntry(it.getOrNull(location).orEmpty(), it.getOrNull(title).orEmpty(),
        it.getOrNull(artist).orEmpty()) }
}

internal fun matchPlaylistEntries(entries: List<PlaylistEntry>, library: List<Track>, keepMetadata: Boolean = false): List<Track> {
    val byTitle = library.groupBy { normalizeLyricTitle(it.title) }
    return entries.mapNotNull { entry ->
        val filename = entry.location.replace('\\', '/').substringAfterLast('/').substringBeforeLast('.')
        val title = entry.title.ifBlank { filename.substringAfter(" - ") }
        val artist = entry.artist.ifBlank { filename.substringBefore(" - ", "") }
        val candidates = byTitle[normalizeLyricTitle(title)].orEmpty()
        val match = if (artist.isBlank()) candidates.singleOrNull() else candidates.singleOrNull {
            normalizeLyricTitle(it.artist) == normalizeLyricTitle(artist)
        }
        match ?: entry.remote ?: playlistLinkTrack(entry)
            ?: entry.title.takeIf { keepMetadata && it.isNotBlank() }?.let {
                networkTrack("", "", it, entry.artist, 0)
            }
    }
}

internal fun parseSpotifyEmbed(html: String): Pair<String, List<PlaylistEntry>> {
    val data = checkNotNull(Jsoup.parse(html).selectFirst("script#__NEXT_DATA__")).data()
    val item = Json.parseToJsonElement(data).jsonObject.obj("props").obj("pageProps").obj("state")
        .obj("data").obj("entity")
    check("trackList" in item)
    val tracks = item.entriesOf("trackList")
    require(tracks.size <= 100 && (item.str("trackCount").toIntOrNull() ?: 0) <= 100)
    return item.str("name").ifBlank { item.str("title") } to tracks.mapNotNull { track ->
        val name = track.str("title")
        if (name.isBlank() || track.str("entityType") !in setOf("", "track")) null
        else PlaylistEntry("", name.trim(), track.str("subtitle").substringBefore(',').trim(),
            durationMs = track.str("duration").toLongOrNull()?.coerceAtLeast(0) ?: 0)
    }
}

private fun playlistLinkTrack(entry: PlaylistEntry): Track? {
    val url = entry.location.toHttpUrlOrNull()?.takeIf { it.isHttps } ?: return null
    val id = when (url.host) {
        "youtube.com", "www.youtube.com", "music.youtube.com" -> url.queryParameter("v")
        "youtu.be" -> url.pathSegments.singleOrNull()
        else -> null
    }
    val title = entry.title.ifBlank { url.pathSegments.lastOrNull().orEmpty() }.ifBlank { id.orEmpty() }
    return when {
        id != null && youtubeId.matches(id) -> networkTrack(YOUTUBE, id, title, entry.artist, 0)
        else -> soundPage(entry.location)?.let { networkTrack(SOUND, it, title, entry.artist, 0) }
    }
}

internal fun exportM3u(entries: List<Pair<SyncRow, String>>): String = buildString {
    appendLine("#EXTM3U")
    fun String.singleLine() = replace('\n', ' ').replace('\r', ' ').trim()
    entries.forEach { (row, location) ->
        val label = listOf(row.text("artist"), row.text("title")).filter(String::isNotBlank).joinToString(" - ")
        appendLine("#EXTINF:${row.number("duration_ms") / 1000},${label.singleLine()}")
        val safePath = location.singleLine()
        appendLine(if (safePath.startsWith('#')) "./$safePath" else safePath)
    }
}

internal fun exportLocation(row: SyncRow): String {
    val id = row.text("external_id")
    return when (row.text("provider")) {
        YOUTUBE, YOUTUBE_MUSIC -> id.takeIf(youtubeId::matches)?.let { "https://www.youtube.com/watch?v=$it" }
        SOUND -> soundPage(id)
        ARCHIVE -> archiveFileUrl(id)?.toString()
        else -> null
    } ?: listOf(row.text("artist"), row.text("title")).filter(String::isNotBlank).joinToString(" - ")
}
