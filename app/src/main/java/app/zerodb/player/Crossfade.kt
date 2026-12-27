package app.zerodb.player

import android.os.Handler
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer

internal fun crossfadeFraction(remaining: Long, startedAt: Long) =
    (1f - remaining.toFloat() / startedAt.coerceAtLeast(1L)).coerceIn(0f, 1f)

@androidx.annotation.OptIn(UnstableApi::class)
internal class Crossfade(private val main: ExoPlayer, private val audio: AudioControl,
                         private val createPlayer: () -> ExoPlayer) : Player.Listener {
    private val handler = Handler(main.applicationLooper)
    private var next: ExoPlayer? = null
    private var target: MediaItem? = null
    private var targetIndex = -1
    private var fadeStart = 0L
    private var handoffAt = 0L
    private val timer = Runnable { tick(); schedule() }

    init {
        main.addListener(this)
        audio.crossfadeChanged = ::refresh
    }

    private fun schedule() {
        handler.removeCallbacks(timer)
        if (handoffAt != 0L || (audio.crossfadeSeconds > 0 && main.isPlaying && main.hasNextMediaItem())) {
            handler.postDelayed(timer, if (next != null) 35 else 200)
        }
    }

    private fun refresh() {
        reset()
        schedule()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = refresh()

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (!isPlaying && handoffAt == 0L) reset()
        schedule()
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) refresh()
    }

    override fun onRepeatModeChanged(repeatMode: Int) = refresh()

    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = refresh()

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (handoffAt != 0L && reason == Player.DISCONTINUITY_REASON_SEEK && newPosition.mediaItemIndex == targetIndex) return
        if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION && fadeStart > 0 && newPosition.mediaItemIndex == targetIndex) {
            handler.post { if (main.currentMediaItem == target) handoff() }
        } else refresh()
    }

    override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
        if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) refresh()
    }

    private fun tick() {
        if (handoffAt != 0L) {
            if (main.isPlaying || (SystemClock.elapsedRealtime() - handoffAt) > 4000) reset()
            return
        }
        val duration = main.duration
        if (!main.isPlaying || duration <= 0 || main.repeatMode == Player.REPEAT_MODE_ONE ||
            audio.sleepTimer == SleepTimerState.EndOfTrack || !main.hasNextMediaItem()) {
            if (next != null) reset()
            return
        }
        val window = (audio.crossfadeSeconds * 1000L * main.playbackParameters.speed).toLong()
        val remaining = duration - main.currentPosition
        if (remaining > window + 5000 || duration < window * 2) return
        val index = main.nextMediaItemIndex
        val item = main.getMediaItemAt(index)
        if (index != targetIndex || item != target) {
            reset()
            targetIndex = index
            target = item
            next = createPlayer().apply {
                volume = 0f
                audio.route(this)
                addListener(object : Player.Listener {
                    override fun onTracksChanged(tracks: androidx.media3.common.Tracks) = audio.preparePreview(tracks)
                })
                setMediaItem(item)
                prepare()
            }
        }
        val preview = next ?: return
        if (preview.playbackState != Player.STATE_READY || preview.duration <= window + 1000) return
        if (remaining > window) return
        if (fadeStart == 0L) {
            // If the second item did not buffer in time, keep the normal transition.
            if (remaining < 250) return
            fadeStart = remaining
            audio.crossfadeControlsVolume = true
            preview.playbackParameters = main.playbackParameters
            preview.play()
        }
        val mix = crossfadeFraction(remaining, fadeStart)
        main.volume = audio.normalVolume(main) * (1f - mix)
        preview.volume = audio.normalVolume(preview) * mix
        if (remaining <= 85) handoff()
    }

    private fun handoff() {
        val preview = next ?: return
        val item = target ?: return
        if (main.mediaItemCount <= targetIndex || main.getMediaItemAt(targetIndex) != item) { reset(); return }
        handoffAt = SystemClock.elapsedRealtime()
        main.volume = 0f
        preview.volume = audio.normalVolume(preview)
        main.seekTo(targetIndex, preview.currentPosition)
    }

    private fun reset() {
        val hadPreview = next != null
        next?.release()
        audio.crossfadeControlsVolume = false
        if (hadPreview) main.volume = audio.normalVolume(main)
        next = null
        target = null
        targetIndex = -1
        fadeStart = 0L
        handoffAt = 0L
    }

    fun release() {
        audio.crossfadeChanged = null
        main.removeListener(this)
        handler.removeCallbacks(timer)
        reset()
    }
}
