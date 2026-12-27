package app.zerodb.player

import kotlin.math.roundToInt

/** What the listener is doing. [energy] is the loudness and tempo the stream aims at, from 0 to 1. */
internal enum class WaveActivity(val label: Int, val energy: Float) {
    WakeUp(R.string.wave_wake_up, .55f),
    Road(R.string.wave_road, .7f),
    Work(R.string.wave_work, .35f),
    Sport(R.string.wave_sport, 1f),
    Sleep(R.string.wave_sleep, 0f),
}

internal enum class WaveFamiliarity(val label: Int) {
    Favorite(R.string.wave_favorite),
    Discover(R.string.wave_discover),
    Popular(R.string.wave_popular),
}

internal enum class WaveMood(val label: Int, val energy: Float) {
    Energetic(R.string.wave_energetic, .95f),
    Happy(R.string.wave_happy, .7f),
    Calm(R.string.wave_calm, .2f),
    Sad(R.string.wave_sad, .1f),
}

private val Enum<*>.code get() = name.replace(Regex("(?<=[a-z])(?=[A-Z])"), "_").lowercase()

/** Null means that the listener leaves the choice to the stream. */
internal data class WaveSettings(
    val activity: WaveActivity? = null, val familiarity: WaveFamiliarity? = null, val mood: WaveMood? = null,
) {
    val energy: Float? get() = listOfNotNull(activity?.energy, mood?.energy).takeIf { it.isNotEmpty() }?.average()?.toFloat()

    /** Shared with the desktop: "wake_up,,calm". */
    fun encode() = listOf(activity, familiarity, mood).joinToString(",") { it?.code.orEmpty() }

    companion object {
        fun restore(value: String?): WaveSettings {
            val parts = value.orEmpty().split(",")
            // Earlier versions kept the names.
            fun <T : Enum<T>> List<T>.at(place: Int) = parts.getOrNull(place)?.let { part -> find { it.code == part || it.name == part } }
            return WaveSettings(WaveActivity.entries.at(0), WaveFamiliarity.entries.at(1), WaveMood.entries.at(2))
        }
    }
}

internal val SongKey.seedId get() = title + "\n" + artist

/** How the listener took a track of the stream. */
internal enum class WaveSignal { Like, Dislike, Skip, Finish }

/** Loudness and tempo of a recording in Deezer. Zero means that Deezer does not know. */
internal data class WaveSound(val gain: Float, val bpm: Float) {
    /** From 0, quiet and slow, to 1. Null if there is nothing to judge by. */
    val energy: Float? get() {
        val loud = if (gain != 0f) ((gain + 14f) / 8f).coerceIn(0f, 1f) else null
        val fast = if (bpm > 0f) ((bpm - 70f) / 90f).coerceIn(0f, 1f) else null
        return if (loud != null && fast != null) loud * .7f + fast * .3f else loud ?: fast
    }
}

/**
 * A track the stream may play. [known] is set for tracks from the collection, [rank] is the popularity in Deezer.
 * [sources] are the songs it is alike to, by [seedId], and how close it is to each, from 0 to 1.
 */
internal data class WaveCandidate(
    val track: Track, val rank: Long = 0, val known: Boolean = false, val energy: Float? = null,
    val sources: Map<String, Float> = emptyMap(),
    /** Heard or skipped lately: taken only when there is nothing else. */
    val resting: Boolean = false,
) {
    val key: List<String> = trackKey(track.title, track.artist)
    val song: SongKey = baseSong(track.title, track.artist)
    val seedId: String get() = song.seedId

    /** With everything known about the track. [heard] is where it was left and how long it is, in milliseconds. */
    fun event(at: Long, signal: WaveSignal?, heard: Pair<Long, Long>? = null) = WaveEvent(
        at, signal, track.title, track.artist, energy?.let { (it * 100).roundToInt().coerceIn(0, 100) }, known,
        heard?.takeIf { it.second > 0 }?.let { (it.first * 100.0 / it.second).roundToInt().coerceIn(0, 100) },
        heard?.let { (it.first.coerceAtLeast(0) / 1000).toInt() },
        sources.entries.sortedWith(compareByDescending<Map.Entry<String, Float>> { it.value }.thenBy { it.key }).take(3)
            .map { (id, _) -> SongKey(id.substringBefore('\n'), id.substringAfter('\n')) },
    )

    /** The same song advised once more. */
    fun joined(other: WaveCandidate) = copy(rank = maxOf(rank, other.rank), known = known || other.known,
        resting = resting || other.resting, energy = energy ?: other.energy,
        sources = (sources.keys + other.sources.keys).associateWith { maxOf(sources[it] ?: 0f, other.sources[it] ?: 0f) })
}
