package app.zerodb.player

import kotlinx.serialization.json.*

internal data class PlaybackSnapshot(
    val tracks: List<Track>,
    val index: Int,
    val positionMs: Long,
    val shuffle: Boolean,
    val repeatMode: Int,
)

private const val SNAPSHOT_VERSION = 1
private const val MAX_TRACKS = 1000
private const val MAX_SNAPSHOT_CHARS = 8_000_000
private const val MAX_LABEL_CHARS = 256
private const val MAX_DURATION_MS = Long.MAX_VALUE / 1_000L
private val mediaStoreTrack = Regex("content://media/[A-Za-z0-9_-]+/audio/media/[0-9]{1,19}")
private val catalogNumber = Regex("[0-9]{1,20}")
private val audiusTrackId = Regex("[A-Za-z0-9]{1,64}")
private val serverId = Regex("[A-Za-z0-9_-]{1,64}")
private val serverTrackId = Regex("[A-Za-z0-9_.:-]{1,256}")
private val isrcId = Regex("[A-Za-z0-9-]{1,20}")

internal fun encodePlaybackSnapshot(snapshot: PlaybackSnapshot): String {
    val rows = mutableListOf<JsonObject>()
    var position = 0L
    var before = -1
    var after = -1
    var active = -1
    if (snapshot.index in snapshot.tracks.indices) {
        val start = (snapshot.index - MAX_TRACKS / 2)
            .coerceIn(0, (snapshot.tracks.size - MAX_TRACKS).coerceAtLeast(0))
        val end = start + minOf(MAX_TRACKS, snapshot.tracks.size)
        for (original in start until end) {
            val track = snapshot.tracks[original]
            val encoded = encodeTrack(track) ?: continue
            when {
                original < snapshot.index -> before = rows.size
                original == snapshot.index -> {
                    active = rows.size
                    position = boundedPosition(snapshot.positionMs, track.duration)
                }
                after < 0 -> after = rows.size
            }
            rows.add(encoded)
        }
    }
    val index = if (active >= 0) active else if (after >= 0) after else before

    return buildJsonObject {
        put("version", SNAPSHOT_VERSION)
        put("tracks", JsonArray(rows))
        put("index", index)
        put("positionMs", position)
        put("shuffle", snapshot.shuffle)
        put("repeatMode", snapshot.repeatMode.coerceIn(0, 2))
    }.toString()
}

internal fun decodePlaybackSnapshot(raw: String): PlaybackSnapshot? {
    if (raw.length > MAX_SNAPSHOT_CHARS) return null
    val root = try {
        Json.parseToJsonElement(raw) as? JsonObject ?: return null
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (root.number("version") != SNAPSHOT_VERSION.toLong()) return null
    val rows = root["tracks"] as? JsonArray ?: return null
    if (rows.size !in 1..MAX_TRACKS) return null
    val index = root.number("index")?.takeIf { it in 0L until rows.size.toLong() }?.toInt() ?: return null
    val position = root.number("positionMs") ?: return null
    val repeatMode = root.number("repeatMode")?.takeIf { it in 0L..2L }?.toInt() ?: return null
    val shuffle = root.primitive("shuffle")?.booleanOrNull ?: return null
    val tracks = rows.map { decodeTrack(it as? JsonObject ?: return null) ?: return null }
    return PlaybackSnapshot(tracks, index, boundedPosition(position, tracks[index].duration), shuffle, repeatMode)
}

private fun encodeTrack(track: Track): JsonObject? {
    val local = track.uri.takeIf(mediaStoreTrack::matches)
    val info = if (local == null) track.uri.onlineInfo() ?: return null else null
    val provider = info?.queryParameter("p").orEmpty()
    val catalogId = if (info == null) null else {
        if (info.port != 443 || info.username.isNotEmpty() || info.password.isNotEmpty() ||
            info.encodedPath !in setOf("/track", "/track.m3u8")) return null
        vettedCatalogId(provider, info.queryParameter("id").orEmpty()) ?: return null
    }
    val coverId = info?.queryParameter("art").orEmpty()
        .takeIf { provider.startsWith(SERVER) && serverTrackId.matches(it) }.orEmpty()
    return buildJsonObject {
        if (local != null) {
            put("uri", local)
            put("artistId", track.artistId)
            put("albumId", track.albumId)
            put("number", track.number)
        } else {
            put("provider", provider)
            put("externalId", requireNotNull(catalogId))
            if (coverId.isNotEmpty()) put("coverId", coverId)
        }
        put("title", track.title.take(MAX_LABEL_CHARS))
        put("artist", track.artist.take(MAX_LABEL_CHARS))
        put("album", track.album.take(MAX_LABEL_CHARS))
        put("durationMs", track.duration.coerceIn(0L, MAX_DURATION_MS))
        val isrc = track.isrc.takeIf(isrcId::matches) ?: info?.queryParameter("isrc")?.takeIf(isrcId::matches)
        if (isrc != null) put("isrc", isrc)
    }
}

private fun decodeTrack(row: JsonObject): Track? {
    val title = row.label("title") ?: return null
    val artist = row.label("artist") ?: return null
    val album = row.label("album") ?: return null
    val duration = row.number("durationMs")?.takeIf { it in 0L..MAX_DURATION_MS } ?: return null
    val isrc = row.string("isrc")?.takeIf(isrcId::matches).orEmpty()
    if ("uri" in row) {
        val uri = row.string("uri")?.takeIf(mediaStoreTrack::matches) ?: return null
        val artistId = row.number("artistId") ?: return null
        val albumId = row.number("albumId") ?: return null
        val number = row.number("number")?.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() } ?: return null
        return Track(uri, title, artist, album, artistId, albumId, number.toInt(), duration, isrc = isrc)
    }

    val provider = row.string("provider") ?: return null
    val id = vettedCatalogId(provider, row.string("externalId").orEmpty()) ?: return null
    val art = when {
        provider.startsWith(SERVER) -> row.string("coverId")?.takeIf(serverTrackId::matches).orEmpty()
        provider == ARCHIVE -> "https://archive.org/services/img/${id.substringBefore('/')}"
        else -> ""
    }
    return networkTrack(provider, id, title, artist, duration, album, art, isrc)
}

private fun vettedCatalogId(provider: String, id: String): String? = when (provider) {
    YOUTUBE, YOUTUBE_MUSIC -> id.takeIf(youtubeId::matches)
    DEEZER, JAMENDO -> id.takeIf(catalogNumber::matches)
    AUDIUS -> id.takeIf(audiusTrackId::matches)
    SOUND -> if (id.length <= 512) soundPage(id) ?: id.takeIf(catalogNumber::matches) else null
    ARCHIVE -> id.takeIf {
        it.length <= 1024 && it.none(Char::isISOControl) && archiveFileUrl(it) != null
    }
    else -> id.takeIf {
        provider.startsWith(SERVER) && serverId.matches(provider.removePrefix(SERVER)) && serverTrackId.matches(it)
    }
}

private fun boundedPosition(position: Long, duration: Long): Long =
    position.coerceIn(0L, if (duration > 0) minOf(duration, MAX_DURATION_MS) else MAX_DURATION_MS)

private fun JsonObject.primitive(name: String): JsonPrimitive? =
    (get(name) as? JsonPrimitive)?.takeUnless { it.isString }

private fun JsonObject.number(name: String): Long? = primitive(name)?.longOrNull

private fun JsonObject.string(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.label(name: String): String? = string(name)?.takeIf { it.length <= MAX_LABEL_CHARS }
