package app.zerodb.player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.security.MessageDigest

// "My wave" and the mixes are one for all devices of the account. They travel as rows of the kind `setting`.
// The format is that of crates/core/src/service/shared.rs of the desktop.

internal const val WAVE_SETTINGS = "wave.settings"
/** Dislikes up to this moment are forgiven. */
internal const val WAVE_FORGIVEN = "wave.forgiven"
/** Other reactions up to this moment are forgotten. */
internal const val WAVE_FORGOTTEN = "wave.forgotten"
/** One row for a reaction. It never changes. */
private const val WAVE_REACTION = "wave.r."
/** Documents: the tracks the stream goes on with, the mixes of the day, the mix of the part of the day. */
internal const val WAVE_NEXT = "wave.next."
internal const val MIX_SET = "mix.set."
internal const val MIX_PART = "mix.part."

private val sharedKeys = setOf(WAVE_SETTINGS, WAVE_FORGIVEN, WAVE_FORGOTTEN)
private val sharedPrefixes = listOf(WAVE_REACTION, WAVE_NEXT, MIX_SET, MIX_PART)

internal fun isSyncedSetting(uid: String) = uid in syncedSettings || uid in sharedKeys || sharedPrefixes.any(uid::startsWith)

/** A row holds up to 16 KB, and a character takes up to 3 bytes. */
private const val PART_CHARS = 3_500
private const val PARTS_MAX = 64
private const val LIBRARY_WAIT_MS = 3_000L

internal class SharedDoc(val stamp: Long, val data: JsonObject)

/** Cuts a document into rows. Every part tells its [stamp] and their number, so parts of two versions never mix. */
internal fun splitDoc(prefix: String, stamp: Long, text: String): Map<String, String> {
    val parts = ArrayList<String>()
    var from = 0
    while (from < text.length) {
        var end = minOf(from + PART_CHARS, text.length)
        if (end < text.length && text[end - 1].isHighSurrogate()) end--
        parts += text.substring(from, end)
        from = end
    }
    require(parts.size in 1..PARTS_MAX)
    return parts.withIndex().associate { (at, part) -> "$prefix$at" to "$stamp/${parts.size}/$part" }
}

/** Null if a part is missing or belongs to another version: the rest is still on its way. */
internal fun joinDoc(part: (Int) -> String?): SharedDoc? = runCatching {
    fun read(at: Int) = part(at)!!.split('/', limit = 3)
    val head = read(0)
    val count = head[1].toInt()
    require(count in 1..PARTS_MAX)
    val text = (0 until count).joinToString("") { at ->
        val fields = read(at)
        require(fields[0] == head[0] && fields[1] == head[1])
        fields[2]
    }
    SharedDoc(head[0].toLong(), Json.parseToJsonElement(text).jsonObject)
}.getOrNull()

/** After the four fields every version has come energy, known (1 or 0), part, seconds and pairs of title and artist of the landmarks. */
internal fun WaveEvent.line(): String {
    val head = "$at\t${signal?.name.orEmpty()}\t$title\t$artist"
    val more = listOf(energy, known?.let { if (it) 1 else 0 }, part, seconds)
    if (more.all { it == null } && sources.isEmpty()) return head
    return (listOf(head) + more.map { it?.toString().orEmpty() } + sources.flatMap { listOf(it.title, it.artist) }).joinToString("\t")
}

/** Null for a broken line and for a signal this version does not know. */
internal fun parseWaveEvent(line: String): WaveEvent? {
    val parts = line.split('\t')
    val at = parts[0].toLongOrNull() ?: return null
    if (parts.size < 4) return null
    val signal = WaveSignal.entries.find { it.name == parts[1] }
    if (signal == null && parts[1].isNotEmpty()) return null
    fun number(place: Int) = parts.getOrNull(place)?.toIntOrNull()?.takeIf { it >= 0 }
    fun percent(place: Int) = number(place)?.takeIf { it <= 100 }
    return WaveEvent(at, signal, parts[2], parts[3], percent(4), number(5)?.let { it == 1 }, percent(6), number(7),
        parts.drop(8).chunked(2).filter { it.size == 2 }.map { SongKey(it[0], it[1]) })
}

/** The same event always gets the same row, so sending it twice changes nothing. */
internal fun WaveEvent.row() = WAVE_REACTION +
    MessageDigest.getInstance("SHA-256").digest(line().toByteArray()).copyOf(12).hex() to line()

internal fun Map<String, SyncRow>.waveEvents(): List<WaveEvent> =
    filterKeys { it.startsWith(WAVE_REACTION) }.values.mapNotNull { parseWaveEvent(it.text("value")) }.sortedBy { it.at }

/** Writes a document and returns its stamp, or 0 without an account. */
internal fun CollectionSync.share(prefix: String, data: JsonObject): Long {
    if (owner == null) return 0
    val stamp = maxOf(System.currentTimeMillis(), (snapshot.shared(prefix)?.stamp ?: 0) + 1)
    val rows = splitDoc(prefix, stamp, data.toString())
    edit { rows.forEach { (key, value) -> setting(key, value) } }
    return stamp
}

/** What to play on this phone for tracks of another device. */
internal suspend fun ZeroApplication.here(tracks: List<PlayingTrack>): List<Track> {
    deviceLibrary.state.value.let {
        if (it.granted && it.library == null && it.scanning) withTimeoutOrNull(LIBRARY_WAIT_MS) {
            deviceLibrary.state.first { found -> !found.scanning }
        }
    }
    val files = collection.deviceIndex() ?: deviceLibrary.state.value.library?.index
    val snapshot = collection.snapshot
    return withContext(Dispatchers.Default) {
        tracks.map { it.here(snapshot, files) { provider -> provider == JAMENDO && music.jamendoClientId().isEmpty() } }
    }
}
