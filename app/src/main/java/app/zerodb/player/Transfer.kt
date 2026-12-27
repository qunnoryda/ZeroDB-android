package app.zerodb.player

import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import java.io.EOFException
import kotlin.math.abs

// Moving the music to another device of the account: the same track, place and queue.
// of the desktop, "Перенос музыки". The exchange of messages is in DeviceLink.

private const val TRACKS_BEFORE = 20
private const val TRACKS_AFTER = 180
/** A paused track this close to its end is over: it starts anew. */
private const val END_SLACK_MS = 1_000L
/** The place is corrected right before the first sound only if it has moved further than this. */
private const val PLACE_SLACK_MS = 300L

internal enum class QueueRepeat(val wire: String, val mode: Int) {
    Off("off", Player.REPEAT_MODE_OFF), All("all", Player.REPEAT_MODE_ALL), One("one", Player.REPEAT_MODE_ONE)
}

/** A part of a queue in the order of playback. [index] is the current track, [wave] are the places filled by "My wave". */
internal data class PlayQueue(val tracks: List<PlayingTrack>, val index: Int, val positionMs: Long,
                              val repeat: QueueRepeat = QueueRepeat.Off, val wave: Set<Int> = emptySet())

/** Indices to send around [current] and which of them is the current one. A negative neighbour is none. */
internal fun queueWindow(current: Int, previous: (Int) -> Int, next: (Int) -> Int): Pair<List<Int>, Int> {
    fun walk(count: Int, step: (Int) -> Int) = generateSequence(step(current)) { step(it) }.takeWhile { it >= 0 }.take(count).toList()
    val before = walk(TRACKS_BEFORE, previous).reversed()
    return before + current + walk(TRACKS_AFTER, next) to before.size
}

/** The queue of this phone for another device. Null if there is nothing to hand over. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun Player.playQueue(collection: CollectionSnapshot, ofWave: (uri: String) -> Boolean): PlayQueue? {
    val current = playState(collection, volume = 1f) // A queue has no volume.
    val track = current.track?.takeIf { it.title.isNotBlank() } ?: return null
    val timeline = currentTimeline
    val (order, at) = queueWindow(currentMediaItemIndex,
        { timeline.getPreviousWindowIndex(it, Player.REPEAT_MODE_OFF, shuffleModeEnabled) },
        { timeline.getNextWindowIndex(it, Player.REPEAT_MODE_OFF, shuffleModeEnabled) })
    fun rows(indices: List<Int>) = indices.map { index ->
        val item = getMediaItemAt(index)
        val row = item.localTrack(item.mediaMetadata.durationMs ?: 0)
        row.playingTrack(collection.localRecord(row)) to ofWave(item.mediaId)
    }.filter { it.first.title.isNotBlank() }
    val before = rows(order.take(at))
    val all = before + (track to ofWave(currentMediaItem?.mediaId.orEmpty())) + rows(order.drop(at + 1))
    return PlayQueue(all.map { it.first }, before.size, current.positionMs,
        QueueRepeat.entries.find { it.mode == repeatMode } ?: QueueRepeat.Off, all.indices.filterTo(HashSet()) { all[it].second })
}

internal data class QueuePlace(val index: Int, val positionMs: Long)

private fun PlayingTrack.isSame(other: PlayingTrack) = when {
    uid.isNotEmpty() && other.uid.isNotEmpty() -> uid == other.uid
    externalId.isNotEmpty() && other.externalId.isNotEmpty() -> provider == other.provider && externalId == other.externalId
    else -> trackKey(title, artist) == trackKey(other.title, other.artist)
}

/** Where in this queue its owner is now. Null if it plays something that is not here. */
internal fun PlayQueue.place(owner: HeardState?, now: Long): QueuePlace? {
    val track = owner?.state?.track ?: return QueuePlace(index, positionMs)
    val found = (index..tracks.lastIndex).firstOrNull { tracks[it].isSame(track) }
        ?: (index - 1 downTo 0).firstOrNull { tracks[it].isSame(track) } ?: return null
    val position = owner.positionAt(now)
    val over = owner.state.status == PlayStatus.Paused && track.durationMs > 0 && position > track.durationMs - END_SLACK_MS
    return QueuePlace(found, if (over) 0 else position)
}

/**
 * What to play here for a track of another device: a file of this phone, else the same copy in the network, else,
 * where that source [isOff], a track without a source, for which StreamResolver looks for a replacement when its turn comes.
 */
internal fun PlayingTrack.here(collection: CollectionSnapshot, files: TrackIndex?, isOff: (provider: String) -> Boolean): Track {
    val record = collection.record(this)
    val file = record?.let { files?.match(it) } ?: files?.match(title, artist, durationMs)
    if (file != null) return file
    val known = track(record)
    val off = isOff(known.provider)
    return networkTrack(if (off) "" else known.provider, if (off) "" else known.externalId, title, artist, durationMs,
        album, coverUrl, known.isrc)
}

/** The music is on its way to [device] from [source]. [startedAt] is when playback here began last before that. */
internal data class Transfer(val device: String, val source: String, val startedAt: Long?)

/** [here]: this phone could not play it. Otherwise [device] has not answered. [told]: already shown over other screens. */
internal data class TransferFailure(val device: Device, val here: Boolean, val told: Boolean = false)

internal enum class TakeResult { Playing, Failed,
    /** The user has chosen something else in the player meanwhile. */
    Dropped }

/** The player of this phone as a transfer needs it. */
internal interface TransferStage {
    /** Finds the track and loads it from [positionMs] apart from the player. False if it cannot be played here. */
    suspend fun prepare(track: PlayingTrack, positionMs: Long): Boolean
    /** Puts [queue] into the player and returns at the first sound. [position] tells the place at any moment. */
    suspend fun start(queue: PlayQueue, index: Int, position: () -> Long): TakeResult
    /** Drops what [prepare] has loaded. */
    fun release()
}

/** Loads the track in a second player, so that the queue here stays as it is until the track is known to play. */
internal class PlayerStage(private val app: ZeroApplication, private val main: ExoPlayer,
                           private val createPlayer: () -> ExoPlayer) : TransferStage {
    private var preview: ExoPlayer? = null
    private var ready: Pair<PlayingTrack, Track>? = null

    override suspend fun prepare(track: PlayingTrack, positionMs: Long): Boolean {
        release()
        val here = app.here(listOf(track)).single()
        val item = here.mediaItem()
        val player = createPlayer().also { preview = it }
        val loaded = CompletableDeferred<Boolean>()
        val handler = Handler(player.applicationLooper)
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) loaded.complete(true)
            }

            override fun onPlayerError(error: PlaybackException) {
                // The same second attempt as in PlaybackService.
                if (generateSequence<Throwable>(error) { it.cause }.any { it is EOFException } &&
                    app.storage.retryProgressiveStream(item.mediaId)) handler.post { if (preview === player) player.prepare() }
                else loaded.complete(false)
            }
        })
        player.setMediaItem(item, positionMs)
        player.prepare()
        return loaded.await().also { if (it) ready = track to here }
    }

    override suspend fun start(queue: PlayQueue, index: Int, position: () -> Long): TakeResult {
        val found = ready?.takeIf { it.first == queue.tracks[index] }?.second
        val tracks = app.here(queue.tracks).mapIndexed { at, track -> if (at == index && found != null) found else track }
        val end = preview?.duration?.takeIf { it != C.TIME_UNSET && it > 0 }?.let { (it - END_SLACK_MS).coerceAtLeast(0) }
            ?: Long.MAX_VALUE
        // Closes the cache entry, and the player reads from it what has been loaded.
        release()
        main.playWhenReady = false
        main.shuffleModeEnabled = false
        main.repeatMode = queue.repeat.mode
        val from = position().coerceAtMost(end)
        main.setMediaItems(app.wave.take(tracks, queue.wave, index), index, from)
        main.prepare()

        val loaded = CompletableDeferred<Unit>()
        val result = CompletableDeferred<TakeResult>()
        fun finish(value: TakeResult) {
            result.complete(value)
            loaded.complete(Unit)
        }
        val listener = object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) finish(TakeResult.Dropped)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) loaded.complete(Unit)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) { if (isPlaying) finish(TakeResult.Playing) }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) finish(
                    if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) TakeResult.Dropped else TakeResult.Failed)
            }

            override fun onPlayerError(error: PlaybackException) = finish(TakeResult.Failed)
        }
        main.addListener(listener)
        var outcome: TakeResult? = null
        try {
            loaded.await()
            if (!result.isCompleted) {
                val now = position().coerceAtMost(end)
                if (abs(now - main.currentPosition) > PLACE_SLACK_MS) main.seekTo(now)
                main.play()
                // Refused at once, for example during a call.
                if (!main.playWhenReady) finish(TakeResult.Failed)
            }
            return result.await().also { outcome = it }
        } finally {
            main.removeListener(listener)
            if (outcome == null || outcome == TakeResult.Failed) main.pause()
        }
    }

    override fun release() {
        preview?.release()
        preview = null
        ready = null
    }
}
