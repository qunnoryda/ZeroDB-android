package app.zerodb.player

import android.content.ComponentName
import androidx.core.net.toUri
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.*
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.delay

internal val LocalPlayback = compositionLocalOf<Playback?> { null }

class Playback(val player: MediaController) : Player.Listener, Deck {
    var current by mutableStateOf(player.currentMediaItem)
    override var playing by mutableStateOf(player.playWhenReady && player.playbackState != Player.STATE_ENDED && player.playerError == null)
    var shuffle by mutableStateOf(player.shuffleModeEnabled)
    var repeatMode by mutableIntStateOf(player.repeatMode)
    var errorCode by mutableStateOf(player.playerError?.errorCode)
        private set
    val failed get() = errorCode != null
    override var buffering by mutableStateOf(player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
        private set
    override var canSeek by mutableStateOf(player.isCurrentMediaItemSeekable)
        private set
    override var hasNext by mutableStateOf(player.hasNextMediaItem())
        private set
    override var hasPrevious by mutableStateOf(player.hasPreviousMediaItem())
        private set
    var index by mutableIntStateOf(player.currentMediaItemIndex)
    override var duration by mutableLongStateOf(player.displayDuration())
    var speed by mutableFloatStateOf(player.playbackParameters.speed)
    internal var queueTimeline by mutableStateOf(player.currentTimeline, referentialEqualityPolicy())
        private set
    val queue: List<MediaItem> by derivedStateOf {
        // Timeline changes during buffering are common even with the queue UI closed.
        val timeline = queueTimeline
        val window = Timeline.Window()
        List(timeline.windowCount) { timeline.getWindow(it, window).mediaItem }
    }

    override fun onEvents(player: Player, events: Player.Events) {
        current = player.currentMediaItem
        errorCode = player.playerError?.errorCode
        playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED && !failed
        buffering = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING
        canSeek = player.isCurrentMediaItemSeekable
        hasNext = player.hasNextMediaItem()
        hasPrevious = player.hasPreviousMediaItem()
        index = player.currentMediaItemIndex
        duration = player.displayDuration()
        shuffle = player.shuffleModeEnabled
        repeatMode = player.repeatMode
        speed = player.playbackParameters.speed
        if (events.contains(Player.EVENT_TIMELINE_CHANGED)) {
            queueTimeline = player.currentTimeline
        }
    }

    fun start(tracks: List<Track>, at: Int) {
        player.setMediaItems(tracks.map(Track::mediaItem), at, 0L)
        player.prepare()
        player.play()
    }

    fun startCollection(tracks: List<Track>, shuffled: Boolean) {
        if (tracks.isEmpty()) return
        player.shuffleModeEnabled = shuffled
        player.setMediaItems(tracks.map(Track::mediaItem), /* resetPosition = */ true)
        player.prepare()
        player.play()
    }

    fun jump(at: Int) {
        player.seekToDefaultPosition(at)
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    internal fun enqueue(tracks: List<Track>, next: Boolean): Boolean {
        if (tracks.isEmpty() || !player.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS)) return false
        val index = player.currentMediaItemIndex
        if (next && (player.shuffleModeEnabled || index !in 0 until player.mediaItemCount)) return false
        val items = tracks.map(Track::mediaItem)
        if (next) player.addMediaItems(index + 1, items)
        else player.addMediaItems(items)
        return true
    }

    internal fun moveQueuedItem(from: Int, to: Int, expectedTimeline: Timeline) {
        if (!canEditQueue(expectedTimeline) || player.shuffleModeEnabled) return
        val upcoming = (player.currentMediaItemIndex + 1) until player.mediaItemCount
        if (from in upcoming && to in upcoming && from != to) {
            player.moveMediaItem(from, to)
            // The event comes a moment later: until then a dropped row would jump back.
            queueTimeline = player.currentTimeline
        }
    }

    internal fun removeQueuedItem(index: Int, expectedTimeline: Timeline) {
        if (!canEditQueue(expectedTimeline) || index !in 0 until player.mediaItemCount) return
        val currentIndex = player.currentMediaItemIndex
        if (index != currentIndex && (player.shuffleModeEnabled || index > currentIndex)) {
            player.removeMediaItem(index)
        }
    }

    internal fun clearQueue(expectedTimeline: Timeline): Boolean {
        if (!canEditQueue(expectedTimeline) || player.mediaItemCount == 0) return false
        player.pause()
        player.clearMediaItems()
        return true
    }

    private fun canEditQueue(expectedTimeline: Timeline) =
        player.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS) && player.currentTimeline == expectedTimeline

    override val key get() = current
    override val track get() = (current ?: MediaItem.EMPTY).localTrack(duration)
    override val covers get() = listOfNotNull(current?.mediaId)
    override fun positionNow() = player.currentPosition
    override fun next() = player.seekToNextMediaItem()
    override fun previous() = player.seekToPrevious()
    override fun seek(positionMs: Long) = player.seekTo(positionMs)
    override fun toggle() {
        if (playing) player.pause()
        else player.resume()
    }
}

/** Plays on, also after an error and from the start of a finished queue. */
internal fun Player.resume() {
    if (playbackState == Player.STATE_ENDED) seekToDefaultPosition(0)
    if (playbackState == Player.STATE_IDLE) prepare()
    play()
}

internal fun Track.mediaItem(): MediaItem = MediaItem.Builder().setMediaId(uri).setUri(uri)
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setArtist(artist)
            .setTitle(title)
            .setAlbumTitle(album)
            .setArtworkUri(sessionArtworkKey(uri)?.toUri())
            .setDurationMs(duration.takeIf { it > 0 })
            .build(),
    )
    .build()

private fun Player.displayDuration(): Long =
    duration.takeIf { it > 0 } ?: (currentMediaItem?.mediaMetadata?.durationMs ?: 0L)

@Composable
internal fun rememberPlaybackPosition(playback: Playback): State<Long> {
    val item = playback.current
    val player = playback.player
    val position = remember(player, item) { mutableLongStateOf(player.currentPosition) }
    DisposableEffect(player, item) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                position.longValue = player.currentPosition
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    LaunchedEffect(player, item, playback.playing) {
        while (playback.playing) {
            position.longValue = player.currentPosition
            delay(250)
        }
    }
    return position
}

@Composable
fun rememberPlayback(): Playback? {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var playback by remember { mutableStateOf<Playback?>(null) }
    LaunchedEffect(context, lifecycle) {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            maintainPlaybackConnection(context, { token }) { playback = it }
        }
    }
    return playback
}
