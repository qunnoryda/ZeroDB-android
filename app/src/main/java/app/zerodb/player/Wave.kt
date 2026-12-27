package app.zerodb.player

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.File
import java.io.IOException
import kotlin.math.abs

/** How many tracks of the stream wait after the current one. Few, so that a change of mood is heard soon. */
private const val AHEAD = 5
private const val POOL_LOW = 20
private const val KEEP_PLAYED = 50
/** How many played tracks the stream of the account remembers. */
private const val PAST = 30
private const val WAVE_TAG = "wave"

/** What part of the waiting tracks has to be chosen again. */
private enum class Stale { Nothing, AfterNext, Everything }

/** A stream left on another device goes on here only while it is fresh. */
private const val DAY_MS = 86_400_000L
private const val NEXT_TTL_MS = DAY_MS

/**
 * "My wave": an endless queue in the player of [PlaybackService], so it goes on with the screen off. It is one for all
 * devices of the account: the settings, the reactions and the tracks it goes on with are shared, see SharedState.kt.
 */
internal class Wave(private val app: ZeroApplication) : Player.Listener {
    private val prefs = app.getSharedPreferences("wave", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var player: Player? = null
    private val sounds = app.getSharedPreferences("sounds", Context.MODE_PRIVATE)
    private var picker = WavePicker()
    val memory by lazy { WaveMemory(File(app.filesDir, "wave-memory.tsv")) }
    private var pool = emptyList<WaveCandidate>()
    private val used = mutableSetOf<List<String>>()
    /** Everything the stream has queued, by media ID. */
    private val queued = mutableMapOf<String, WaveCandidate>()
    /** Of them, by media ID: already heard, so they stay where they are when the listener goes back. */
    private val heard = mutableSetOf<String>()
    /** Already judged: passing them again on the way forward is not another skip. */
    private val rated = mutableSetOf<String>()
    /** Something has been played since the queue of the last exit was restored. */
    private var touched = false
    /** The stream of another device already put in place of the restored queue. */
    private var followed = 0L
    /** Tracks whose sound has been asked for. */
    private val listened = mutableSetOf<List<String>>()
    private val likedBefore = mutableSetOf<String>()
    /** By [trackKey], as named in the track and with the main artist only. */
    private var disliked = emptySet<List<String>>()
    val dislikedTracks: Set<List<String>> get() = disliked
    /** The reactions of the account and their limits as last seen. */
    private var known: Triple<List<WaveEvent>, Long, Long>? = null
    private var seenSettings: String? = null
    /** Settings chosen here that have not come back from the collection yet. */
    private val sentSettings = ArrayDeque<String>()
    /** What has been shared last. */
    private var sharedNext: SharedDoc? = null
    private val device by lazy { describeThisDevice(app).id }
    private var stale = Stale.Nothing
    private var work: Job? = null
    private var failuresInRow = 0
    /** Left by the stream itself, not by the listener. */
    private var ignoredExit: String? = null

    var active by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var failure by mutableStateOf<Int?>(null)
        private set
    var dislikes by mutableIntStateOf(0)
        private set
    private var chosen by mutableStateOf(WaveSettings.restore(prefs.getString("settings", null)))
    var settings: WaveSettings
        get() = chosen
        set(value) {
            if (value == chosen) return
            if (app.collection.owner != null) {
                sentSettings += value.encode()
                app.collection.edit { setting(WAVE_SETTINGS, value.encode()) }
            }
            change(value)
        }

    init {
        // Earlier versions kept the dislikes apart, without the time.
        val old = prefs.getStringSet("dislikes", null)
        if (old != null) {
            val told = memory.dislikes.mapTo(HashSet()) { trackKey(it.title, it.artist) }
            old.map { it.split("\n") }.filter { it.size == 2 && it !in told }
                .forEach { memory.add(WaveEvent(System.currentTimeMillis(), WaveSignal.Dislike, it[0], it[1])) }
            prefs.edit { remove("dislikes") }
            saveMemory()
        }
        readDislikes()
    }

    private fun change(value: WaveSettings) {
        chosen = value
        failure = null
        prefs.edit { putString("settings", value.encode()) }
        if (loading) return start()
        if (!active) return
        pool = emptyList()
        stale = Stale.Everything
        extend(after = 500)
    }

    /** The collection of [user] has been read or has changed, here or on another device. */
    fun adopt(user: String, cloud: CollectionSnapshot) {
        if (prefs.getString("owner", user) != user) {
            memory.clear()
            known = null
            seenSettings = null
            prefs.edit { remove("forgiven") }
        }
        if (prefs.getString("owner", null) != user) prefs.edit { putString("owner", user) }

        val forgiven = maxOf(prefs.getLong("forgiven", 0), cloud.setting(WAVE_FORGIVEN)?.toLongOrNull() ?: 0)
        val now = Triple(cloud.reactions, forgiven, cloud.setting(WAVE_FORGOTTEN)?.toLongOrNull() ?: 0)
        if (now != known) {
            known = now
            if (memory.merge(now.first, now.second, now.third)) {
                saveMemory()
                readDislikes()
                picker.adopt(memory.profile(System.currentTimeMillis()))
            }
            val missing = memory.missingIn(now.first)
            if (missing.isNotEmpty()) app.collection.edit { missing.map { it.row() }.forEach { (key, line) -> setting(key, line) } }
        }

        adoptSettings(cloud)
        follow()
    }

    private fun adoptSettings(cloud: CollectionSnapshot) {
        val value = cloud.setting(WAVE_SETTINGS) ?: return
        if (value == seenSettings) {
            if (sentSettings.lastOrNull() == value) sentSettings.clear()
            return
        }
        seenSettings = value
        val sent = sentSettings.indexOf(value)
        if (sent >= 0) return repeat(sent + 1) { sentSettings.removeFirst() }
        sentSettings.clear()
        WaveSettings.restore(value).let { if (it != chosen) change(it) }
    }

    fun attach(player: Player) {
        this.player = player
        player.addListener(this)
    }

    fun detach() {
        work?.cancel()
        player?.removeListener(this)
        player = null
        loading = false
        active = false
    }

    private fun reset() {
        work?.cancel()
        picker = WavePicker(profile = memory.profile(System.currentTimeMillis()))
        pool = emptyList()
        used.clear()
        queued.clear()
        heard.clear()
        rated.clear()
        touched = true
        listened.clear()
        likedBefore.clear()
        stale = Stale.Nothing
        failure = null
    }

    /** The queue of another device for the player, from [index]. The stream that has filled the places [wave] of it goes on here. */
    fun take(tracks: List<Track>, wave: Set<Int>, index: Int): List<MediaItem> {
        if (wave.isEmpty()) return tracks.map(Track::mediaItem)
        reset()
        work = null
        loading = false
        active = true
        val cloud = app.collection.snapshot
        return tracks.mapIndexed { at, track ->
            if (at in wave) queue(WaveCandidate(track, known = cloud.localRecord(track) != null)).also { if (at <= index) hear(it, at < index) }
            else track.mediaItem()
        }
    }

    fun start() {
        val player = player ?: return
        val again = active && player.playWhenReady
        reset()
        loading = true
        work = scope.launch {
            try {
                val (past, there) = account(again)
                used += past.map { it.key }
                if (there.isEmpty()) gather()
                // Without a wish there is nothing to compare the sound with yet, so the music need not wait for it.
                if (there.isEmpty() && chosen.energy != null) listen(14)
                val tracks = there.ifEmpty { choose(past.takeLast(8), AHEAD + 1) }
                if (tracks.isEmpty()) {
                    failure = R.string.wave_empty
                    return@launch
                }
                // The stream has its own order and no end, so repeat and shuffle would break it.
                player.repeatMode = Player.REPEAT_MODE_OFF
                player.shuffleModeEnabled = false
                active = true
                player.setMediaItems(past.map(::queue).onEach { hear(it, true) } + tracks.map(::queue), past.size, 0)
                player.currentMediaItem?.let { hear(it, false) }
                remember()
                player.prepare()
                player.play()
            } catch (_: IOException) {
                failure = R.string.wave_offline
            } finally {
                // A newer start has its own flag.
                if (work == null || work == coroutineContext[Job]) loading = false
            }
        }
    }

    /** Into the log of the account, and from there into the choice. [heard] is where the track was left and how long it is. */
    private fun judge(candidate: WaveCandidate, signal: WaveSignal?, heard: Pair<Long, Long>? = null) {
        val now = System.currentTimeMillis()
        val event = memory.add(candidate.event(now, signal, heard))
        val (key, line) = event.row()
        app.collection.edit { setting(key, line) }
        saveMemory()
        picker.signal(event, candidate)
        picker.adopt(memory.profile(now))
    }

    private fun hear(item: MediaItem, passed: Boolean) {
        heard += item.mediaId
        if (passed) rated += item.mediaId
    }

    private fun saveMemory() {
        val lines = memory.lines()
        scope.launch(saving) { memory.save(lines) }
    }

    private fun readDislikes() {
        val rows = memory.dislikes
        disliked = rows.flatMapTo(HashSet()) { listOf(trackKey(it.title, it.artist), trackKey(it.title, mainArtist(it.artist))) }
        dislikes = rows.distinctBy { songKey(it.title, it.artist) }.size
    }

    /** The tracks the stream goes on with, for the other devices. */
    private fun shareNext() {
        val player = player ?: return
        if (!active || !player.playWhenReady) return
        val cloud = app.collection.snapshot
        fun List<MediaItem>.shared() = JsonArray(filter { it.ours() }.mapNotNull { queued[it.mediaId]?.track }
            .map { it.playingTrack(cloud.localRecord(it)).json() })
        val items = player.items()
        val tracks = items.drop(player.currentMediaItemIndex + 1).shared()
        if (tracks.isEmpty()) return
        val next = buildJsonObject {
            put("device", device)
            put("settings", chosen.encode())
            put("tracks", tracks)
            put("past", items.take(player.currentMediaItemIndex + 1).filter { it.mediaId in heard }.takeLast(PAST).shared())
        }
        if (next == sharedNext?.data) return
        // Without an account it serves this phone alone.
        sharedNext = SharedDoc(System.currentTimeMillis(), next)
        app.collection.share(WAVE_NEXT, next)
    }

    /**
     * The stream of the account, on whatever device it was: what has been played and the tracks it goes on with. [again]:
     * it is playing here and has been started anew, so the tracks to come should be new.
     */
    private suspend fun account(again: Boolean): Pair<List<WaveCandidate>, List<WaveCandidate>> {
        val nothing = emptyList<WaveCandidate>() to emptyList<WaveCandidate>()
        val cloud = app.collection.snapshot
        val next = cloud.shared(WAVE_NEXT) ?: sharedNext ?: return nothing
        if (abs(System.currentTimeMillis() - next.stamp) > NEXT_TTL_MS) return nothing
        suspend fun here(name: String, pick: (List<PlayingTrack>) -> List<PlayingTrack>) =
            app.here(pick(next.data.entriesOf(name).map { it.playingTrack() }.filter { it.title.isNotBlank() }))
                .map { WaveCandidate(it, known = cloud.localRecord(it) != null) }
        val past = here("past") { it.takeLast(PAST) }.distinctBy { it.track.uri }
        if (again || WaveSettings.restore(next.data.str("settings")) != chosen) return past to emptyList()
        val songs = past.mapTo(HashSet()) { it.song }
        return past to here("tracks") { it.take(AHEAD + 1) }.filterNot { it.key in disliked || it.song in songs }.distinctBy { it.song }
    }

    /**
     * While an older queue waited here, the stream of the account went on elsewhere: show it instead. It does not start by
     * itself, and once something has been played here the queue is left alone.
     */
    private fun follow() {
        val next = app.collection.snapshot.shared(WAVE_NEXT) ?: return
        if (!active || touched || loading || next.stamp <= followed || next.data.str("device") == device) return
        followed = next.stamp
        scope.launch {
            val (past, there) = account(again = false)
            val player = player ?: return@launch
            if (there.isEmpty() || touched || !active || player.playWhenReady) return@launch
            reset()
            touched = false
            player.setMediaItems(past.map(::queue).onEach { hear(it, true) } + there.map(::queue), past.size, 0)
            remember()
        }
    }

    fun owns(uri: String) = active && uri in queued

    fun dislikeCurrent() {
        val player = player ?: return
        val uri = player.currentMediaItem?.mediaId ?: return
        val track = queued[uri] ?: return
        judge(track, WaveSignal.Dislike)
        rated += uri
        readDislikes()
        ignoredExit = uri
        player.seekToNextMediaItem()
        stale = Stale.AfterNext
        extend()
    }

    fun forgetDislikes() {
        val now = System.currentTimeMillis()
        prefs.edit { putLong("forgiven", now) }
        app.collection.edit { setting(WAVE_FORGIVEN, now.toString()) }
        memory.merge(emptyList(), forgiven = now, forgotten = 0)
        saveMemory()
        readDislikes()
    }

    /** The queue saved at the last exit, marked again if it was the stream. */
    fun restore(tracks: List<Track>): List<MediaItem> {
        val keys = prefs.getStringSet("queue", null).orEmpty()
        if (tracks.isEmpty() || trackKey(tracks.last().title, tracks.last().artist).joinToString("\n") !in keys) {
            return tracks.map(Track::mediaItem)
        }
        active = true
        val past = prefs.getStringSet("heard", null).orEmpty()
        picker.adopt(memory.profile(System.currentTimeMillis()))
        scope.launch { follow() }
        return tracks.map { track ->
            val candidate = WaveCandidate(track)
            used += candidate.key
            val key = candidate.key.joinToString("\n")
            if (key in keys) queue(candidate).also { if (key in past) hear(it, true) } else track.mediaItem()
        }
    }

    private fun queue(candidate: WaveCandidate): MediaItem {
        queued[candidate.track.uri] = candidate
        used += candidate.key
        // Favourites go round again: this time the track is still to be heard.
        heard -= candidate.track.uri
        rated -= candidate.track.uri
        if (candidate.isLiked()) likedBefore += candidate.track.uri
        return candidate.track.mediaItem().buildUpon().setTag(WAVE_TAG).build()
    }

    private fun WaveCandidate.isLiked(): Boolean {
        val cloud = app.collection.snapshot
        return cloud.localRecord(track)?.let { cloud.aliases.id(it.uid) in cloud.liked } == true
    }

    private fun MediaItem.ours() = localConfiguration?.tag == WAVE_TAG

    private fun Player.items() = List(mediaItemCount, ::getMediaItemAt)

    private fun remember() {
        val ours = player?.items().orEmpty().filter { it.ours() }
        fun List<MediaItem>.keys() = mapNotNull { queued[it.mediaId]?.key?.joinToString("\n") }.toSet()
        prefs.edit {
            putStringSet("queue", ours.keys())
            putStringSet("heard", ours.filter { it.mediaId in heard }.keys())
        }
        shareNext()
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
        if (player?.items().orEmpty().any { it.ours() }) return
        // The listener has started something else.
        work?.cancel()
        loading = false
        if (active) {
            active = false
            prefs.edit { remove("queue") }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
        if (!active || old.mediaItemIndex == new.mediaItemIndex) return
        val uri = old.mediaItem?.mediaId ?: return
        val ignored = ignoredExit == uri
        ignoredExit = null
        val finished = reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION
        if (!finished && reason != Player.DISCONTINUITY_REASON_SEEK) return
        new.mediaItem?.takeIf { it.ours() }?.let { hear(it, false) }
        val track = queued[uri]
        if (track != null && !ignored && new.mediaItemIndex > old.mediaItemIndex) {
            if (uri !in likedBefore && track.isLiked()) {
                likedBefore += uri
                judge(track, WaveSignal.Like)
                stale = maxOf(stale, Stale.AfterNext)
            }
            val signal = waveSignal(finished, old.positionMs, track.track.duration)
            // Going forward again through what has been heard says something only if a track is heard out once more.
            if (rated.add(uri) || signal == WaveSignal.Finish) {
                if (signal != null) stale = maxOf(stale, Stale.AfterNext)
                val duration = track.track.duration
                judge(track, signal, (if (finished && duration > 0) duration else old.positionMs) to duration)
            }
        }
        remember()
        // Changing the queue during the handover of a crossfade would cut the sound.
        extend(after = if (finished || old.positionMs > track?.track?.duration.orZero() * .8) 5_000 else 300)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) touched = true
        if (!isPlaying || !active) return
        failuresInRow = 0
        if (work?.isActive != true) extend(after = 5_000)
    }

    override fun onPlayerError(error: PlaybackException) {
        val player = player ?: return
        val uri = player.currentMediaItem?.mediaId ?: return
        if (!owns(uri) || error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT) return
        scope.launch {
            // The service may already be trying the same track again.
            if (player.playerError !== error || ++failuresInRow > 3 || !player.hasNextMediaItem()) return@launch
            Log.i("ZeroDBWave", "Skipping a track that does not play: ${error.errorCodeName}")
            ignoredExit = uri
            player.seekToNextMediaItem()
        }
    }

    private fun extend(after: Long = 0) {
        work?.cancel()
        work = scope.launch {
            delay(after)
            try {
                // A find is worth looking around at once, while the listener is in the mood for it.
                if (picker.foundSomething || pool.count { it.key !in used } < POOL_LOW) gather()
            } catch (_: IOException) {
                // What is left in the pool will do. The next track tries again.
            }
            if (soundWanted()) {
                plan()
                listen(20)
                stale = maxOf(stale, Stale.AfterNext)
            }
            plan()
        }
    }

    /** Refills the queue and replaces the tracks that no longer fit. The next track is already being loaded. */
    private fun plan() {
        val player = player ?: return
        if (!active) return
        val current = player.currentMediaItemIndex
        val items = player.items()
        // Gone back: what has been heard stays ahead as it was, only what has not is chosen again.
        val edge = maxOf(current, items.indexOfLast { it.ours() && it.mediaId in heard })
        val next = items.getOrNull(edge + 1)
        val keepNext = stale != Stale.Everything && queued[next?.mediaId]?.key !in disliked
        val outdated = if (stale == Stale.Nothing) emptyList() else
            (edge + (if (keepNext) 2 else 1) until items.size).filter { items[it].ours() }
        val back = outdated.mapNotNull { queued[items[it].mediaId] }
        used -= back.map { it.key }.toSet()
        if (stale == Stale.AfterNext) pool = pool + back
        val rest = items.filterIndexed { index, item -> index !in outdated && item.ours() }
        val waiting = items.indices.count { it > edge && it !in outdated && items[it].ours() }
        val picks = choose(rest.mapNotNull { queued[it.mediaId] }.takeLast(8), AHEAD - waiting)
        if (picks.isEmpty()) {
            used += back.map { it.key }
            return
        }
        stale = Stale.Nothing
        val ended = player.playbackState == Player.STATE_ENDED && player.playWhenReady
        // Adding first keeps the queue from ending for a moment.
        player.addMediaItems(picks.map(::queue))
        outdated.asReversed().forEach(player::removeMediaItem)
        if (ended) player.seekToNextMediaItem()
        val played = player.currentMediaItemIndex - KEEP_PLAYED
        if (played > KEEP_PLAYED) player.removeMediaItems(0, played)
        remember()
    }

    private fun choose(before: List<WaveCandidate>, count: Int): List<WaveCandidate> {
        if (count <= 0) return emptyList()
        fun pick() = picker.choose(pool, taste, chosen, disliked, used, before, count)
        val picks = pick()
        if (picks.size == count || chosen.familiarity != WaveFamiliarity.Favorite) return picks
        // Favourites are finite: once all have been heard, they go round again.
        val waiting = player?.run { items().drop(currentMediaItemIndex) }.orEmpty().takeIf { active }.orEmpty()
        used.clear()
        used += waiting.mapNotNull { queued[it.mediaId]?.key } + picks.map { it.key }
        return picks + picker.choose(pool, taste, chosen, disliked, used, before + picks, count - picks.size)
    }

    /** Whether too few of the waiting tracks are known by their sound to choose by mood. */
    private fun soundWanted(): Boolean {
        if (!app.collection.snapshot.onlineMetadata) return false
        val target = chosen.energy
        val waiting = pool.filter { it.key !in used }
        val fitting = waiting.count { it.energy != null && (target == null || abs(it.energy - target) < .25f) }
        return fitting < 12 && waiting.any { it.energy == null && it.key !in listened }
    }

    /** Asks Deezer how the next [count] tracks sound, and those already queued. */
    private suspend fun listen(count: Int) {
        if (!app.collection.snapshot.onlineMetadata) return
        val waiting = pool.filter { it.energy == null && it.key !in listened && it.key !in used }
            .sortedByDescending(picker::agreement)
        val asked = (waiting.filter { it.known }.take(count / 4) + waiting.filterNot { it.known }).take(count) +
            queued.values.filter { it.energy == null && it.key !in listened }
        val answers = heard(asked).associateBy { it.key }
        listened += answers.keys
        pool = pool.map { answers[it.key] ?: it }
        queued.entries.forEach { row -> answers[row.value.key]?.let { row.setValue(row.value.copy(energy = it.energy)) } }
    }

    /** With energy, from what the phone remembers and then from Deezer. */
    private suspend fun heard(rows: List<WaveCandidate>): List<WaveCandidate> {
        val asked = WaveCatalog.withEnergy(rows.map { it.copy(energy = it.energy ?: energyOf(it.track)) })
        sounds.edit {
            for (row in asked) row.energy?.let { putFloat(row.seedId, it) }
        }
        return asked
    }

    private fun energyOf(track: Track): Float? =
        sounds.getFloat(WaveCandidate(track).seedId, -1f).takeIf { it >= 0 }

    private var taste = WaveTaste(emptyMap(), emptyMap(), emptySet())

    /** [songs] are the own copies of all known songs, under every form of the title. */
    private class Known(val taste: WaveTaste, val liked: List<Track>, val heard: List<Track>, val songs: Map<SongKey, Track>)

    private suspend fun known(): Known {
        val cloud = app.collection.snapshot
        val library = app.deviceLibrary.state.value.library
        return withContext(Dispatchers.Default) {
            fun track(record: SyncRow) = library?.index?.match(record) ?: record.onlineTrack()
            fun SyncRow.recording() = cloud.records[text("recording")]
            val liked = cloud.favorites.mapNotNull { it.recording() }.map(::track).distinctBy { it.uri }
            val plays = cloud.history.mapNotNull { row ->
                row.recording()?.let {
                    WaveListen(it.text("artist"), it.text("title"), row.number("played_at", row.updated), track(it))
                }
            }
            val heard = cloud.history.mapNotNull { it.recording() }.distinctBy { it.uid }.take(100).map(::track)
            val songs = HashMap<SongKey, Track>()
            for (own in cloud.records.values.map(::track) + library?.tracks.orEmpty()) {
                songForms(own.title, own.artist).forEach { songs[it] = own }
            }
            val now = System.currentTimeMillis()
            // Within three hours of this time of the day, as on the desktop.
            val taste = waveTaste(plays, liked, now) { at -> (now - at).mod(DAY_MS).let { minOf(it, DAY_MS - it) } <= 3 * 3_600_000L }
            Known(taste, liked, heard.ifEmpty { library?.tracks.orEmpty().shuffled().take(100) }, songs)
        }
    }

    /** Brings new tracks to choose from. Throws [IOException] if there is nothing because of the network. */
    private suspend fun gather() {
        val known = known()
        taste = known.taste
        val online = app.collection.snapshot.onlineMetadata
        val familiarity = chosen.familiarity
        val own = when (familiarity) {
            WaveFamiliarity.Favorite -> known.liked
            WaveFamiliarity.Discover, WaveFamiliarity.Popular -> emptyList()
            null -> (known.liked + known.heard).distinctBy { it.uri }
        }.map { WaveCandidate(it, known = true) }.filter { it.key !in used }
        var failed = false
        val found = if (!online || familiarity == WaveFamiliarity.Favorite) emptyList() else {
            val wish = chosen.energy
            // The sound of the favourites is learned once and remembered.
            if (wish != null) heard(taste.songs.values.sortedByDescending { it.weight }.map { WaveCandidate(it.track) }
                .filter { energyOf(it.track) == null }.take(12))
            val seeds = picker.seeds(taste, 5, wish, ::energyOf)
            suspend fun load(request: suspend () -> List<WaveCandidate>) = try {
                withTimeout(ANSWER_MS) { request() }
            } catch (_: TimeoutCancellationException) {
                failed = true
                emptyList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
                emptyList()
            }
            val around = coroutineScope {
                seeds.flatMapIndexed { place, seed ->
                    listOf(
                        async { load { SongRadio.around(seed.track).map { WaveCandidate(it) }.from(seed, 1f) } },
                        async {
                            val artist = mainArtist(seed.track.artist)
                            when {
                                familiarity != WaveFamiliarity.Popular -> load { WaveCatalog.around(artist).from(seed, .3f) }
                                // Every artist takes a dozen requests here.
                                place < 3 -> load { WaveCatalog.popularAround(artist).from(seed, .6f) }
                                else -> emptyList()
                            }
                        },
                    )
                }.awaitAll().flatten()
            }
            around.ifEmpty { load { WaveCatalog.chart() } }
        }
        val resting = memory.resting(System.currentTimeMillis())
        val before = pool
        pool = withContext(Dispatchers.Default) {
            val advised = found.map { row ->
                // A known song plays from the collection, whatever its name in the catalogue.
                val copy = songForms(row.track.title, row.track.artist).firstNotNullOfOrNull(known.songs::get)
                if (copy == null) row else row.copy(track = copy, known = true)
            }
            (before + own.shuffled().take(if (familiarity == null) 25 else 60) + advised)
                .mapNotNull {
                    // A known song that rests waits behind the others, a new one is not needed at all.
                    if (familiarity == WaveFamiliarity.Favorite || !resting(it.song, it.known)) it
                    else if (it.known) it.copy(resting = true) else null
                }.groupBy { it.song }.values.map { it.reduce(WaveCandidate::joined) }
        }.filter { it.key !in used && it.key !in disliked }
        if (pool.isEmpty() && failed) throw IOException()
    }

    /** Advice of one [seed]: the closest tracks first. */
    private fun List<WaveCandidate>.from(seed: WaveCandidate, weight: Float) = mapIndexed { place, row ->
        row.copy(sources = mapOf(seed.seedId to weight * 41 / (41 + place)))
    }

    private companion object {
        /** A slow source must not hold the music back. */
        const val ANSWER_MS = 7_000L
        val saving = Dispatchers.IO.limitedParallelism(1)
    }
}

private fun Long?.orZero() = this ?: 0L

/** What leaving a track says about it. Null in the middle: the listener may simply be in a hurry. */
internal fun waveSignal(finished: Boolean, positionMs: Long, durationMs: Long): WaveSignal? = when {
    finished -> WaveSignal.Finish
    durationMs <= 0 -> if (positionMs < 30_000) WaveSignal.Skip else null
    positionMs >= durationMs * .8 -> WaveSignal.Finish
    positionMs < durationMs * .5 -> WaveSignal.Skip
    else -> null
}
