package app.zerodb.player

import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class PlaylistSource(val label: String, val example: String, val hosts: Set<String>) {
    YouTube("YouTube", "youtube.com/playlist?list=…", setOf("youtube.com", "www.youtube.com", "music.youtube.com", "m.youtube.com")),
    SoundCloud("SoundCloud", "soundcloud.com/user/sets/…", setOf("soundcloud.com", "www.soundcloud.com", "m.soundcloud.com")),
    Deezer("Deezer", "deezer.com/playlist/…", setOf("deezer.com", "www.deezer.com")),
    Spotify("Spotify", "open.spotify.com/playlist/…", setOf("open.spotify.com", "play.spotify.com")),
}

internal fun PlaylistSource.webUrl(value: String): HttpUrl? {
    val text = value.trim()
    val url = (if ("://" in text) text else "https://$text").toHttpUrlOrNull() ?: return null
    return url.takeIf { it.isHttps && it.port == 443 && it.host in hosts &&
        it.username.isEmpty() && it.password.isEmpty() }
}

private val slug = Regex("[A-Za-z0-9_-]+")
private val listId = Regex("[A-Za-z0-9_-]{2,100}")
private val spotifyId = Regex("[A-Za-z0-9]{22}")

internal fun PlaylistSource.profileUrl(value: String): String? {
    val parts = webUrl(value)?.pathSegments?.filter(String::isNotEmpty) ?: return null
    val profile = parts.dropLastWhile { it in setOf("playlists", "sets", "likes", "videos", "featured") }
    return when (this) {
        PlaylistSource.YouTube -> when {
            profile.size == 1 && profile[0].startsWith("@") && profile[0].length > 1 ->
                HttpUrl.Builder().scheme("https").host("www.youtube.com").addPathSegment(profile[0]).build().toString()
            profile.size == 2 && profile[0] in setOf("channel", "user", "c") && slug.matches(profile[1]) ->
                "https://www.youtube.com/${profile.joinToString("/")}"
            else -> null
        }
        PlaylistSource.SoundCloud -> profile.singleOrNull()?.takeIf(slug::matches)?.let { "https://soundcloud.com/$it" }
        else -> null
    }
}

internal fun PlaylistSource.playlistUrl(value: String): String? {
    val reference = value.trim().split(':')
    if (this == PlaylistSource.Spotify && reference.size == 3 && reference[0] == "spotify" &&
        reference[1] in setOf("playlist", "album") && spotifyId.matches(reference[2])) {
        return "https://open.spotify.com/${reference[1]}/${reference[2]}"
    }
    val url = webUrl(value) ?: return null
    val parts = url.pathSegments.filter(String::isNotEmpty)
    return when (this) {
        PlaylistSource.YouTube -> url.queryParameter("list")?.takeIf(listId::matches)
            ?.let { "https://www.youtube.com/playlist?list=$it" }
        PlaylistSource.SoundCloud -> if (parts.all(slug::matches) &&
            (parts.size == 3 && parts[1] == "sets" || parts.size == 2 && parts[1] == "likes"))
            "https://soundcloud.com/${parts.joinToString("/")}" else null
        PlaylistSource.Deezer, PlaylistSource.Spotify -> {
            val type = parts.getOrNull(parts.size - 2)
            val id = parts.lastOrNull().orEmpty()
            if (type !in setOf("playlist", "album")) return null
            if (this == PlaylistSource.Spotify && spotifyId.matches(id)) "https://open.spotify.com/$type/$id"
            else if (this == PlaylistSource.Deezer && (id.toLongOrNull() ?: 0) > 0) "https://www.deezer.com/$type/$id"
            else null
        }
    }
}

internal data class ImportCollection(val url: String, val title: String)

internal fun PlaylistSource.parseCollections(info: JsonObject): List<ImportCollection> =
    info.entriesOf("entries").mapNotNull { item ->
        val title = item.str("title").takeIf(String::isNotBlank) ?: return@mapNotNull null
        val url = when (this) {
            PlaylistSource.YouTube -> item.str("id").takeIf { listId.matches(it) && it !in setOf("LL", "WL") }
                ?.let { "https://www.youtube.com/playlist?list=$it" }
            PlaylistSource.SoundCloud -> (playlistUrl(item.str("webpage_url")) ?: playlistUrl(item.str("url")))
                ?.takeIf { "/sets/" in it }
            else -> null
        } ?: return@mapNotNull null
        ImportCollection(url, title)
    }.distinctBy { it.url }
