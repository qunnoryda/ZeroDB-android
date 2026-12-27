package app.zerodb.player

import java.io.File
import java.io.IOException
import kotlin.math.pow

/**
 * What the listener did with a track of the stream. A null [signal]: heard, but nothing follows from it. The rest is what the
 * stream knew about the track; earlier versions did not write it. [energy] and [part], the share that was heard, are in percent,
 * so that they are exactly the same on all devices. [sources] are the landmarks that advised the track, the closest first.
 */
internal data class WaveEvent(
    val at: Long, val signal: WaveSignal?, val title: String, val artist: String,
    val energy: Int? = null, val known: Boolean? = null, val part: Int? = null, val seconds: Int? = null,
    val sources: List<SongKey> = emptyList(),
)

private const val DAY_MS = 86_400_000L
private const val MAX_EVENTS = 2_000

/** How strong a reaction is, from -1 to 1. What is done says more than buttons. */
private const val FINISH = 1f
private const val MOSTLY_FINISH = .8f
private const val LIKE = .6f
private const val DISLIKE = -.6f
private const val SKIP_AT_ONCE = -1f
private const val SKIP_SOON = -.8f
private const val SKIP_LATE = -.4f
/** A skip sooner than this is "at once" and "soon". */
private const val AT_ONCE_S = 15
private const val SOON_S = 30
/** Without seconds the share heard, in percent, tells of an early skip. */
private const val SOON_PART = 25

/** The long leaning for a reaction of strength 1 and for a dislike; one reaction rejects nobody. */
private const val HABIT_STEP = .25f
private const val HABIT_DISLIKE = -.6f
/** The hour of the day: how close, how many tracks it takes. */
private const val SAME_HOUR_MS = 3 * 3_600_000L
private const val HOUR_SAMPLES = 3

/** The sign says whether the track was welcome. */
internal fun pull(event: WaveEvent, signal: WaveSignal): Float = when (signal) {
    WaveSignal.Finish -> if (event.part != null && event.part < 95) MOSTLY_FINISH else FINISH
    WaveSignal.Like -> LIKE
    WaveSignal.Dislike -> DISLIKE
    WaveSignal.Skip -> when {
        event.seconds != null && event.seconds < AT_ONCE_S -> SKIP_AT_ONCE
        event.seconds != null -> if (event.seconds < SOON_S) SKIP_SOON else SKIP_LATE
        event.part != null && event.part >= SOON_PART -> SKIP_LATE
        else -> SKIP_SOON
    }
}

/** Left when it had hardly begun. */
internal fun isQuickSkip(event: WaveEvent) = event.signal == WaveSignal.Skip &&
    if (event.seconds != null) event.seconds < SOON_S else event.part != null && event.part < SOON_PART

/**
 * Remembers the stream between its starts: which artists were welcome and what has already been offered.
 * With an account it is one for all devices; the file serves without it.
 */
internal class WaveMemory(private val file: File?) {
    private val events = ArrayDeque<WaveEvent>()

    init {
        runCatching { file?.readLines() }.getOrNull().orEmpty().mapNotNullTo(events, ::parseWaveEvent)
    }

    /** Returns the event as it is kept. */
    fun add(event: WaveEvent): WaveEvent {
        fun String.plain() = replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
        val kept = event.copy(title = event.title.plain(), artist = event.artist.plain())
        replace(events + kept)
        return kept
    }

    /** The oldest go first, but a dislike stays until it is forgiven. */
    private fun replace(rows: List<WaveEvent>): Boolean {
        var extra = rows.size - MAX_EVENTS
        val kept = if (extra <= 0) rows else rows.filter { it.signal == WaveSignal.Dislike || extra-- <= 0 }
        if (kept == events.toList()) return false
        events.clear()
        events += kept
        return true
    }

    /** Adds what other devices know and drops what has been forgiven or forgotten on any of them. False if nothing changes. */
    fun merge(others: List<WaveEvent>, forgiven: Long, forgotten: Long): Boolean =
        replace((events + others).distinct()
            .filter { it.at > if (it.signal == WaveSignal.Dislike) forgiven else forgotten }.sortedBy { it.at })

    /** What the account does not have yet. */
    fun missingIn(others: List<WaveEvent>): List<WaveEvent> = events - others.toHashSet()

    fun clear() = events.clear()

    val dislikes: List<WaveEvent> get() = events.filter { it.signal == WaveSignal.Dislike }

    /** May be called away from the main thread with a copy taken on it. */
    fun lines() = events.map { it.line() }

    fun save(lines: List<String>) {
        try {
            file?.writeText(lines.joinToString("\n"))
        } catch (_: IOException) {
            // The next event writes everything again.
        }
    }

    /** Leaning towards an artist or away, by artist key. Fades by half in a month and never shuts an artist out alone. */
    fun habits(now: Long): Map<String, Float> = habits(events, now)

    /** The profile of the stream from the whole log, on whatever device it was heard. */
    fun profile(now: Long): WaveProfile {
        var profile = WaveProfile(habits(events, now), hour = hourEnergy(now))
        for (event in events) {
            val age = (now - event.at).coerceAtLeast(0)
            if (age < WAVE_SITTING_REACH_MS) {
                profile = profile.apply(event, .5.pow(age.toDouble() / WAVE_SITTING_HALF_MS).toFloat())
            }
        }
        val disliked = events.filter { it.signal == WaveSignal.Dislike && now - it.at < WAVE_SESSION_MS }
        return profile.copy(rejected = disliked.mapTo(HashSet()) { artistKey(mainArtist(it.artist)) })
    }

    /** The usual energy of what was welcome at this hour. The difference modulo a day does not depend on the time zone. */
    private fun hourEnergy(now: Long): Float? {
        var sum = 0f
        var weights = 0f
        var count = 0
        for (event in events) {
            val ago = now - event.at
            val apart = ago.mod(DAY_MS)
            val welcome = event.signal?.let { pull(event, it) }?.takeIf { it > 0 } ?: continue
            val energy = (event.energy ?: continue) / 100f
            if (ago < WAVE_SESSION_MS || minOf(apart, DAY_MS - apart) > SAME_HOUR_MS) continue
            val weight = welcome * .5.pow(ago.toDouble() / DAY_MS / 30.0).toFloat()
            sum += energy * weight
            weights += weight
            count++
        }
        return if (count >= HOUR_SAMPLES && weights > 0f) sum / weights else null
    }

    private fun habits(events: List<WaveEvent>, now: Long): Map<String, Float> {
        val sums = HashMap<String, Float>()
        for (event in events) {
            val signal = event.signal ?: continue
            val value = if (signal == WaveSignal.Dislike) HABIT_DISLIKE else HABIT_STEP * pull(event, signal)
            val days = (now - event.at).coerceAtLeast(0).toDouble() / DAY_MS
            val faded = (value.toDouble() * .5.pow(days / 30.0)).toFloat()
            val key = artistKey(mainArtist(event.artist))
            sums[key] = (sums[key] ?: 0f) + faded
        }
        return sums.mapValues { it.value.coerceIn(-.7f, .8f) }
    }

    /** Songs to leave alone for now: skipped ones for long, and those heard for a while. [known] have a shorter rest. */
    fun resting(now: Long): (song: SongKey, known: Boolean) -> Boolean {
        val bySong = events.groupBy { baseSong(it.title, it.artist) }
        return { song, known ->
            val past = bySong[song].orEmpty()
            val skips = past.filter { it.signal == WaveSignal.Skip || it.signal == WaveSignal.Dislike }
            fun List<WaveEvent>.within(days: Int) = any { now - it.at < days * DAY_MS }
            skips.size >= 2 && skips.within(180) || skips.within(if (known) 4 else 60) || past.within(if (known) 1 else 14)
        }
    }

    /** Songs left twice: other lists do not need them either. */
    fun unwanted(now: Long): Set<SongKey> = events.filter { it.signal == WaveSignal.Skip && it.at <= now && now - it.at < 180 * DAY_MS }
        .groupingBy { baseSong(it.title, it.artist) }.eachCount().filterValues { it >= 2 }.keys
}
