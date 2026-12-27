package app.zerodb.player

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

internal fun artistKey(name: String): String = trackKey("", name).last()

/** Taste taken from the collection. */
internal class WaveTaste(
    val artists: Map<String, Float>,      // artist key -> weight 0..1, 1 is the favourite one
    val names: Map<String, String>,       // artist key -> name as written, for searching
    val recent: Set<List<String>>,        // WaveCandidate.key of tracks heard lately
    /** Songs to look around, with weights from 0 to 1. */
    val songs: Map<SongKey, WaveSong> = emptyMap(),
    /** Versions the listener plays by choice. Others are not offered. */
    val versions: Set<TrackVersion> = emptySet(),
    val justNow: Set<List<String>> = emptySet(),  // heard a moment ago
)

internal class WaveSong(val track: Track, val weight: Float)

/** [track] is needed only where songs are looked around. */
internal class WaveListen(val artist: String, val title: String, val at: Long, val track: Track? = null)

private const val DAY = 86_400_000L
private const val HALF_LIFE_DAYS = 30.0
private const val LATELY_MS = 2 * DAY
private const val JUST_NOW_MS = 2 * 3_600_000L
/** Added to the score, its own for every song and stream, so that streams do not repeat one another. */
private const val NOISE = .15f
/** An artist already queued goes this much lower each time, but no more than [TURNS_LIMIT] times. */
private const val TURN_PENALTY = .1f
private const val TURNS_LIMIT = 5
/** An artist sounds again only after so many tracks. */
private const val ARTIST_GAP = 3
/** By how many of the last tracks the shares are counted. */
private const val SHARE_WINDOW = 8
/** Diversity: what a track loses if its advisers are those of one of the last [NEAR_WINDOW]. */
private const val DIVERSITY = .25f
private const val NEAR_WINDOW = 3
/** The weight of a wish and of what the sitting has shown, and the penalty for an unknown sound. */
private const val WISH_WEIGHT = 2f
private const val WISH_UNKNOWN = .6f
private const val SITTING_WEIGHT = .7f
private const val SITTING_UNKNOWN = .35f
/** With this delta songs of the artist are not looked around, with [REJECTED] the artist goes last. */
private const val UNWELCOME = -.8f
private const val REJECTED = -1f

/** The title and the main artist, as the desktop names a song. */
private fun plainKey(title: String, artist: String) = songKey(title, artist).let { listOf(it.title, it.artist) }

/** A number of a text, the same here and on the desktop: FNV-1a, mixed. */
internal fun textHash(text: String): Long {
    var hash = 0xcbf29ce484222325uL.toLong()
    for (byte in text.toByteArray()) hash = (hash xor (byte.toLong() and 0xff)) * 0x100000001b3L
    hash = (hash xor (hash ushr 33)) * 0xff51afd7ed558ccduL.toLong()
    return hash xor (hash ushr 33)
}

/** From 0 to [NOISE], the same here and on the desktop: of "title\nartist\nsalt". */
internal fun waveNoise(salt: Long, title: String, artist: String): Float {
    val key = songKey(title, artist)
    return (textHash("${key.title}\n${key.artist}\n$salt") ushr 40).toFloat() / 16_777_216f * NOISE
}

/** How much the advisers of two tracks are the same, from 0 to 1. */
private fun alike(a: Map<String, Float>, b: Map<String, Float>): Float {
    var shared = 0f
    var total = 0f
    for ((seed, near) in a) {
        total += near
        b[seed]?.let { shared += minOf(near, it) }
    }
    total += b.values.sum() - shared
    return if (total > 0f) shared / total else 0f
}

/** Looking around: a new name that no more than one song vouches for. */
private fun WaveCandidate.explores(taste: WaveTaste) = !known && sources.size <= 1 && song.artist !in taste.artists

internal fun usableArtist(name: String) = name.isNotBlank() && name != "<unknown>"

/** plays: counted listens. liked: liked tracks. Pure function. */
internal fun waveTaste(plays: List<WaveListen>, liked: List<Track>, now: Long,
                       sameTime: (Long) -> Boolean = { false }): WaveTaste {
    val weights = HashMap<String, Float>()
    val names = HashMap<String, String>()
    fun add(artist: String, weight: Float) {
        if (!usableArtist(artist)) return
        val key = artistKey(artist)
        weights[key] = (weights[key] ?: 0f) + weight
        if (key !in names) names[key] = artist
    }
    for (play in plays) {
        val days = (now - play.at).coerceAtLeast(0L) / DAY.toDouble()
        add(mainArtist(play.artist), 0.5.pow(days / HALF_LIFE_DAYS).toFloat())
    }
    for (track in liked) add(mainArtist(track.artist), 2f)
    val top = weights.values.maxOrNull() ?: 0f
    val artists = if (top > 0f) weights.mapValues { it.value / top } else emptyMap()
    fun heardWithin(ms: Long) = plays.filter { now - it.at <= ms }.map { plainKey(it.title, it.artist) }.toSet()
    val tracks = HashMap<SongKey, Track>()
    val heat = HashMap<SongKey, Double>()
    for (play in plays) {
        val track = play.track ?: continue
        val key = baseSong(track.title, track.artist)
        tracks.putIfAbsent(key, track)
        val days = (now - play.at).coerceAtLeast(0L) / DAY.toDouble()
        // What sounds at this time of the day tells more about this moment.
        heat[key] = (heat[key] ?: 0.0) + 0.5.pow(days / HALF_LIFE_DAYS) * (if (sameTime(play.at)) 1.6 else 1.0)
    }
    val dear = liked.mapTo(HashSet()) { track -> baseSong(track.title, track.artist).also { tracks.putIfAbsent(it, track) } }
    // The root keeps one song on repeat from being the only landmark.
    val love = tracks.keys.associateWith { sqrt(heat[it] ?: 0.0) + if (it in dear) 1.0 else 0.0 }
    val most = love.values.maxOrNull() ?: 0.0
    val songs = tracks.filter { usableArtist(it.value.artist) && it.value.title.isNotBlank() && most > 0 }
        .mapValues { WaveSong(it.value, (love.getValue(it.key) / most).toFloat()) }
    val versions = tracks.values.flatMap { trackVersions(it.title, it.artist) }.groupingBy { it }.eachCount()
        .filterValues { it >= 2 }.keys
    return WaveTaste(artists, names.filterKeys { it in artists }, heardWithin(LATELY_MS), songs, versions, heardWithin(JUST_NOW_MS))
}

private class Option(
    val candidate: WaveCandidate, val artist: String,
    /** The score without regard to the neighbours. */
    val base: Float,
    val fit: Float,
    /** 0 is usual, 1 heard a moment ago, 2 a rejected artist: the next ones are taken when the former are over. */
    val tier: Int,
    val explores: Boolean,
) {
    var score = base
}

/** How much worse the mood of a track may fit for the sake of the turn between known and new ones. */
private const val FIT_TOLERANCE = .5f

private fun List<Option>.best(vararg rules: (Option) -> Boolean): Option? =
    filter { option -> rules.all { it(option) } }.maxByOrNull { it.score }

/** [profile] is what the account knows about the listener. */
internal class WavePicker(
    private val random: Random = Random.Default, private var profile: WaveProfile = WaveProfile(),
    /** The salt of the noise added to scores. */
    private val salt: Long = random.nextInt(1 shl 24).toLong(),
) {
    /** A run of skips: time to look around other songs. */
    private var turn = false
    private val deltas get() = profile.artists
    private val asked = HashSet<String>()
    /** New songs that were welcome: the best landmarks for what comes next, the liked ones first. */
    private val finds = ArrayList<Pair<WaveCandidate, WaveSignal>>()

    /** The account has learned something, here or on another device. */
    fun adopt(value: WaveProfile) {
        profile = value
    }

    /** [candidate] is the track of [event]. */
    fun signal(event: WaveEvent, candidate: WaveCandidate) {
        val signal = event.signal ?: return
        val welcome = signal == WaveSignal.Like || signal == WaveSignal.Finish
        if (welcome && !candidate.known && candidate.seedId !in asked) {
            finds.removeAll { it.first.seedId == candidate.seedId }
            finds += candidate to signal
        }
        profile = profile.learn(event)
        turn = turn || profile.turned
    }

    /** Time to look around at once: the listener has shown something, or skips everything. */
    val foundSomething get() = turn || finds.any { it.second == WaveSignal.Like } || finds.size >= 2

    /**
     * Songs to look for music around: up to two finds of this stream and favourites by chance, one of an artist.
     * For a wished mood songs that sound like it are preferred, as far as [energyOf] knows.
     */
    fun seeds(taste: WaveTaste, count: Int, wish: Float? = null, energyOf: (Track) -> Float? = { null }): List<WaveCandidate> {
        turn = false
        val picked = ArrayList<WaveCandidate>()
        val artists = HashSet<String>()
        for ((find, _) in finds.sortedBy { it.second != WaveSignal.Like }.take(minOf(2, count))) {
            if (artists.add(find.song.artist)) picked += find
        }
        finds.clear()
        fun options() = taste.songs.filter { (key, _) ->
            key.artist !in artists && (deltas[key.artist] ?: 0f) > UNWELCOME && WaveCandidate(taste.songs.getValue(key).track).seedId !in asked
        }.map { (key, song) ->
            val fit = if (wish == null) 1f else energyOf(song.track)?.let { exp(-5 * abs(it - wish)) } ?: .15f
            val seed = WaveCandidate(song.track, known = true)
            // Advice that was not taken means the wrong direction.
            seed to (song.weight + .05f + max(0f, deltas[key.artist] ?: 0f)) * (profile.trust[seed.seedId] ?: 1f) * fit
        }.toMutableList()
        var options = options()
        if (options.isEmpty() && picked.isEmpty()) {
            // Every favourite has been a landmark already: another round brings other advice.
            asked.clear()
            options = options()
        }
        while (picked.size < count && options.isNotEmpty()) {
            var roll = random.nextDouble() * options.sumOf { it.second.toDouble() }
            val place = options.indexOfFirst { roll -= it.second; roll < 0 }.takeIf { it >= 0 } ?: options.lastIndex
            val seed = options[place].first
            picked += seed
            options.removeAll { it.first.song.artist == seed.song.artist }
        }
        asked += picked.map { it.seedId }
        return picked
    }

    /** How strongly the landmarks agree on a track: about .45 for one that is sure, about .9 for two. */
    fun agreement(candidate: WaveCandidate): Float =
        (.45f * candidate.sources.entries.sumOf { (seed, closeness) -> (profile.trust[seed] ?: 1f) * closeness.toDouble() }.toFloat())
            .coerceAtMost(1.3f)

    fun choose(
        pool: List<WaveCandidate>, taste: WaveTaste, settings: WaveSettings, disliked: Set<List<String>>,
        used: Set<List<String>>, before: List<WaveCandidate>, count: Int,
    ): List<WaveCandidate> {
        if (count <= 0 || pool.isEmpty()) return emptyList()
        // Another version of a song that was here is the same song.
        val seen = HashSet<SongKey>()
        used.mapTo(seen) { baseSong(it[0], it[1]) }
        disliked.mapTo(seen) { baseSong(it[0], it[1]) }
        val turns = (used + before.map { it.key }).groupingBy { artistKey(mainArtist(it[1])) }.eachCount()
        val options = ArrayList<Option>()
        for (candidate in pool) {
            if (candidate.track.title.isBlank() || candidate.song in seen) continue
            if (!candidate.known && (!candidate.track.hasSongLength() ||
                    trackVersions(candidate.track.title, candidate.track.artist).any { it !in taste.versions })) continue
            if (settings.familiarity == WaveFamiliarity.Favorite && !candidate.known) continue
            if (settings.familiarity == WaveFamiliarity.Discover && candidate.known) continue
            seen += candidate.song
            val artist = candidate.song.artist
            val base = score(candidate, artist, taste, settings) +
                waveNoise(salt, candidate.track.title, candidate.track.artist) -
                TURN_PENALTY * (turns[artist] ?: 0).coerceAtMost(TURNS_LIMIT)
            val rejected = (deltas[artist] ?: 0f) <= REJECTED || artist in profile.rejected
            val tier = if (rejected) 2
                else if (candidate.resting || plainKey(candidate.track.title, candidate.track.artist) in taste.justNow) 1 else 0
            options += Option(candidate, artist, base, energyTerm(candidate.energy, settings), tier, candidate.explores(taste))
        }

        val lastArtists = before.takeLast(ARTIST_GAP).mapTo(ArrayList()) { it.song.artist }
        // Whether the last tracks are known and whether they look around.
        val kinds = before.takeLast(SHARE_WINDOW).mapTo(ArrayList()) { it.known to it.explores(taste) }
        val near = before.takeLast(NEAR_WINDOW).mapTo(ArrayList()) { it.sources }
        val picked = ArrayList<WaveCandidate>()
        while (picked.size < count && options.isNotEmpty()) {
            val tier = options.minOf { it.tier }
            // Without a familiarity choice about every third track is a known one, also across calls.
            fun due(share: Float) = ((kinds.size + 1) * share + .01f).toInt()
            val familiar = kinds.count { it.first } < due(profile.knownShare)
            // Looking around is spread evenly, never twice in a row; a chosen familiarity comes first.
            val venture = kinds.count { it.second } < due(profile.exploreShare) && kinds.lastOrNull()?.second != true
            val kindOk: (Option) -> Boolean = { settings.familiarity != null || it.candidate.known == familiar }
            val ventureOk: (Option) -> Boolean = { settings.familiarity != null || it.explores == venture }
            val tierOk: (Option) -> Boolean = { it.tier == tier }
            val artistOk: (Option) -> Boolean = { it.artist.isEmpty() || it.artist !in lastArtists }
            for (option in options) {
                option.score = option.base - DIVERSITY * (near.maxOfOrNull { alike(option.candidate.sources, it) } ?: 0f)
            }
            val fitting = options.best(tierOk, artistOk)
            // The turn of a kind does not take a track that sounds much worse.
            fun Option?.close() = this?.takeIf { it.fit >= (fitting?.fit ?: it.fit) - FIT_TOLERANCE }
            val best = options.best(tierOk, artistOk, kindOk, ventureOk).close()
                ?: options.best(tierOk, artistOk, kindOk).close()
                // There is nothing of the wanted familiarity at all: the turn of looking around still holds.
                ?: options.best(tierOk, artistOk, ventureOk).close()
                ?: fitting
                ?: options.best(tierOk, kindOk) ?: options.best(tierOk)
                ?: break
            options.remove(best)
            picked += best.candidate
            lastArtists += best.artist
            if (lastArtists.size > ARTIST_GAP) lastArtists.removeAt(0)
            kinds += best.candidate.known to best.explores
            if (kinds.size > SHARE_WINDOW) kinds.removeAt(0)
            near += best.candidate.sources
            if (near.size > NEAR_WINDOW) near.removeAt(0)
        }
        return picked
    }

    private fun score(candidate: WaveCandidate, artist: String, taste: WaveTaste, settings: WaveSettings): Float {
        val delta = deltas[artist] ?: 0f
        val popularity = (candidate.rank / 1_000_000f).coerceIn(0f, 1f)
        val rank = when (settings.familiarity) {
            WaveFamiliarity.Discover -> 0f
            WaveFamiliarity.Popular -> popularity * 1.2f
            else -> popularity * .15f
        }
        // New music is about new names, so the favourite ones must not crowd them out.
        val loyalty = when (settings.familiarity) {
            WaveFamiliarity.Discover -> .15f
            null -> .4f
            else -> .8f
        }
        val recent = if (plainKey(candidate.track.title, candidate.track.artist) in taste.recent) .8f else 0f
        val dear = if (candidate.known) .6f * (taste.songs[candidate.song]?.weight ?: 0f) else 0f
        return 1.6f * agreement(candidate) + dear + loyalty * (taste.artists[artist] ?: 0f) + delta / 2f +
            energyTerm(candidate.energy, settings) + rank - recent
    }

    private fun energyTerm(trackEnergy: Float?, settings: WaveSettings): Float {
        val target = settings.energy ?: profile.energy ?: return 0f
        val weight = if (settings.energy != null) WISH_WEIGHT else SITTING_WEIGHT * profile.strength
        // For a chosen mood a track of unknown sound is a gamble: it goes after those that surely fit.
        val unknown = if (settings.energy != null) WISH_UNKNOWN else SITTING_UNKNOWN
        return if (trackEnergy == null) -weight * unknown else -weight * abs(trackEnergy - target)
    }
}
