package app.zerodb.player

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId

/** A mix of today. [lead] holds places of the most notable tracks. The [id] ends with the day. */
internal data class Mix(val id: String, val kind: MixKind, val tracks: List<Track>, val lead: List<Int>) {
    private val leading get() = lead.mapNotNull(tracks::getOrNull)

    /** Tracks whose covers may stand in the sign, the best first. More than it has bars: some have no cover. */
    val covers: List<String> get() = leading.distinctBy { it.album.ifBlank { it.uri } to mainArtist(it.artist) }
        .take(8).map { it.uri }

    /** Up to three artists for the caption. The one in the title is not repeated. */
    val artists: List<String> get() {
        val all = leading.map { mainArtist(it.artist) }.filter { it.isNotBlank() && it.lowercase() !in unknownArtists }
            .distinctBy { it.lowercase() }
        val own = (kind as? MixKind.Artist)?.name ?: return all.take(3)
        return all.filterNot { it.equals(own, ignoreCase = true) }.ifEmpty { all }.take(3)
    }

    /** The tracks that can be played now, or null if too few are left. */
    fun playable(test: (Track) -> Boolean): Mix? {
        val places = tracks.indices.filter { test(tracks[it]) }
        if (places.size < if (kind == MixKind.Discover) MIX_MIN_NET else MIX_MIN) return null
        if (places.size == tracks.size) return this
        return copy(tracks = places.map(tracks::get), lead = lead.map(places::indexOf).filter { it >= 0 })
    }
}

/** The mixes of one local [day]. [at] is when they were made: the network part, even a late one, judges by the same history. */
internal data class MixSet(val owner: String, val day: Long, val part: DayPart, val at: Long, val online: Boolean,
                           val mixes: List<Mix>,
                           /** Stamps of the shared mixes shown here, see SharedState.kt. 0: only this phone knows them. */
                           val shared: Long = 0, val partShared: Long = 0,
                           /** When the mix of the part of the day was made. */
                           val partAt: Long = at,
                           /** How much of the history of the account the mixes were made from. */
                           val basis: Long = 0)

/** Whether the history [mine] is so much fuller than the one of a set that the set has to be made again. */
internal fun fuller(mine: Long, theirs: Long) = mine >= theirs + maxOf(5, theirs / 50)

private val SharedDoc.basis get() = data.str("basis").toLongOrNull() ?: 0

internal fun Mix.timely() = kind is MixKind.PartOfDay

/** The set for [now]: the same all day, only the mix of the part of the day follows the clock. Null if there is little to tell. */
internal fun MixSet?.forNow(owner: String, now: Long, zone: ZoneId, basis: Long = 0, build: (DayPart) -> List<Mix>): MixSet? {
    val time = Instant.ofEpochMilli(now).atZone(zone)
    val day = time.toLocalDate().toEpochDay()
    val part = dayPart(time.hour)
    if (this == null || this.owner != owner || this.day != day || fuller(basis, this.basis)) {
        val mixes = build(part)
        return if (mixes.isEmpty()) null else MixSet(owner, day, part, now, online = false, mixes, basis = basis)
    }
    if (this.part == part) return this
    return copy(part = part, partShared = 0, partAt = now,
        mixes = (mixes.filterNot { it.timely() } + build(part).filter { it.timely() }).sortedBy { it.kind.rank })
}

/** Adds the answer of the network. The mix of the part of the day does not depend on it. The rest has to be whole for the account. */
internal fun MixSet.withNetwork(fresh: List<Mix>): MixSet {
    return copy(online = true, mixes = (mixes.filter { it.timely() } + fresh.filterNot { it.timely() }).sortedBy { it.kind.rank })
}

internal fun MixDraft.mix() = Mix(id, kind, picks.map { it.track }, lead)

/** For the other devices: each finds the tracks in its own way, as when the music is moved. */
internal fun Mix.share(collection: CollectionSnapshot) = buildJsonObject {
    put("id", id); put("kind", strings(kind.encode()))
    put("tracks", JsonArray(tracks.map { it.playingTrack(collection.localRecord(it)).json() }))
    put("lead", JsonArray(lead.map(::JsonPrimitive)))
}

/** Null for a kind this version does not know. */
internal suspend fun JsonObject.sharedMix(find: suspend (List<PlayingTrack>) -> List<Track>): Mix? {
    val kind = runCatching { decodeKind(strings("kind")) }.getOrNull() ?: return null
    val tracks = find(entriesOf("tracks").map { it.playingTrack() })
    return Mix(str("id"), kind, tracks, strings("lead").mapNotNull(String::toIntOrNull).filter { it in tracks.indices })
}

/** Puts the mixes of the account in the place of the own ones, unless this phone knows a much fuller history. */
internal suspend fun MixSet.adopt(cloud: CollectionSnapshot, find: suspend (List<PlayingTrack>) -> List<Track>): MixSet {
    var set = this
    val whole = cloud.shared(MIX_SET)?.takeIf { it.stamp != shared && it.data.str("day") == "$day" && !fuller(basis, it.basis) }
    if (whole != null) {
        val theirs = whole.data.entriesOf("mixes").mapNotNull { it.sharedMix(find) }.filterNot { it.timely() }
        // The later moment makes an answer of the network about the own mixes void.
        set = set.copy(shared = whole.stamp, online = true, at = maxOf(whole.stamp, at + 1),
            basis = maxOf(basis, whole.basis),
            mixes = (set.mixes.filter { it.timely() } + theirs).sortedBy { it.kind.rank })
    }
    val timely = cloud.shared(MIX_PART)?.takeIf {
        it.stamp != partShared && it.data.str("day") == "$day" && it.data.str("part") == part.name && !fuller(basis, it.basis)
    }
    if (timely != null) {
        val mix = (timely.data["mix"] as? JsonObject)?.sharedMix(find)
        set = set.copy(partShared = timely.stamp,
            mixes = (set.mixes.filterNot { it.timely() } + listOfNotNull(mix)).sortedBy { it.kind.rank })
    }
    return set
}

/**
 * Whether the own mixes may go to the other devices: only after an exchange that began when they were ready. Earlier
 * they could replace a set that has already been shown elsewhere.
 */
internal fun MixSet.maySend(synced: Long, made: Long, shared: Long) = shared == 0L && synced > 0 && synced >= made

private fun Track.encode() = buildJsonObject {
    put("uri", uri); put("title", title); put("artist", artist); put("album", album)
    put("artistId", artistId); put("albumId", albumId); put("number", number); put("duration", duration)
    put("provider", provider); put("externalId", externalId); put("isrc", isrc)
}

private fun JsonObject.long(name: String) = getValue(name).jsonPrimitive.long

private fun JsonObject.track() = Track(str("uri"), str("title"), str("artist"), str("album"), long("artistId"),
    long("albumId"), long("number").toInt(), long("duration"), str("provider"), str("externalId"), str("isrc"))

private fun MixKind.encode(): List<String> = when (this) {
    MixKind.Daily -> listOf("daily")
    is MixKind.PartOfDay -> listOf("part", part.name)
    is MixKind.Artist -> listOf("artist", name)
    is MixKind.Song -> listOf("song", title, artist)
    MixKind.Discover -> listOf("discover")
    is MixKind.Genre -> listOf("genre", name)
    MixKind.Rewind -> listOf("rewind")
}

private fun decodeKind(parts: List<String>): MixKind = when (parts[0]) {
    "daily" -> MixKind.Daily
    "part" -> MixKind.PartOfDay(DayPart.valueOf(parts[1]))
    "artist" -> MixKind.Artist(parts[1])
    "song" -> MixKind.Song(parts[1], parts[2])
    "discover" -> MixKind.Discover
    "genre" -> MixKind.Genre(parts[1])
    "rewind" -> MixKind.Rewind
    else -> error("Unknown mix")
}

private fun strings(list: Collection<String>) = JsonArray(list.map(::JsonPrimitive))
private fun JsonObject.strings(name: String) = getValue(name).jsonArray.map { it.jsonPrimitive.content }

internal fun MixSet.encode(): String = buildJsonObject {
    put("version", SET_VERSION); put("owner", owner); put("day", day); put("part", part.name); put("at", at)
    put("online", online)
    put("shared", shared); put("partShared", partShared); put("partAt", partAt); put("basis", basis)
    putJsonArray("mixes") {
        for (mix in mixes) addJsonObject {
            put("id", mix.id); put("kind", strings(mix.kind.encode()))
            put("tracks", JsonArray(mix.tracks.map { it.encode() })); put("lead", JsonArray(mix.lead.map(::JsonPrimitive)))
        }
    }
}.toString()

/** Null for anything broken: the set is simply made again. */
internal fun decodeMixSet(raw: String): MixSet? = runCatching {
    val root = Json.parseToJsonElement(raw).jsonObject
    require(root.long("version") == SET_VERSION)
    MixSet(root.str("owner"), root.long("day"), DayPart.valueOf(root.str("part")), root.long("at"),
        root.str("online").toBoolean(), root.entriesOf("mixes").map { mix ->
            Mix(mix.str("id"), decodeKind(mix.strings("kind")), mix.entriesOf("tracks").map { it.track() },
                mix.strings("lead").map(String::toInt))
        }, root.str("shared").toLongOrNull() ?: 0, root.str("partShared").toLongOrNull() ?: 0,
        root.str("partAt").toLongOrNull() ?: root.long("at"), root.str("basis").toLongOrNull() ?: 0)
}.getOrNull()

// Records come from devices in any language.
private val unknownArtists = setOf("<unknown>", "unknown artist", "неизвестный исполнитель")

/**
 * The listener as the account knew them before [until]: songs that have been played or liked, and nothing that only this
 * phone knows. What it can play and which files it has is a matter of showing a mix, not of making it.
 */
internal fun mixTaste(cloud: CollectionSnapshot, until: Long, zone: ZoneId, disliked: Set<SongKey> = emptySet(),
                      unwanted: Set<SongKey> = emptySet()): MixTaste {
    val liked = cloud.favorites.associate { it.text("recording") to it.number("created_at", it.updated) }
        .filterValues { it < until }
    val played = cloud.history.filter { it.number("played_at", it.updated) < until }
    val known = liked.keys + played.map { it.text("recording") }
    val places = HashMap<String, Int>()
    val rows = ArrayList<MixRow>()
    for (record in cloud.records.values) {
        if (record.uid !in known) continue
        val track = record.onlineTrack().let { if (it.artist.lowercase() in unknownArtists) it.copy(artist = "") else it }
        places[record.uid] = rows.size
        rows += MixRow(track, favoriteAt = liked[record.uid], playable = track.title.isNotBlank())
    }
    val listens = played.mapNotNull { row ->
        MixListen(places[row.text("recording")] ?: return@mapNotNull null, row.number("played_at", row.updated),
            row.number("listened_ms"), row.text("completed") == "true")
    }
    return MixTaste(until, zone, rows, listens, disliked, unwanted)
}

/** Counted listens and likes before [until]: how full the history of the account is here. */
internal fun mixBasis(cloud: CollectionSnapshot, until: Long): Long =
    cloud.favorites.count { it.number("created_at", it.updated) < until } + cloud.history.count {
        it.number("played_at", it.updated) < until && (it.text("completed") == "true" || it.number("listened_ms") >= 30_000)
    }.toLong()

/** Raised when the rules change: the set is made again at once instead of tomorrow. */
private const val SET_VERSION = 3L
private const val NETWORK_RETRY_MS = 60_000L

/**
 * "Mixes for you" on the home screen: made once a day, first from the own music, then with tracks from the network. They
 * belong to the account: every device would make the same ones from what the account knew when the day began, so it does not
 * matter which one does. The set is kept in the account and shown by all; a much fuller history makes it anew.
 */
internal class Mixes(private val app: ZeroApplication) {
    private val file = File(app.filesDir, "mixes.json")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var set: MixSet? = null
    private var loaded = false
    private var work: Job? = null
    private var again = false
    private var retryAt = 0L
    /** For mixes made at this moment an exchange has been asked for. */
    private var askedFor = 0L

    /** What the section shows. Empty: there is no section. */
    var shown by mutableStateOf(emptyList<Mix>())
        private set

    /** Call when the home screen comes up and when what it depends on changes. Cheap if nothing has to be done. */
    fun refresh() {
        if (set != null && set?.owner != app.collection.owner) {
            // Nothing of another account may stay on the screen.
            work?.cancel()
            set = null
            loaded = false
            shown = emptyList()
        }
        if (work?.isActive == true) {
            again = true
            return
        }
        work = scope.launch {
            do {
                again = false
                update()
            } while (again)
        }
    }

    fun open(id: String): Mix? = shown.find { it.id == id }

    private suspend fun update() {
        val owner = app.collection.owner ?: return
        if (!loaded) {
            set = withContext(Dispatchers.IO) { runCatching { decodeMixSet(file.readText()) }.getOrNull() }
            loaded = true
        }
        if (set?.owner != owner) set = null
        show()
        // The rows of the account are still being read from the database.
        if (app.collection.snapshot.records.isEmpty()) return
        val device = app.deviceLibrary.state.value
        // Without the music of the phone its songs would play from the network all day.
        if (device.granted && device.library == null && !device.failed) return
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val before = set
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toEpochDay()
        // A set made from half of the history would stay for the whole day.
        val cloud = app.collection.snapshot
        val basis = withContext(Dispatchers.Default) { mixBasis(cloud, dayStart(now, zone)) }
        val there = cloud.shared(MIX_SET)?.let { it.data.str("day") == "$today" && !fuller(basis, it.basis) } == true
        if (before?.day != today && app.collection.running && !there) return
        // The account has the mixes of today: only the one of the part of the day is still to be made.
        val part = dayPart(Instant.ofEpochMilli(now).atZone(zone).hour)
        val base = if (before?.day == today || !there) before else
            MixSet(owner, today, DayPart.entries.first { it != part }, now, online = true, emptyList(), basis = basis)
        val next = withContext(Dispatchers.Default) {
            base.forNow(owner, now, zone, basis) { part ->
                taste(cloud, now, zone).let { taste -> assembleMixes(taste, taste.plan(), null, part).map { it.mix() } }
            }?.adopt(cloud, app::here)
        }
        if (app.collection.owner != owner) return
        if (next != before) {
            set = next
            save()
            show()
        }
        addNetwork(zone)
        send(zone)
    }

    /** Puts the mixes made here into the account, unless it has some that are as good. */
    private fun send(zone: ZoneId) {
        var current = set ?: return
        val collection = app.collection
        val cloud = collection.snapshot
        if (current.owner != collection.owner) return
        val now = Instant.now().atZone(zone)
        val synced = collection.syncedFrom
        if ((current.shared == 0L || current.partShared == 0L) && synced < maxOf(current.at, current.partAt)) {
            // The end of the exchange brings the home screen here again.
            if (askedFor != maxOf(current.at, current.partAt)) collection.request()
            askedFor = maxOf(current.at, current.partAt)
        }
        if (now.toLocalDate().toEpochDay() != current.day) return
        val day = "${current.day}"
        val (timely, whole) = current.mixes.partition { it.timely() }
        if (current.maySend(synced, current.at, current.shared) && (current.online || !cloud.onlineMetadata) && whole.isNotEmpty() &&
            cloud.shared(MIX_SET).let { it == null || it.data.str("day") != day || fuller(current.basis, it.basis) }) {
            current = current.copy(shared = collection.share(MIX_SET, buildJsonObject {
                put("day", current.day)
                put("mixes", JsonArray(whole.map { it.share(cloud) }))
                put("basis", current.basis)
            }))
        }
        val part = cloud.shared(MIX_PART)
        if (current.maySend(synced, current.partAt, current.partShared) && dayPart(now.hour) == current.part &&
            (part == null || part.data.str("day") != day || part.data.str("part") != current.part.name || fuller(current.basis, part.basis))) {
            current = current.copy(partShared = collection.share(MIX_PART, buildJsonObject {
                put("day", current.day)
                put("part", current.part.name)
                put("mix", timely.firstOrNull()?.share(cloud) ?: JsonNull)
                put("basis", current.basis)
            }))
        }
        if (current != set) {
            set = current
            save()
        }
    }

    private suspend fun addNetwork(zone: ZoneId) {
        val current = set ?: return
        if (current.online || !app.collection.snapshot.onlineMetadata || System.currentTimeMillis() < retryAt) return
        val fresh = try {
            withContext(Dispatchers.Default) {
                val taste = taste(app.collection.snapshot, current.at, zone)
                val plan = taste.plan()
                assembleMixes(taste, plan, search(plan, current.day), current.part).map { it.mix() }
            }
        } catch (failure: IOException) {
            Log.i("ZeroDBMixes", "The network did not answer: ${failure.javaClass.simpleName}")
            retryAt = System.currentTimeMillis() + NETWORK_RETRY_MS
            return
        }
        val latest = set ?: return
        // The day or the account may have changed while the network was answering.
        if (latest.at != current.at || latest.owner != app.collection.owner || !app.collection.snapshot.onlineMetadata) return
        set = latest.withNetwork(fresh)
        save()
        show()
    }

    /** Throws [IOException] if most questions are left without an answer. */
    private suspend fun search(plan: MixPlan, day: Long): MixAnswers = coroutineScope {
        fun ranked(lists: List<List<WaveCandidate>>) =
            lists.flatMap { list -> list.mapIndexed { place, row -> row.track to 1 / (1 + .15 * place) } }
        fun <T> ask(question: suspend () -> T) = async {
            try {
                Result.success(question())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        }
        val radios = plan.radios.map { song -> ask { song.key to SongRadio.around(song.row.track.copy(artist = song.artist)) } }
        val artists = plan.seeds.map { (key, name) ->
            ask { key to WaveCatalog.songs(name, own = 12, related = 8, each = 5, nearest = 14) { near, count -> pickRelated(day, near, count) } }
        }
        val answers = artists.awaitAll()
        val alike = radios.awaitAll()
        if ((answers + alike).count { it.isFailure } * 2 > answers.size + alike.size) throw IOException()
        MixAnswers(answers.mapNotNull { it.getOrNull() }.mapNotNull { (key, songs) ->
            songs?.let { key to MixNet(ranked(listOf(it.own)), ranked(it.related)) }
        }.toMap(), alike.mapNotNull { it.getOrNull() }.toMap())
    }

    private fun dayStart(now: Long, zone: ZoneId) =
        Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()

    private fun taste(cloud: CollectionSnapshot, now: Long, zone: ZoneId): MixTaste {
        val disliked = app.wave.dislikedTracks.flatMapTo(HashSet()) { songForms(it[0], it[1]) }
        val start = dayStart(now, zone)
        val before = mixTaste(cloud, start, zone, disliked, app.wave.memory.unwanted(start - 1))
        // The account has only begun to fill: there is no need to wait for tomorrow.
        return if (before.enough) before else mixTaste(cloud, now, zone, disliked, app.wave.memory.unwanted(now))
    }

    private fun playable(): (Track) -> Boolean {
        val device = app.deviceLibrary.state.value
        val files = device.library?.tracks?.mapTo(HashSet()) { it.uri }
        val jamendo = app.music.jamendoClientId().isNotEmpty()
        return { track ->
            if (track.uri.isOnlineMediaId()) track.provider != JAMENDO || jamendo
            else if (files != null) track.uri in files else device.granted
        }
    }

    private suspend fun show() {
        val current = set
        val cloud = app.collection.snapshot
        // Mixes made here name the tracks of the account: play them with the files of this phone where it has them.
        val mixes = current?.mixes.orEmpty().map { mix ->
            if (current == null || (if (mix.timely()) current.partShared else current.shared) != 0L) mix
            else mix.copy(tracks = app.here(mix.tracks.map { it.playingTrack(cloud.localRecord(it)) }))
        }
        val next = if (mixes.isEmpty()) mixes else withContext(Dispatchers.Default) {
            val test = playable()
            mixes.mapNotNull { it.playable(test) }
        }
        if (next != shown) shown = next
    }

    private fun save() {
        val current = set
        scope.launch(saving) {
            // A file cut short by a sudden stop is read as no set at all.
            runCatching { if (current == null) file.delete() else file.writeText(current.encode()) }
                .onFailure { Log.w("ZeroDBMixes", "Could not save the mixes", it) }
        }
    }

    private companion object {
        val saving = Dispatchers.IO.limitedParallelism(1)
    }
}
