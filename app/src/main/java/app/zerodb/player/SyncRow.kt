package app.zerodb.player

import androidx.room.Entity
import androidx.room.Ignore
import kotlinx.serialization.json.*

internal const val FAVORITE_ORDER_SETTING = "collection.favorite_order"

val syncedSettings = setOf("ui.theme", "ui.reduce_motion", "ui.discord", "ui.check_updates",
    "playback.eq", "playback.rg_mode", "playback.rg_preamp_db", "playback.speed",
    "playback.crossfade_ms", "metadata.online", "lyrics.transliterate", FAVORITE_ORDER_SETTING)

@Entity(primaryKeys = ["owner", "kind", "uid"])
data class SyncRow(
    val owner: String, val kind: String, val uid: String, val payload: String,
    val updated: Long, val deleted: Boolean = false, val pending: Boolean = false,
) {
    @delegate:Ignore
    val data by lazy { Json.parseToJsonElement(payload).jsonObject }
    fun text(field: String) = (data[field] as? JsonPrimitive)?.contentOrNull.orEmpty()
    fun number(field: String, fallback: Long = 0) = text(field).toLongOrNull() ?: fallback
    fun wins(old: SyncRow?) = old == null || updated > old.updated ||
        (updated == old.updated && deleted && !old.deleted)
}

data class Page(val rows: List<SyncRow>, val cursor: Long, val count: Int)

fun parsePage(owner: String, bytes: ByteArray, after: Long? = null): Page {
    var cursor = after ?: 0L
    val array = Json.parseToJsonElement(bytes.decodeToString()).jsonArray
    val rows = array.mapNotNull { item ->
        val obj = item.jsonObject
        val seq = obj.getValue("server_seq").jsonPrimitive.long
        if (after != null) require(seq > cursor)
        cursor = maxOf(cursor, seq)
        val kind = obj.getValue("kind").jsonPrimitive.content
        val uid = obj.getValue("uid").jsonPrimitive.content
        require(uid.length in 1..64 && kind.isNotBlank())
        if (kind == "setting" && !isSyncedSetting(uid)) return@mapNotNull null
        SyncRow(owner, kind, uid, obj.getValue("data").jsonObject.toString(),
            obj.getValue("updated_at").jsonPrimitive.long, obj.getValue("deleted").jsonPrimitive.boolean)
    }
    return Page(rows, cursor, array.size)
}

private val spaces = Regex("\\s+")
fun trackKey(title: String, artist: String) = listOf(title, artist).map {
    it.trim().replace(spaces, " ").lowercase()
}

class TrackIndex(tracks: List<Track>) {
    private val byName = tracks.groupBy { trackKey(it.title, it.artist) }
    private val byIsrc = tracks.filter { it.isrc.isNotBlank() }.associateBy { it.isrc }
    private val bySource = tracks.filter { it.provider.isNotBlank() && it.externalId.isNotBlank() }
        .associateBy { it.provider to it.externalId }

    fun match(record: SyncRow): Track? =
        bySource[record.text("provider") to record.text("external_id")]
            ?: byIsrc[record.text("isrc")]
            ?: match(record.text("title"), record.text("artist"), record.number("duration_ms"))

    internal fun match(title: String, artist: String, durationMs: Long): Track? =
        byName[trackKey(title, artist)]?.minByOrNull { kotlin.math.abs(it.duration - durationMs) }
}

// A recording can arrive under several desktop IDs. Never rewrite its original wire ID.
class RecordingAliases(records: Collection<SyncRow>, local: TrackIndex? = null) {
    private val canonical = mutableMapOf<String, String>()
    internal val ids: Map<String, String> get() = canonical

    init {
        val sources = mutableMapOf<Pair<String, String>, String>()
        val codes = mutableMapOf<String, String>()
        val files = mutableMapOf<String, String>()
        for (row in records.sortedBy { it.uid }) {
            val source = (row.text("provider") to row.text("external_id"))
                .takeIf { it.first.isNotBlank() && it.second.isNotBlank() }
            val code = row.text("isrc").takeIf { it.isNotBlank() }
            val file = local?.match(row)?.uri
            val id = source?.let(sources::get) ?: code?.let(codes::get) ?: file?.let(files::get) ?: row.uid
            canonical[row.uid] = id
            source?.let { sources.putIfAbsent(it, id) }
            code?.let { codes.putIfAbsent(it, id) }
            file?.let { files.putIfAbsent(it, id) }
        }
    }

    fun id(uid: String) = canonical[uid] ?: uid
    fun target(row: SyncRow) = id(row.text("recording"))
}

internal fun SyncRow?.favoriteOrder(): List<String> =
    (this?.data?.get("order") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

internal fun orderedFavorites(
    rows: List<SyncRow>, aliases: RecordingAliases, order: List<String>,
): List<SyncRow> {
    val favorites = rows.sortedBy { it.uid }.distinctBy(aliases::target)
    if (order.isEmpty()) return favorites.sortedByDescending { it.number("created_at", it.updated) }
    val byId = favorites.associateBy { it.uid }
    val listed = order.toHashSet()
    // New likes stay above the custom order. Missing and deleted likes are never added back.
    return favorites.filterNot { it.uid in listed }.sortedByDescending { it.number("created_at", it.updated) } +
        order.distinct().mapNotNull(byId::get)
}

class CollectionSnapshot(rows: List<SyncRow>, index: TrackIndex? = null) {
    private val active = rows.filterNot { it.deleted }.groupBy { it.kind }
    val records = active["recording"].orEmpty().associateBy { it.uid }
    val aliases = RecordingAliases(records.values, index)
    private val byName = records.values.groupBy { trackKey(it.text("title"), it.text("artist")) }
    private val bySource = records.values.filter { it.text("external_id").isNotBlank() }
        .associateBy { it.text("provider") to it.text("external_id") }
    private val byIsrc = records.values.filter { it.text("isrc").isNotBlank() }.associateBy { it.text("isrc") }
    fun localRecord(track: Track) = bySource[track.provider to track.externalId] ?: byIsrc[track.isrc]
        ?: byName[trackKey(track.title, track.artist)]?.minByOrNull { kotlin.math.abs(it.number("duration_ms") - track.duration) }
    val playlists = active["playlist"].orEmpty().sortedBy { it.text("name").lowercase() }
    val items = active["playlist_item"].orEmpty().sortedWith(
        compareBy<SyncRow> { it.number("position") }.thenBy { it.uid }).groupBy { it.text("playlist") }
    val favorites = orderedFavorites(active["favorite"].orEmpty(), aliases,
        active["setting"]?.find { it.uid == FAVORITE_ORDER_SETTING }.favoriteOrder())
    val liked = favorites.map(aliases::target).toSet()
    private val ratings = records.values.groupBy { aliases.id(it.uid) }.mapValues { (_, group) ->
        group.maxOfOrNull { it.number("rating").toInt().coerceIn(0, 5) } ?: 0
    }
    fun ratingOf(uid: String?): Int = uid?.let { ratings[aliases.id(it)] } ?: 0
    val history = active["history"].orEmpty().sortedByDescending { it.number("played_at", it.updated) }
        .distinctBy { aliases.target(it) to it.number("played_at", it.updated) }
    private val settings = active["setting"].orEmpty().associateBy { it.uid }
    internal fun setting(key: String) = settings[key]?.text("value")
    /** Reactions to the tracks of "My wave" on all devices, the oldest first. */
    internal val reactions = settings.waveEvents()
    // Read here, away from the main thread.
    private val docs = listOf(WAVE_NEXT, MIX_SET, MIX_PART).associateWith { prefix -> joinDoc { setting("$prefix$it") } }
    internal fun shared(prefix: String): SharedDoc? = docs[prefix]
    val albums = active["saved_release"].orEmpty().sortedByDescending { it.updated }
    val onlineMetadata = when (active["setting"]?.find { it.uid == "metadata.online" }?.text("value")) {
        "0", "false" -> false
        else -> true
    }
    val theme = active["setting"]?.find { it.uid == "ui.theme" }?.text("value")
        ?.let { value -> ThemeMode.entries.find { it.name.lowercase() == value } }
    val reduceMotion = when (active["setting"]?.find { it.uid == "ui.reduce_motion" }?.text("value")) {
        "1", "true" -> true
        "0", "false" -> false
        else -> null
    }
}
