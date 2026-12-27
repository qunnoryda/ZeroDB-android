package app.zerodb.player

import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player

fun MediaItem.localTrack(durationMs: Long): Track {
    val info = mediaId.onlineInfo()
    return Track(mediaId, mediaMetadata.title?.toString().orEmpty(),
        mediaMetadata.artist?.toString().orEmpty(), mediaMetadata.albumTitle?.toString().orEmpty(),
        0, 0, 0, durationMs.coerceAtLeast(0), info?.queryParameter("p").orEmpty(),
        info?.queryParameter("id").orEmpty(), info?.queryParameter("isrc").orEmpty())
}

// Measure actual playback, not position jumps, loading time or time spent paused.
internal class ListeningHistory(private val player: Player, private val sync: CollectionSync,
                                private val listenBrainz: ListenBrainz) : Player.Listener {
    private var item: MediaItem? = null
    private var user: String? = null
    private var started = 0L
    private var listened = 0L
    private var duration = 0L
    private var resumed: Long? = null

    private fun pause() {
        resumed?.let { listened += SystemClock.elapsedRealtime() - it }
        resumed = null
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        finish(reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)
    }

    override fun onEvents(player: Player, events: Player.Events) {
        pause()
        if (player.playbackState == Player.STATE_ENDED || player.playbackState == Player.STATE_IDLE) {
            finish(player.playbackState == Player.STATE_ENDED)
            return
        }
        if (item != null && user != sync.owner) finish(false)
        if (player.isPlaying) {
            if (item == null) {
                item = player.currentMediaItem ?: return
                started = System.currentTimeMillis()
                user = sync.owner
            }
            resumed = SystemClock.elapsedRealtime()
        }
        if (player.duration > 0) duration = player.duration
    }

    fun finish(ended: Boolean) {
        pause()
        val track = item?.localTrack(duration)
        val start = started
        val elapsed = listened
        if (track != null) listenBrainz.record(track, start, elapsed)
        if (track != null && user != null && user == sync.owner && countsAsPlay(duration, elapsed, ended)) {
            sync.edit { history(track, start, elapsed, ended) }
        }
        listened = 0
        duration = 0
        item = null
        user = null
    }
}
