package app.zerodb.player

import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

// Rules of "Mixes for you", the same as in crates/core/src/service/mixes/pick.rs of the desktop, held together by
// mix_parity.json. Pure functions: chance comes only from the day, the name of a mix and the song itself, so the same data
// give the same set on every device.

internal const val MIX_SIZE = 30
/** A mix with tracks from the network, and "Discover", is not shown shorter than this. */
internal const val MIX_MIN_NET = 20
internal const val MIX_MIN = 8
internal const val MIX_MIN_LISTENS = 10
/** Tracks of one artist: familiar, similar and new ones. */
private const val CAP = 4
private const val CAP_RELATED = 3
private const val CAP_NEW = 2
/** Own tracks in the mix of an artist when there is something to dilute them with, and when there is not. */
private const val OWN = 12
private const val OWN_ALONE = 25
/** Tracks merely played nearby in the mix of an artist: they are heard together but do not have to be alike. */
private const val NEIGHBOURS = 5
private const val ARTIST_MIXES = 3
private const val TRACK_MIXES = 2
private const val NET_ARTISTS = 5
private const val LANDMARKS = 8
private const val ARTIST_RADIOS = 2
/** Weight of the popular tracks of similar artists next to the radio of a song, which is about four times as exact. */
private const val RELATED = .3
private const val MIN_ARTIST_PLAYS = 4
private const val REPEATS = 3
private const val SESSION_MS = 30 * 60_000L
private const val SAME_SHARE = .6
/** A track that is already in another mix is taken this much less often. */
private const val REUSE = .4
private const val COUNTED_MS = 30_000L
private const val DAY_MS = 86_400_000L

/** What a mix is made of. The title and the caption come from the screen. */
internal sealed interface MixKind {
    /** Place in the order of the section. */
    val rank: Int

    data object Daily : MixKind { override val rank = 0 }
    data class PartOfDay(val part: DayPart) : MixKind { override val rank get() = 1 }
    data class Artist(val name: String) : MixKind { override val rank get() = 2 }
    data class Song(val title: String, val artist: String) : MixKind { override val rank get() = 3 }
    data object Discover : MixKind { override val rank = 4 }
    data class Genre(val name: String) : MixKind { override val rank get() = 5 }
    data object Rewind : MixKind { override val rank = 6 }
}

private val wholeNames = setOf("earth, wind & fire", "crosby, stills & nash", "crosby, stills, nash & young",
    "emerson, lake & palmer")
private val joiners = listOf(" feat. ", " feat ", " ft. ", " ft ", " featuring ", " (feat", " (ft", ";", " / ", ", ")
private val junkGenres = setOf("other", "unknown", "misc", "music", "genre", "другое", "неизвестно", "музыка")
private val guests = Regex("""\s[(\[](feat|ft\.)[^)\]]*[)\]]?""")

/** "A, B" and "A feat. B" are A. A comma inside a name, as in "Tyler, The Creator", does not count. */
internal fun mainArtist(name: String): String {
    val whole = name.trim().removeSuffix(" - Topic")
    if (whole.lowercase() in wholeNames) return whole
    val end = joiners.mapNotNull { joiner ->
        whole.indexOf(joiner, ignoreCase = true).takeIf {
            it > 0 && !(joiner == ", " && whole.startsWith("the ", it + 2, ignoreCase = true))
        }
    }.minOrNull() ?: whole.length
    return whole.take(end).trim()
}

/** One song in all its copies: the title without guests and the main artist. */
internal data class SongKey(val title: String, val artist: String)

internal fun songKey(title: String, artist: String): SongKey {
    val (name, main) = trackKey(title, mainArtist(artist))
    return SongKey(name.replace(guests, "").trim(), main)
}

/** "Rock; Pop" is Rock. Empty if the tag says nothing. */
internal fun firstGenre(tag: String): String =
    tag.split(';', ',', '\u0000').first().trim().takeUnless { it.lowercase() in junkGenres }.orEmpty()

/** A copy of a song in the collection or in the music of the phone. An unknown artist is an empty one. */
internal class MixRow(val track: Track, val genre: String = "", val favoriteAt: Long? = null,
                      val playable: Boolean = true, val local: Boolean = false)

internal class MixListen(val row: Int, val at: Long, val listenedMs: Long, val completed: Boolean)

internal class MixSong(val key: SongKey, var row: MixRow) {
    var genre = firstGenre(row.genre)
    var favoriteAt = row.favoriteAt
    var plays = 0
    var completed = 0
    var skips = 0
    var lastAt = 0L
    /** Listens of the last 60 days. Recent and finished ones weigh more. */
    var heat = 0.0
    var rejected = false

    val artist get() = mainArtist(row.track.artist)
    val usable get() = row.playable && !rejected
    val heard get() = plays + skips > 0
}

private class Play(val song: MixSong, val at: Long, val weight: Double)

/** Whom to ask the network about, decided before going there. */
internal class MixPlan(val artists: List<SongKey>, val songs: List<MixSong>, val more: List<SongKey>, val genre: String?,
                       /** Dear songs of different artists: new music is what several of them lead to. */
                       val landmarks: List<MixSong>, val artistSongs: Map<String, List<MixSong>>) {
    /** Songs to ask the radio about. */
    val radios: List<MixSong> = (songs + landmarks + artistSongs.values.flatten()).distinctBy { it.key }

    /** Artists as key and name. */
    val seeds: List<Pair<String, String>> = (artists.map { it.artist to it.title } +
        songs.map { it.key.artist to it.artist } + more.map { it.artist to it.title }).distinctBy { it.first }
}

/** Answer about one artist: the popular tracks of the artist and of similar ones, with weights. */
internal class MixNet(val own: List<Pair<Track, Double>>, val related: List<Pair<Track, Double>>)

/** All answers: about artists by key, and tracks alike to a song, the closest first. */
internal class MixAnswers(val artists: Map<String, MixNet>, val radios: Map<SongKey, List<Track>> = emptyMap())

internal class MixPick(val track: Track, val key: SongKey, val weight: Double, val fromNet: Boolean)

internal class MixDraft(val id: String, val kind: MixKind, val picks: List<MixPick>) {
    /** Places of the most notable tracks, for the covers and the caption. */
    val lead: List<Int> get() {
        // The mix of an artist is represented by similar ones, not by what merely played nearby.
        val order = picks.indices.sortedWith(compareBy<Int> { kind is MixKind.Artist && !picks[it].fromNet }
            .thenByDescending { picks[it].weight })
        return if (kind is MixKind.Song || kind is MixKind.Artist) listOf(0) + (order - 0) else order
    }
}

private fun decay(days: Double, halfLife: Double) = .5.pow(days / halfLife)

/** All that is known about the listener at [now]. [disliked] songs come under all forms of their titles. */
internal class MixTaste(private val now: Long, private val zone: ZoneId, rows: List<MixRow>, listens: List<MixListen>,
                        private val disliked: Set<SongKey> = emptySet(),
                        private val unwanted: Set<SongKey> = emptySet()) {
    val day = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toEpochDay()
    private val index = LinkedHashMap<SongKey, MixSong>()
    private val plays: List<Play>
    val songs: Collection<MixSong> get() = index.values
    val enough get() = plays.count { it.weight > 0 } >= MIX_MIN_LISTENS

    init {
        val places = rows.map(::add)
        plays = listens.sortedBy { it.at }.map { listen ->
            val song = places[listen.row]
            val counted = listen.listenedMs >= COUNTED_MS || listen.completed
            val weight = if (listen.completed) 1.0 else if (counted) .5 else 0.0
            song.lastAt = maxOf(song.lastAt, listen.at)
            if (counted) song.plays++ else song.skips++
            if (listen.completed) song.completed++
            val days = daysAgo(listen.at)
            if (days < 60) song.heat += weight * decay(days, 14.0)
            Play(song, listen.at, weight)
        }
        for (song in songs) {
            song.rejected = song.skips >= 3 && song.completed == 0 && song.skips > 2 * song.plays ||
                song.key in disliked || songForms(song.row.track.title, song.row.track.artist).any { it in disliked }
        }
    }

    /** Another copy of a known song joins it, and the better of the two will play. */
    private fun add(row: MixRow): MixSong {
        val key = songKey(row.track.title, row.track.artist)
        val song = index[key] ?: return MixSong(key, row).also { index[key] = it }
        val old = song.row
        if (row.playable && (!old.playable || row.local && !old.local)) song.row = row
        song.favoriteAt = listOfNotNull(song.favoriteAt, row.favoriteAt).maxOrNull()
        if (song.genre.isEmpty()) song.genre = firstGenre(row.genre)
        return song
    }

    fun find(key: SongKey) = index[key]

    private val forms = HashMap<SongKey, MixSong>().apply {
        for (song in songs) songForms(song.row.track.title, song.row.track.artist).forEach { putIfAbsent(it, song) }
    }
    private val versions = songs.filter { it.plays > 0 || it.favoriteAt != null }
        .flatMap { trackVersions(it.row.track.title, it.row.track.artist) }.groupingBy { it }.eachCount()
        .filterValues { it >= 2 }.keys

    /** The own copy of a track from the network, under whatever name and version it comes. */
    fun find(track: Track): MixSong? =
        find(songKey(track.title, track.artist)) ?: songForms(track.title, track.artist).firstNotNullOfOrNull(forms::get)

    /** Whether a new track may be offered at all. */
    fun welcomes(track: Track) = track.hasSongLength() && baseSong(track.title, track.artist).let { it !in unwanted && it !in disliked } &&
        trackVersions(track.title, track.artist).all { it in versions }

    fun chance(mix: String) = MixChance("$day\n$mix")

    fun daysAgo(at: Long) = (now - at).coerceAtLeast(0) / DAY_MS.toDouble()

    /** How dear a song is now. The root keeps a hundred repeats from pushing out everything else. */
    fun love(song: MixSong) = sqrt(song.heat) + (song.favoriteAt?.let { .4 + .8 * decay(daysAgo(it), 30.0) } ?: 0.0)

    fun plan(): MixPlan {
        // Artists by the listens of the last 60 days.
        val warm = plays.filter { it.weight > 0 && daysAgo(it.at) < 60 && it.song.key.artist.isNotEmpty() }
            .groupBy { it.song.key.artist }
        val names = warm.mapValues { it.value.first().song.artist }
        val top = warm.map { (key, list) -> key to list.sumOf { it.weight * decay(daysAgo(it.at), 30.0) } }
            .sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first })
        // The favourite always comes first, the others change from day to day among the next five.
        val strong = top.filter { warm.getValue(it.first).size >= MIN_ARTIST_PLAYS }.take(6)
        val chance = chance("artists")
        val artists = (strong.take(1) + strong.drop(1).sortedBy { chance.lot(it.second, "", it.first) }).take(ARTIST_MIXES)
            .map { SongKey(names.getValue(it.first), it.first) }

        val recent = plays.filter { it.weight > 0 && daysAgo(it.at) < 14 }.groupBy { it.song.key }
        val busy = artists.mapTo(HashSet()) { it.artist }
        val seeds = songs.filter { it.usable && it.key.artist.isNotEmpty() }.mapNotNull { song ->
            val heard = recent[song.key].orEmpty()
            val liked = song.favoriteAt?.takeIf { daysAgo(it) < 7 }
            if (heard.size < REPEATS && liked == null) return@mapNotNull null
            Triple(song, heard.sumOf { it.weight } + if (liked != null) 2 else 0, maxOf(song.lastAt, liked ?: 0))
        }.sortedWith(compareByDescending<Triple<MixSong, Double, Long>> { it.second }.thenByDescending { it.third }
            .thenBy { it.first.key.title }.thenBy { it.first.key.artist })
            .map { it.first }.filter { busy.add(it.key.artist) }.take(TRACK_MIXES)

        // Further favourites: by listens, then by the number of likes.
        val dear = songs.filter { it.favoriteAt != null && it.key.artist.isNotEmpty() }.groupBy { it.key.artist }
        val more = (top.map { SongKey(names.getValue(it.first), it.first) } +
            dear.entries.sortedWith(compareByDescending<Map.Entry<String, List<MixSong>>> { it.value.size }.thenBy { it.key })
                .map { SongKey(it.value.first().artist, it.key) })
            .filter { busy.add(it.artist) }.take(NET_ARTISTS - artists.size)
        fun dearest(list: List<MixSong>) = list.filter { it.usable && it.key.artist.isNotEmpty() && love(it) > 0 }
            .sortedWith(compareByDescending<MixSong> { love(it) }.thenBy { it.key.title }.thenBy { it.key.artist })
        val fate = chance("landmarks")
        val landmarks = dearest(songs.toList()).distinctBy { it.key.artist }.take(LANDMARKS * 5 / 2)
            .sortedBy { fate.lot(love(it), it.key.title, it.key.artist) }.take(LANDMARKS)
        val artistSongs = artists.associate { artist ->
            artist.artist to dearest(songs.filter { it.key.artist == artist.artist }).take(ARTIST_RADIOS)
        }
        val genre = songs.filter { it.genre.isNotEmpty() && it.usable && love(it) > 0 }.groupBy { it.genre.lowercase() }
            .values.filter { it.size >= 3 }.maxByOrNull { group -> group.sumOf(::love) }?.first()?.genre
        return MixPlan(artists, seeds, more, genre, landmarks, artistSongs)
    }

    /** Alike by the own history: what played near the [seeds], and the same genre. */
    fun neighbours(seeds: Set<MixSong>, artist: String): List<Pair<MixSong, Double>> {
        val near = HashMap<MixSong, Double>()
        plays.forEachIndexed { place, play ->
            if (play.weight <= 0 || play.song !in seeds) return@forEachIndexed
            fun count(other: Play): Boolean {
                if (abs(other.at - play.at) > SESSION_MS) return false
                if (other.weight > 0) near[other.song] = (near[other.song] ?: 0.0) + 1
                return true
            }
            var before = place - 1
            while (before >= 0 && count(plays[before])) before--
            var after = place + 1
            while (after < plays.size && count(plays[after])) after++
        }
        val genre = songs.filter { it.key.artist == artist && it.genre.isNotEmpty() }
            .groupingBy { it.genre.lowercase() }.eachCount().maxByOrNull { it.value }?.key
        return songs.filter { it.usable && it.key.artist != artist }.mapNotNull { song ->
            // What always plays is a neighbour of everything.
            var weight = (near[song] ?: 0.0) / sqrt(song.plays.coerceAtLeast(1).toDouble())
            if (genre != null && song.genre.lowercase() == genre) weight += .3
            if (weight > 0) song to weight else null
        }
    }

    /** What is heard in this [part] of the day, or null if it is the same as at any other time. */
    fun heardIn(part: DayPart): List<Pair<MixSong, Double>>? {
        val counted = plays.filter { it.weight > 0 && daysAgo(it.at) < 90 }
        fun time(play: Play) = Instant.ofEpochMilli(play.at).atZone(zone)
        val (here, elsewhere) = counted.partition { dayPart(time(it).hour) == part }
        if (here.size < 20 || elsewhere.size < 20 || here.distinctBy { time(it).toLocalDate() }.size < 3) return null
        fun shares(list: List<Play>) = list.groupingBy { it.song.key.artist }.eachCount()
            .mapValues { it.value / list.size.toDouble() }
        val inside = shares(here)
        val outside = shares(elsewhere)
        val artists = inside.keys + outside.keys
        // 0: the same artists, 1: nothing in common. Small numbers differ by chance, so more artists need a larger gap.
        val gap = artists.sumOf { abs((inside[it] ?: 0.0) - (outside[it] ?: 0.0)) } / 2
        val noise = .4 * (sqrt(artists.size / here.size.toDouble()) + sqrt(artists.size / elsewhere.size.toDouble()))
        if (gap < (.2 + noise).coerceAtMost(.85)) return null
        return here.groupBy { it.song }.filterKeys { it.usable }.map { (song, list) ->
            val weight = list.sumOf { it.weight * decay(daysAgo(it.at), 30.0) }
            // A song kept for this time matters more than one that always plays.
            song to sqrt(weight) * (.2 + list.size / song.plays.coerceAtLeast(1).toDouble())
        }
    }
}

/** The chance of one mix. Every song has its own, whatever the order of the questions. */
internal class MixChance(private val name: String) {
    /** From 0, which does not come up, to 1. */
    fun unit(title: String, artist: String): Double =
        ((textHash("$name\n$title\n$artist") ushr 11) + 1).toDouble() / (1L shl 53).toDouble()

    fun unit(key: SongKey) = unit(key.title, key.artist)

    /** Lot for a weighted choice without return: the smaller, the earlier. */
    fun lot(weight: Double, title: String, artist: String) = -ln(unit(title, artist)) / weight.coerceAtLeast(1e-6)
}

/** Up to [count] of the similar artists [near]: other ones every day, the same on all devices. */
internal fun pickRelated(day: Long, near: List<Long>, count: Int): List<Long> {
    val chance = MixChance("$day\nrelated")
    return near.sortedBy { chance.unit("$it", "") }.take(count)
}

private class Taken {
    val keys = HashSet<SongKey>()
    /** Another version of a song is the same song. */
    val bases = HashSet<SongKey>()
    val artists = HashMap<String, Int>()
}

/** Up to [count] tracks by chance, the heavier the likelier, and not more than [cap] of one artist. */
private fun choose(pool: List<MixPick>, count: Int, cap: Int, taken: Taken, chance: MixChance): List<MixPick> {
    val picks = ArrayList<MixPick>()
    for (pick in pool.sortedBy { chance.lot(it.weight, it.key.title, it.key.artist) }) {
        if (picks.size >= count) break
        val used = taken.artists[pick.key.artist] ?: 0
        val base = baseSong(pick.track.title, pick.track.artist)
        if (used >= cap || base in taken.bases || !taken.keys.add(pick.key)) continue
        taken.bases += base
        taken.artists[pick.key.artist] = used + 1
        picks += pick
    }
    return picks
}

/** Order without the same artist twice in a row while there are others. [last] stands before the list. */
internal fun spread(picks: List<MixPick>, last: String?, chance: MixChance): List<MixPick> {
    val groups = picks.groupBy { it.key.artist }.toSortedMap().mapValues { ArrayDeque(it.value.sortedBy { pick -> chance.unit(pick.key) }) }
    val result = ArrayList<MixPick>()
    var previous = last
    while (result.size < picks.size) {
        val left = picks.size - result.size
        val live = groups.filterValues { it.isNotEmpty() }
        val free = live.filterKeys { it != previous }.ifEmpty { live }
        // An artist who makes up half of the rest has to go now, or a tail of the same name remains.
        val next = free.entries.find { it.value.size * 2 > left }?.key ?: run {
            val total = free.values.sumOf { it.size }
            var at = (chance.unit("", "$left") * total).toInt().coerceAtMost(total - 1)
            free.entries.first { at -= it.value.size; at < 0 }.key
        }
        result += groups.getValue(next).removeFirst()
        previous = next
    }
    return result
}

/** A short mix goes without the tracks from the network, and a very short one is not needed at all. */
private fun settle(picks: List<MixPick>): List<MixPick>? =
    (if (picks.size < MIX_MIN_NET) picks.filterNot { it.fromNet } else picks).takeIf { it.size >= MIX_MIN }

/** Remembers what has gone into the mixes, so that they do not repeat each other. */
private class MixBuilder(private val taste: MixTaste, private val plan: MixPlan, private val net: MixAnswers?) {
    private val used = HashMap<SongKey, Int>()
    val mixes = ArrayList<MixDraft>()

    private fun pick(track: Track, key: SongKey, weight: Double, fromNet: Boolean) =
        MixPick(track, key, weight * REUSE.pow(used[key] ?: 0), fromNet)

    private fun pick(song: MixSong, weight: Double) = pick(song.row.track, song.key, weight, fromNet = false)

    /** A known song plays in the own copy, a rejected one is not taken. */
    private fun remote(track: Track, weight: Double, unheard: Boolean = false): MixPick? {
        val key = songKey(track.title, track.artist)
        val song = taste.find(track) ?: return if (taste.welcomes(track)) pick(track, key, weight, fromNet = true) else null
        if (song.rejected || unheard && (song.heard || song.favoriteAt != null)) return null
        return if (song.row.playable) pick(song, weight) else pick(track, key, weight, fromNet = true)
    }

    private fun push(id: String, kind: MixKind, picks: List<MixPick>) {
        val keys = picks.mapTo(HashSet()) { it.key }
        if (mixes.any { mix -> mix.picks.count { it.key in keys } >= SAME_SHARE * minOf(mix.picks.size, picks.size) }) return
        keys.forEach { used[it] = (used[it] ?: 0) + 1 }
        mixes += MixDraft("$id@${taste.day}", kind, picks)
    }

    /** Tracks that [songs] and [artists] lead to. What several of them agree on weighs far more than a single hint. */
    private fun advised(songs: Collection<MixSong>, artists: Collection<String>): List<Pair<Track, Double>> {
        val answers = net ?: return emptyList()
        val sums = LinkedHashMap<SongKey, Pair<Track, Double>>()
        fun add(tracks: List<Pair<Track, Double>>) = tracks.distinctBy { baseSong(it.first.title, it.first.artist) }
            .forEach { (track, weight) ->
                val key = baseSong(track.title, track.artist)
                val old = sums[key]
                sums[key] = (old?.first ?: track) to (old?.second ?: 0.0) + weight
            }
        for (song in songs) add(answers.radios[song.key].orEmpty().mapIndexed { place, track -> track to 41.0 / (41 + place) })
        for (artist in artists) add(answers.artists[artist]?.related.orEmpty().map { it.first to it.second * RELATED })
        return sums.values.map { it.first to it.second.pow(3) }
    }

    fun daily() {
        val chance = taste.chance("daily")
        val familiar = taste.songs.filter { it.usable }.map { pick(it, taste.love(it)) }.filter { it.weight > 0 }
        val near = plan.seeds.map { it.first }.toSet()
        val fresh = net?.let { advised(plan.radios, near).mapNotNull { remote(it.first, it.second, unheard = true) } } ?: taste.songs.filter { it.usable && !it.heard && it.favoriteAt == null && it.key.artist in near }
            .map { pick(it, 1.0) }
        val taken = Taken()
        val picks = choose(familiar, MIX_SIZE * 7 / 10, CAP, taken, chance).toMutableList()
        picks += choose(fresh, picks.size * 3 / 7, CAP_NEW, taken, chance)
        picks += choose(familiar, MIX_SIZE - picks.size, CAP, taken, chance)
        push("daily", MixKind.Daily, spread(settle(picks) ?: return, null, chance))
    }

    fun part(part: DayPart) {
        val id = part.name.lowercase()
        val chance = taste.chance(id)
        val pool = (taste.heardIn(part) ?: return).map { pick(it.first, it.second) }
        val picks = settle(choose(pool, MIX_SIZE, CAP, Taken(), chance)) ?: return
        push("part:$id", MixKind.PartOfDay(part), spread(picks, null, chance))
    }

    /** Songs of the artist: familiar, not yet heard, popular in the network. Deezer also gives songs under another name. */
    private fun ownPool(artist: String) = taste.songs.filter { it.key.artist == artist && it.usable }.map {
        pick(it, if (it.heard || it.favoriteAt != null) 1 + taste.love(it) else .6)
    } + net?.artists?.get(artist)?.own.orEmpty().mapNotNull { remote(it.first, .7 * it.second) }

    private fun nearPool(seeds: Set<MixSong>, artist: String) =
        taste.neighbours(seeds, artist).map { pick(it.first, it.second) }

    private fun similarPool(songs: List<MixSong>, artist: String) = advised(songs, listOf(artist))
        .mapNotNull { remote(it.first, it.second) }.filter { it.key.artist != artist }

    fun artist(name: String, artist: String) {
        val id = "artist:$artist"
        val chance = taste.chance(id)
        val own = ownPool(artist)
        val ownKeys = own.mapTo(HashSet()) { it.key }
        val near = nearPool(taste.songs.filterTo(HashSet()) { it.key.artist == artist }, artist)
        val similar = similarPool(plan.artistSongs[artist].orEmpty(), artist)
        val taken = Taken()
        val picks = choose(own, OWN, Int.MAX_VALUE, taken, chance).toMutableList()
        // Without the artist it is not their mix.
        if (picks.size < 3) return
        picks += choose(near, if (similar.isEmpty()) MIX_SIZE - OWN else NEIGHBOURS, CAP_RELATED, taken, chance)
        picks += choose(similar, MIX_SIZE - picks.size, CAP_RELATED, taken, chance)
        picks += choose(own, OWN_ALONE - picks.size, Int.MAX_VALUE, taken, chance)
        val settled = settle(picks) ?: return
        if (settled.count { it.key in ownKeys } < 3) return
        val first = settled.filter { it.key.artist == artist }.minByOrNull { chance.unit(it.key) }
        push(id, MixKind.Artist(name), if (first == null) spread(settled, null, chance)
            else listOf(first) + spread(settled - first, artist, chance))
    }

    fun song(seed: MixSong) {
        val artist = seed.key.artist
        val id = "song:$artist:${seed.key.title}"
        val chance = taste.chance(id)
        val first = pick(seed, 1.0)
        val taken = Taken().apply {
            keys += seed.key
            bases += baseSong(seed.row.track.title, seed.row.track.artist)
            artists[artist] = 1
        }
        val picks = mutableListOf(first)
        picks += choose(ownPool(artist), 3, CAP, taken, chance)
        val similar = similarPool(listOf(seed), artist)
        val near = nearPool(setOf(seed), artist)
        // First what is alike to the song itself, then a little of what played nearby. The rest comes from both, so
        // without the network the mix is all neighbours.
        for ((pool, most) in listOf(similar to MIX_SIZE - NEIGHBOURS - picks.size, near to NEIGHBOURS, similar to MIX_SIZE, near to MIX_SIZE)) {
            picks += choose(pool, minOf(most, MIX_SIZE - picks.size), CAP_RELATED, taken, chance)
        }
        val rest = (settle(picks) ?: return) - first
        push(id, MixKind.Song(seed.row.track.title, seed.artist), listOf(first) + spread(rest, artist, chance))
    }

    fun discover() {
        val heard = taste.songs.filter { it.heard }.mapTo(HashSet()) { it.key.artist }
        val pool = advised(plan.radios, plan.seeds.map { it.first }).mapNotNull { (track, weight) ->
            val key = songKey(track.title, track.artist)
            if (taste.find(track) != null || !taste.welcomes(track)) null
            else pick(track, key, if (key.artist in heard) .4 * weight else weight, fromNet = true)
        }
        val chance = taste.chance("discover")
        val picks = choose(pool, MIX_SIZE, CAP_RELATED, Taken(), chance)
        if (picks.size >= MIX_MIN_NET) push("discover", MixKind.Discover, spread(picks, null, chance))
    }

    fun genre(name: String) {
        val id = "genre:${name.lowercase()}"
        val chance = taste.chance(id)
        val pool = taste.songs.filter { it.usable && it.genre.equals(name, ignoreCase = true) }
            .map { pick(it, .2 + taste.love(it)) }
        val picks = choose(pool, MIX_SIZE, CAP, Taken(), chance)
        // A handful of tracks is not a genre yet.
        if (picks.size < MIX_SIZE / 2 || picks.distinctBy { it.key.artist }.size < 4) return
        push(id, MixKind.Genre(name), spread(picks, null, chance))
    }

    fun rewind() {
        val chance = taste.chance("rewind")
        val pool = taste.songs.filter { it.usable && it.plays >= 3 && taste.daysAgo(it.lastAt) > 60 }
            .map { pick(it, sqrt(it.plays.toDouble())) }
        push("rewind", MixKind.Rewind,
            spread(settle(choose(pool, MIX_SIZE, CAP, Taken(), chance)) ?: return, null, chance))
    }
}

/** All mixes in the order of the section. Without the network, [net] is null, they come from the own music only. */
internal fun assembleMixes(taste: MixTaste, plan: MixPlan, net: MixAnswers?, part: DayPart): List<MixDraft> {
    if (!taste.enough) return emptyList()
    val builder = MixBuilder(taste, plan, net)
    builder.daily()
    builder.part(part)
    plan.artists.forEach { builder.artist(it.title, it.artist) }
    plan.songs.forEach(builder::song)
    builder.discover()
    plan.genre?.let(builder::genre)
    builder.rewind()
    return builder.mixes
}
