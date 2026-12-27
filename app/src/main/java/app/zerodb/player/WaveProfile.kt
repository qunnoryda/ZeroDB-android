package app.zerodb.player

/** A dislike keeps its artist rejected for this long; the sitting fades at a pace derived from it. */
internal const val WAVE_SESSION_MS = 6 * 3_600_000L
/** A reaction of this age weighs half of a fresh one. */
internal const val WAVE_SITTING_HALF_MS = WAVE_SESSION_MS / 4
/** Older reactions no longer say anything about the present mood. */
internal const val WAVE_SITTING_REACH_MS = 4 * WAVE_SESSION_MS

/** The step of an artist for a reaction of strength 1; a dislike is apart and rejects at once. */
private const val ARTIST_STEP = .6f
private const val REJECT_STEP = 1f
/** The step of the trust in a landmark song. */
private const val TRUST_STEP = .3f
/** So many quick skips in a row mean a wrong direction: the landmarks lose trust. */
private const val RUN = 3
private const val RUN_PENALTY = .4f
/** The shares of known and of exploring tracks at the start, and their limits. */
private const val KNOWN_SHARE = 1 / 3f
private const val EXPLORE_SHARE = .3f
private const val EXPLORE_STEP = .04f
/** How far the energy moves towards a welcome track and away from a skipped one. */
private const val TOWARDS = .4f
private const val AWAY = .3f
/** How strong the habit of the hour is next to the present sitting. */
private const val HOUR_STRENGTH = .5f

/** The energy of the present sitting, when it was heard and how fresh it is. */
internal data class WaveSitting(val energy: Float, val at: Long, val fresh: Float)

/**
 * What the reactions of the account say about the listener now. It follows from the shared log of reactions and the moment,
 * so it is the same on every device. Long taste is in the habits (half as strong after 30 days), the present sitting fades
 * within hours. The rules and numbers are those of wave/profile.rs of the desktop, held together by wave_parity.json.
 */
internal data class WaveProfile(
    /** Artist key -> how much more or less welcome than the taste says. */
    val artists: Map<String, Float> = emptyMap(),
    /** Artists disliked in this sitting. */
    val rejected: Set<String> = emptySet(),
    /** [WaveCandidate.seedId] of a landmark song -> how well its advice is taken, 1 at the start. */
    val trust: Map<String, Float> = emptyMap(),
    /** The share of known tracks when the listener has not chosen. */
    val knownShare: Float = KNOWN_SHARE,
    /** The share of tracks that look around. */
    val exploreShare: Float = EXPLORE_SHARE,
    /** Quick skips in a row. */
    val run: Int = 0,
    private val runAt: Long = 0,
    private val runSources: List<String> = emptyList(),
    private val sitting: WaveSitting? = null,
    /** What is usually heard at this hour. */
    private val hour: Float? = null,
) {
    private val habit get() = if (hour == null) 0f else (1f - (sitting?.fresh ?: 0f)) * HOUR_STRENGTH

    /** How sure [energy] is: 1 is just shown. */
    val strength: Float get() = (sitting?.fresh ?: 0f) + habit

    /** The energy the listener is heading for, or null while that is not known. */
    val energy: Float? get() = strength.takeIf { it > 0f }
        ?.let { ((sitting?.energy ?: 0f) * (sitting?.fresh ?: 0f) + (hour ?: 0f) * habit) / it }

    /** Another run of quick skips has just been completed. */
    val turned get() = run > 0 && run % RUN == 0

    /** The listener has just taken a track. */
    fun learn(event: WaveEvent): WaveProfile {
        val next = apply(event, 1f)
        return if (event.signal != WaveSignal.Dislike) next
        else next.copy(rejected = next.rejected + artistKey(mainArtist(event.artist)))
    }

    /** [weight] is how fresh the reaction is. */
    fun apply(event: WaveEvent, weight: Float): WaveProfile {
        val signal = event.signal ?: return this
        val pull = pull(event, signal)
        val welcome = pull > 0
        val artist = artistKey(mainArtist(event.artist))
        val delta = artists[artist] ?: 0f
        val moved = if (signal == WaveSignal.Dislike) minOf(delta, 0f) - REJECT_STEP * weight
            else delta + ARTIST_STEP * pull * weight
        val sources = event.sources.map { it.seedId }
        val taught = HashMap(trust)
        fun teach(source: String, step: Float) {
            taught[source] = ((taught[source] ?: 1f) + step).coerceIn(.2f, 2f)
        }
        sources.forEach { teach(it, TRUST_STEP * pull * weight) }

        val quick = isQuickSkip(event)
        val fresh = quick && event.at - runAt <= WAVE_SITTING_HALF_MS
        val count = if (!quick) 0 else (if (fresh) run else 0) + 1
        var led = if (!quick) emptyList() else ((if (fresh) runSources else emptyList()) + sources).distinct()
        if (count > 0 && count % RUN == 0) {
            led.forEach { teach(it, -RUN_PENALTY * weight) }
            led = emptyList()
        }

        var known = knownShare
        var explore = exploreShare
        if (event.known != null) {
            // New music that is not welcome gives way to the familiar, and the other way round.
            val step = if (welcome) (if (event.known) .03f else -.05f) else (if (event.known) -.09f else .09f)
            known = (known + step * kotlin.math.abs(pull) * weight).coerceIn(.15f, .6f)
            // Looking around is an unknown track that no more than one song advised.
            if (!event.known && sources.size <= 1) explore = (explore + EXPLORE_STEP * pull * weight).coerceIn(.15f, .45f)
        }

        var heard = sitting
        val at = event.energy?.let { it / 100f }
        if (at != null) {
            val old = sitting?.takeIf { event.at - it.at <= WAVE_SESSION_MS }?.energy
            val value = if (welcome) old?.let { it + (at - it) * TOWARDS * pull * weight } ?: at
                else (old ?: .5f).let { (it + (at - it) * AWAY * pull * weight).coerceIn(0f, 1f) }
            heard = WaveSitting(value, event.at, weight)
        }
        return copy(
            artists = if (!usableArtist(artist)) artists else artists + (artist to moved.coerceIn(-2f, 2f)),
            trust = taught, knownShare = known, exploreShare = explore,
            run = count, runAt = if (quick) event.at else runAt, runSources = led, sitting = heard,
        )
    }
}
