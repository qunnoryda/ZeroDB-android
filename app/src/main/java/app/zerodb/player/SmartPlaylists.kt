package app.zerodb.player

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import kotlinx.serialization.json.*
import java.util.UUID

private const val SMART_PLAY_MIN_MS = 30_000L
private const val SMART_DAY_MS = 86_400_000L

const val BUILTIN_TOP_RATED = "builtin_top_rated"
const val BUILTIN_MOST_PLAYED = "builtin_most_played"
const val BUILTIN_FORGOTTEN = "builtin_forgotten"
const val BUILTIN_RECENTLY_ADDED = "builtin_recently_added"

enum class SmartRuleKind(val labelRes: Int) {
    Genre(R.string.smart_rule_genre),
    YearRange(R.string.smart_rule_year_range),
    MinRating(R.string.smart_rule_min_rating),
    NotPlayedForDays(R.string.smart_rule_not_played),
    PlayedAtLeast(R.string.smart_rule_played_at_least),
    AddedWithinDays(R.string.smart_rule_added_within),
    Artist(R.string.smart_rule_artist),
}

sealed interface SmartRule {
    val kind: SmartRuleKind

    data class Genre(val contains: String = "") : SmartRule {
        override val kind get() = SmartRuleKind.Genre
    }
    data class YearRange(val from: Int? = null, val to: Int? = null) : SmartRule {
        override val kind get() = SmartRuleKind.YearRange
    }
    data class MinRating(val stars: Int = 4) : SmartRule {
        override val kind get() = SmartRuleKind.MinRating
    }
    data class NotPlayedForDays(val days: Int = 60) : SmartRule {
        override val kind get() = SmartRuleKind.NotPlayedForDays
    }
    data class PlayedAtLeast(val count: Int = 5) : SmartRule {
        override val kind get() = SmartRuleKind.PlayedAtLeast
    }
    data class AddedWithinDays(val days: Int = 30) : SmartRule {
        override val kind get() = SmartRuleKind.AddedWithinDays
    }
    data class Artist(val contains: String = "") : SmartRule {
        override val kind get() = SmartRuleKind.Artist
    }

    companion object {
        fun defaultFor(kind: SmartRuleKind): SmartRule = when (kind) {
            SmartRuleKind.Genre -> Genre()
            SmartRuleKind.YearRange -> YearRange()
            SmartRuleKind.MinRating -> MinRating()
            SmartRuleKind.NotPlayedForDays -> NotPlayedForDays()
            SmartRuleKind.PlayedAtLeast -> PlayedAtLeast()
            SmartRuleKind.AddedWithinDays -> AddedWithinDays()
            SmartRuleKind.Artist -> Artist()
        }
    }
}

enum class SmartSort(val wire: String, val labelRes: Int) {
    Artist("artist", R.string.smart_sort_artist),
    Title("title", R.string.smart_sort_title),
    Added("added", R.string.smart_sort_added),
    Plays("plays", R.string.smart_sort_plays),
    Year("year", R.string.smart_sort_year),
    Rating("rating", R.string.smart_sort_rating),
    Random("random", R.string.smart_sort_random);

    companion object {
        fun fromWire(value: String?): SmartSort =
            entries.find { it.wire.equals(value, ignoreCase = true) || it.name.equals(value, ignoreCase = true) } ?: Artist
    }
}

data class SmartPlaylistDef(
    val uid: String,
    val name: String,
    val rules: List<SmartRule>,
    val matchAll: Boolean = true,
    val sort: SmartSort = SmartSort.Artist,
    val limit: Int? = null,
)

data class SmartTrackItem(val record: SyncRow, val track: Track)

data class SmartPlaylistResult(
    val def: SmartPlaylistDef,
    val items: List<SmartTrackItem>,
) {
    val tracks: List<Track> get() = items.map { it.track }
}

fun defaultSmartPlaylists(): List<SmartPlaylistDef> = listOf(
    SmartPlaylistDef(
        uid = BUILTIN_TOP_RATED,
        name = "",
        rules = listOf(SmartRule.MinRating(4)),
        matchAll = true,
        sort = SmartSort.Rating,
    ),
    SmartPlaylistDef(
        uid = BUILTIN_MOST_PLAYED,
        name = "",
        rules = listOf(SmartRule.PlayedAtLeast(5)),
        matchAll = true,
        sort = SmartSort.Plays,
    ),
    SmartPlaylistDef(
        uid = BUILTIN_FORGOTTEN,
        name = "",
        rules = listOf(SmartRule.NotPlayedForDays(60), SmartRule.PlayedAtLeast(1)),
        matchAll = true,
        sort = SmartSort.Artist,
    ),
    SmartPlaylistDef(
        uid = BUILTIN_RECENTLY_ADDED,
        name = "",
        rules = listOf(SmartRule.AddedWithinDays(30)),
        matchAll = true,
        sort = SmartSort.Added,
    ),
)

fun encodeSmartPlaylists(lists: List<SmartPlaylistDef>): String = JsonArray(lists.map { def ->
    buildJsonObject {
        put("uid", def.uid)
        put("name", def.name)
        put("match_all", def.matchAll)
        put("sort", def.sort.wire)
        def.limit?.let { put("limit", it) }
        put("rules", JsonArray(def.rules.map(::encodeRule)))
    }
}).toString()

private fun encodeRule(rule: SmartRule): JsonObject = buildJsonObject {
    when (rule) {
        is SmartRule.Genre -> {
            put("kind", "genre")
            put("value", buildJsonObject { put("contains", rule.contains) })
        }
        is SmartRule.YearRange -> {
            put("kind", "year_range")
            put("value", buildJsonObject {
                rule.from?.let { put("from", it) }
                rule.to?.let { put("to", it) }
            })
        }
        is SmartRule.MinRating -> {
            put("kind", "min_rating")
            put("value", rule.stars.coerceIn(1, 5))
        }
        is SmartRule.NotPlayedForDays -> {
            put("kind", "not_played_for_days")
            put("value", rule.days.coerceAtLeast(0))
        }
        is SmartRule.PlayedAtLeast -> {
            put("kind", "played_at_least")
            put("value", rule.count.coerceAtLeast(0))
        }
        is SmartRule.AddedWithinDays -> {
            put("kind", "added_within_days")
            put("value", rule.days.coerceAtLeast(0))
        }
        is SmartRule.Artist -> {
            put("kind", "artist")
            put("value", buildJsonObject { put("contains", rule.contains) })
        }
    }
}

fun decodeSmartPlaylists(json: String?): List<SmartPlaylistDef>? {
    if (json.isNullOrBlank()) return null
    return try {
        val array = Json.parseToJsonElement(json) as? JsonArray ?: return null
        array.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val uid = obj.str("uid").ifBlank { return@mapNotNull null }
            val name = obj.str("name")
            val matchAll = (obj["match_all"] as? JsonPrimitive)?.booleanOrNull ?: true
            val sort = SmartSort.fromWire(obj.str("sort"))
            val limit = (obj["limit"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
            val rules = (obj["rules"] as? JsonArray).orEmpty().mapNotNull { r ->
                (r as? JsonObject)?.let(::decodeRule)
            }
            SmartPlaylistDef(uid, name, rules, matchAll, sort, limit)
        }
    } catch (_: Exception) {
        null
    }
}

private fun decodeRule(obj: JsonObject): SmartRule? {
    val kind = obj.str("kind")
    val value = obj["value"]
    return when (kind) {
        "genre" -> SmartRule.Genre((value as? JsonObject)?.str("contains").orEmpty())
        "year_range" -> {
            val v = value as? JsonObject ?: JsonObject(emptyMap())
            SmartRule.YearRange(
                from = (v["from"] as? JsonPrimitive)?.intOrNull,
                to = (v["to"] as? JsonPrimitive)?.intOrNull,
            )
        }
        "min_rating" -> SmartRule.MinRating(((value as? JsonPrimitive)?.intOrNull ?: 4).coerceIn(1, 5))
        "not_played_for_days" -> SmartRule.NotPlayedForDays(((value as? JsonPrimitive)?.intOrNull ?: 60).coerceAtLeast(0))
        "played_at_least" -> SmartRule.PlayedAtLeast(((value as? JsonPrimitive)?.intOrNull ?: 5).coerceAtLeast(0))
        "added_within_days" -> SmartRule.AddedWithinDays(((value as? JsonPrimitive)?.intOrNull ?: 30).coerceAtLeast(0))
        "artist" -> SmartRule.Artist((value as? JsonObject)?.str("contains").orEmpty())
        else -> null
    }
}

internal object SmartPlaylistStore {
    private const val PREFS = "smart_playlists"
    private const val KEY = "definitions"

    fun load(context: Context): List<SmartPlaylistDef> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        return decodeSmartPlaylists(raw) ?: defaultSmartPlaylists()
    }

    fun save(context: Context, lists: List<SmartPlaylistDef>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putString(KEY, encodeSmartPlaylists(lists))
        }
    }

    fun upsert(context: Context, current: List<SmartPlaylistDef>, def: SmartPlaylistDef): List<SmartPlaylistDef> {
        val uid = def.uid.ifBlank { UUID.randomUUID().toString().replace("-", "").take(16) }
        val normalized = def.copy(uid = uid, name = def.name.trim())
        val idx = current.indexOfFirst { it.uid == uid }
        val next = if (idx >= 0) current.toMutableList().apply { set(idx, normalized) } else current + normalized
        save(context, next)
        return next
    }

    fun delete(context: Context, current: List<SmartPlaylistDef>, uid: String): List<SmartPlaylistDef> {
        val next = current.filterNot { it.uid == uid }
        save(context, next)
        return next
    }
}

private class SmartEvalContext(
    val cloud: CollectionSnapshot,
    library: Library?,
    val nowMs: Long,
) {
    val index = library?.index ?: TrackIndex(emptyList())
    val canonicalRecords = cloud.records.values
        .sortedByDescending { it.updated }
        .associateBy { cloud.aliases.id(it.uid) }

    val countedPlays = cloud.history.mapNotNull { row ->
        val duration = row.number("listened_ms")
        val at = row.number("played_at", row.updated)
        if (duration < SMART_PLAY_MIN_MS || at > nowMs) return@mapNotNull null
        cloud.aliases.target(row) to at
    }
    val playCounts = countedPlays.groupingBy { it.first }.eachCount()
    val lastPlayed = countedPlays.groupBy({ it.first }, { it.second }).mapValues { it.value.max() }

    val addedAt: Map<String, Long> = buildMap {
        for ((id, rec) in canonicalRecords) {
            if (rec.updated <= nowMs) put(id, rec.updated)
        }
        for (item in cloud.items.values.flatten()) {
            val id = cloud.aliases.target(item)
            val ts = item.number("added_at", item.updated)
            if (ts <= nowMs) put(id, maxOf(get(id) ?: 0L, ts))
        }
        for (fav in cloud.favorites) {
            val id = cloud.aliases.target(fav)
            val ts = fav.number("created_at", fav.updated)
            if (ts <= nowMs) put(id, maxOf(get(id) ?: 0L, ts))
        }
    }

    fun matchesRule(id: String, rec: SyncRow, rule: SmartRule): Boolean = when (rule) {
        is SmartRule.Genre -> {
            val query = rule.contains.trim()
            query.isEmpty() || rec.text("genre").contains(query, ignoreCase = true)
        }
        is SmartRule.YearRange -> {
            val year = rec.text("year").toIntOrNull()?.takeIf { it > 0 }
            if (year == null) false
            else (rule.from == null || year >= rule.from) && (rule.to == null || year <= rule.to)
        }
        is SmartRule.MinRating -> cloud.ratingOf(id) >= rule.stars.coerceIn(1, 5)
        is SmartRule.NotPlayedForDays -> {
            val cutoff = nowMs - rule.days.coerceAtLeast(0).toLong() * SMART_DAY_MS
            val last = lastPlayed[id]
            last == null || last <= cutoff
        }
        is SmartRule.PlayedAtLeast -> (playCounts[id] ?: 0) >= rule.count.coerceAtLeast(0)
        is SmartRule.AddedWithinDays -> {
            val cutoff = nowMs - rule.days.coerceAtLeast(0).toLong() * SMART_DAY_MS
            val added = addedAt[id] ?: 0L
            added in cutoff..nowMs
        }
        is SmartRule.Artist -> {
            val query = rule.contains.trim()
            query.isEmpty() || rec.text("artist").contains(query, ignoreCase = true)
        }
    }

    private fun matches(def: SmartPlaylistDef, id: String, record: SyncRow): Boolean = when {
        def.matchAll || def.rules.isEmpty() -> def.rules.all { matchesRule(id, record, it) }
        else -> def.rules.any { matchesRule(id, record, it) }
    }

    fun count(def: SmartPlaylistDef): Int {
        val matched = canonicalRecords.count { (id, record) -> matches(def, id, record) }
        return def.limit?.takeIf { it > 0 }?.let { minOf(it, matched) } ?: matched
    }

    fun evaluate(def: SmartPlaylistDef): SmartPlaylistResult {
        val matched = canonicalRecords.entries.filter { (id, record) -> matches(def, id, record) }
        val sorted = when (def.sort) {
            SmartSort.Artist -> matched.sortedWith(
                compareBy<Map.Entry<String, SyncRow>> { it.value.text("artist").lowercase() }
                    .thenBy { it.value.text("album").lowercase() }
                    .thenBy { it.value.text("title").lowercase() },
            )
            SmartSort.Title -> matched.sortedBy { it.value.text("title").lowercase() }
            SmartSort.Added -> matched.sortedByDescending { addedAt[it.key] ?: 0L }
            SmartSort.Plays -> matched.sortedWith(
                compareByDescending<Map.Entry<String, SyncRow>> { playCounts[it.key] ?: 0 }
                    .thenByDescending { lastPlayed[it.key] ?: 0L },
            )
            SmartSort.Year -> matched.sortedByDescending { it.value.text("year").toIntOrNull() ?: 0 }
            SmartSort.Rating -> matched.sortedWith(
                compareByDescending<Map.Entry<String, SyncRow>> { cloud.ratingOf(it.key) }
                    .thenBy { it.value.text("title").lowercase() },
            )
            SmartSort.Random -> matched.shuffled()
        }
        val limited = def.limit?.takeIf { it > 0 }?.let { sorted.take(it) } ?: sorted
        val items = limited.map { (_, rec) ->
            SmartTrackItem(rec, index.match(rec) ?: rec.onlineTrack())
        }
        return SmartPlaylistResult(def, items)
    }
}

internal fun countSmartPlaylistTracks(
    def: SmartPlaylistDef,
    cloud: CollectionSnapshot,
    nowMs: Long = System.currentTimeMillis(),
): Int = SmartEvalContext(cloud, library = null, nowMs = nowMs).count(def)

fun evaluateSmartPlaylists(
    definitions: List<SmartPlaylistDef>,
    cloud: CollectionSnapshot,
    library: Library?,
    nowMs: Long = System.currentTimeMillis(),
): List<SmartPlaylistResult> {
    val ctx = SmartEvalContext(cloud, library, nowMs)
    return definitions.map(ctx::evaluate)
}

@Composable
internal fun smartPlaylistTitle(def: SmartPlaylistDef): String =
    def.name.ifBlank {
        when (def.uid) {
            BUILTIN_TOP_RATED -> stringResource(R.string.smart_top_rated)
            BUILTIN_MOST_PLAYED -> stringResource(R.string.smart_most_played)
            BUILTIN_FORGOTTEN -> stringResource(R.string.smart_forgotten)
            BUILTIN_RECENTLY_ADDED -> stringResource(R.string.smart_recently_added)
            else -> stringResource(R.string.smart_playlist_unnamed)
        }
    }

@Composable
internal fun smartPlaylistSummary(def: SmartPlaylistDef): String {
    if (def.rules.isEmpty()) return stringResource(R.string.smart_rule_all_tracks)
    val parts = ArrayList<String>(def.rules.size)
    for (rule in def.rules) {
        parts += when (rule) {
            is SmartRule.Genre -> stringResource(R.string.smart_summary_genre, rule.contains.ifBlank { "…" })
            is SmartRule.YearRange -> stringResource(
                R.string.smart_summary_year,
                rule.from?.toString() ?: "…",
                rule.to?.toString() ?: "…",
            )
            is SmartRule.MinRating -> stringResource(R.string.smart_summary_rating, rule.stars)
            is SmartRule.NotPlayedForDays -> stringResource(R.string.smart_summary_not_played, rule.days)
            is SmartRule.PlayedAtLeast -> stringResource(R.string.smart_summary_played, rule.count)
            is SmartRule.AddedWithinDays -> stringResource(R.string.smart_summary_added, rule.days)
            is SmartRule.Artist -> stringResource(R.string.smart_summary_artist, rule.contains.ifBlank { "…" })
        }
    }
    return parts.joinToString(" · ")
}

@Composable
internal fun SmartPlaylistRow(item: SmartPlaylistResult, open: () -> Unit) {
    val count = stringResource(R.string.track_count, item.items.size)
    MediaRow(smartPlaylistTitle(item.def), "${smartPlaylistSummary(item.def)} · $count",
        cover = { Box(it, contentAlignment = Alignment.Center) { IconBadge(R.drawable.star, 56.dp) } }, open = open)
}

@Composable
internal fun SmartPlaylistDetail(
    playlist: SmartPlaylistResult,
    playback: Playback?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    close: () -> Unit,
) {
    val queue = remember(playlist) { playlist.tracks }
    val coverUris = remember(queue) { queue.map { it.uri }.distinct() }
    val storage = musicStorage()
    var confirmDelete by remember { mutableStateOf(false) }
    val title = smartPlaylistTitle(playlist.def)
    CollectionDetail(
        title = title,
        subtitle = "${smartPlaylistSummary(playlist.def)} · ${stringResource(R.string.track_count, playlist.items.size)}",
        coverUri = queue.firstOrNull()?.uri,
        coverStyle = CoverStyle.PlaylistDetail,
        playback = playback,
        tracks = queue,
        close = close,
        coverUris = coverUris,
        playlistMenu = {
            var expanded by remember { mutableStateOf(false) }
            Box {
                AppIconButton(onClick = { expanded = true }) {
                    Icon(painterResource(R.drawable.more_horizontal), stringResource(R.string.playlist_actions))
                }
                MoreMenu(expanded, { expanded = false }) {
                    ActionMenuItem(stringResource(R.string.edit), R.drawable.edit) {
                        expanded = false
                        onEdit()
                    }
                    MenuDivider()
                    ActionMenuItem(stringResource(R.string.remove), R.drawable.delete, destructive = true) {
                        expanded = false
                        confirmDelete = true
                    }
                }
            }
        },
    ) {
        if (playlist.items.isEmpty()) {
            item("smart-empty") {
                EmptyState(R.drawable.playlists, R.string.empty_cloud, R.string.smart_empty_hint, centered = false)
            }
        }
        itemsIndexed(playlist.items, key = { _, row -> row.record.uid }) { i, row ->
            val track = row.track
            TrackRow(
                track = track,
                active = playback?.current?.mediaId == track.uri,
                downloaded = track.onlineKey?.let { it in storage.available } == true,
                status = track.onlineKey?.takeIf { it !in storage.available }?.let { stringResource(R.string.online_label) },
                record = row.record,
                play = playback?.let { controller -> { controller.start(queue, i) } },
            )
        }
    }
    if (confirmDelete) {
        GlassDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.delete_playlist)) },
            text = { Text(stringResource(R.string.smart_confirm_delete, title)) },
            confirmButton = { confirm ->
                DialogAction(stringResource(R.string.remove), destructive = true) { confirm(onDelete) }
            },
        )
    }
}
