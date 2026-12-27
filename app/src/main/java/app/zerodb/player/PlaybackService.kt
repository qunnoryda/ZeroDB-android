package app.zerodb.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.EOFException

class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private var history: ListeningHistory? = null
    private var crossfade: Crossfade? = null
    private var resume: PlaybackResume? = null

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val storage = (application as ZeroApplication).storage
        val source = storage.playback()
        val audio = (application as ZeroApplication).audio
        val player = ExoPlayer.Builder(this, SoundRenderers(this, { audio.eqSettings }, { audio.boost }))
            .setLoadControl(streamingBuffer())
            .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(source))
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(androidx.media3.common.C.WAKE_MODE_NETWORK)
            .setDeviceVolumeControlEnabled(true) // Reports changes of the phone's volume to the other devices.
            .build()
        val app = application as ZeroApplication
        app.devices.playback = { player.playState(app.collection.snapshot, audio.remoteVolume.value) }
        app.devices.perform = { player.perform(it, audio.remoteVolume) }
        app.devices.queue = { player.playQueue(app.collection.snapshot, app.wave::owns) }
        app.devices.fallSilent = { if (player.playWhenReady) player.pause() }
        player.addListener(object : Player.Listener {
            private val handler = Handler(player.applicationLooper)

            override fun onPlayerError(error: PlaybackException) {
                if (generateSequence<Throwable>(error) { it.cause }.none { it is EOFException }) return
                val uri = player.currentMediaItem?.localConfiguration?.uri?.toString() ?: return
                handler.post {
                    // Preparing again preserves the queue and the playback position.
                    if (player.playerError === error && storage.retryProgressiveStream(uri)) {
                        Log.i("ZeroDBPlayback", "Retrying interrupted audio with a fresh cache entry")
                        player.prepare()
                    }
                }
            }

            override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) = audio.remoteVolume.systemChanged()

            override fun onEvents(player: Player, events: Player.Events) {
                if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) && player.playerError != null) {
                    player.prepare()
                }
                app.devices.setPlaying(player.playWhenReady &&
                    (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING),
                    hasTrack = player.currentMediaItem != null)
                app.devices.playbackChanged()
            }
        })
        player.preloadConfiguration = ExoPlayer.PreloadConfiguration(5_000_000L)
        audio.attachPlayer(player)
        val createPreview = {
            ExoPlayer.Builder(this, SoundRenderers(this, { audio.eqSettings }, { audio.previewBoost }))
                .setLoadControl(streamingBuffer())
                .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(source))
                .setAudioAttributes(AudioAttributes.DEFAULT, false)
                .build()
        }
        crossfade = Crossfade(player, audio, createPreview)
        app.devices.stage = PlayerStage(app, player, createPreview)
        history = ListeningHistory(player, (application as ZeroApplication).collection,
            (application as ZeroApplication).listenBrainz).also { player.addListener(it) }
        app.wave.attach(player)
        val resumeState = PlaybackResume(app, player).also { resume = it }
        val openPlayer = Intent(this, MainActivity::class.java).setAction(ACTION_OPEN_PLAYER)
        val open = PendingIntent.getActivity(this, 0, openPlayer,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, player)
            .setBitmapLoader(sessionBitmapLoader(application as ZeroApplication))
            .setSessionActivity(open)
            .setCallback(object : MediaSession.Callback {
                @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
                override fun onConnectAsync(session: MediaSession, controller: MediaSession.ControllerInfo):
                    com.google.common.util.concurrent.ListenableFuture<MediaSession.ConnectionResult> {
                    val internal = controller.packageName == packageName
                    if (!internal && !controller.isTrusted) {
                        return Futures.immediateFuture(MediaSession.ConnectionResult.reject())
                    }
                    return Futures.transformAsync(Futures.nonCancellationPropagating(resumeState.ready), {
                        if (internal) super.onConnectAsync(session, controller)
                        else {
                            val commands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                                .remove(Player.COMMAND_SET_MEDIA_ITEM)
                                .remove(Player.COMMAND_CHANGE_MEDIA_ITEMS)
                                .build()
                            Futures.immediateFuture(MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                                .setAvailablePlayerCommands(commands).build())
                        }
                    }, ContextCompat.getMainExecutor(this@PlaybackService))
                }
            }).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        resume?.checkpoint()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        (application as ZeroApplication).devices.run {
            setPlaying(false, hasTrack = false)
            playback = null
            perform = null
            fallSilent = null
            queue = null
            stage = null
        }
        resume?.release()
        crossfade?.release()
        (application as ZeroApplication).audio.detachPlayer()
        history?.finish(false)
        (application as ZeroApplication).wave.detach()
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }
}

private const val PLAYBACK_CHECKPOINT_MS = 10_000L

private class PlaybackResume(private val context: ZeroApplication, private val player: Player) : Player.Listener {
    val ready: SettableFuture<Unit> = SettableFuture.create()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(player.applicationLooper)
    private var items = emptyList<MediaItem>()
    private var playlistChanged = false
    private var previous: PlaybackCheckpoint? = null
    private val tick = object : Runnable {
        override fun run() {
            checkpoint()
            if (player.isPlaying) handler.postDelayed(this, PLAYBACK_CHECKPOINT_MS)
        }
    }

    init {
        player.addListener(this)
        scope.launch {
            try {
                val saved = PlaybackResumeDisk.read(context)
                val queue = saved?.queue
                if (!playlistChanged && player.mediaItemCount == 0 && !player.playWhenReady && queue != null) {
                    player.setMediaItems(context.wave.restore(queue.tracks), queue.index, queue.positionMs)
                    player.shuffleModeEnabled = queue.shuffle
                }
                if (saved != null) player.repeatMode = saved.repeatMode
            } finally {
                if (ready.set(Unit)) {
                    checkpoint()
                    playlistChanged = false
                }
            }
        }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
        items = List(player.mediaItemCount) { player.getMediaItemAt(it) }
        playlistChanged = true
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        if (ready.isDone && !ready.isCancelled) PlaybackResumeDisk.saveRepeatMode(context, repeatMode)
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)) {
            handler.removeCallbacks(tick)
            if (player.isPlaying) handler.postDelayed(tick, PLAYBACK_CHECKPOINT_MS)
        }
        if (playlistChanged || events.containsAny(
                Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_POSITION_DISCONTINUITY,
                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                Player.EVENT_REPEAT_MODE_CHANGED,
                Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_IS_PLAYING_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED,
            )
        ) {
            checkpoint()
        }
        if (ready.isDone) playlistChanged = false
    }

    fun checkpoint() {
        if (!ready.isDone || ready.isCancelled) return
        val index = player.currentMediaItemIndex
        val next = if (index in items.indices) PlaybackCheckpoint(
            items = items,
            index = index,
            positionMs = if (player.playbackState == Player.STATE_ENDED) 0L else player.contentPosition.coerceAtLeast(0L),
            durationMs = player.duration.takeIf { it > 0L } ?: items[index].mediaMetadata.durationMs ?: 0L,
            shuffle = player.shuffleModeEnabled,
            repeatMode = player.repeatMode,
        ) else null
        if (next != previous || (next == null && playlistChanged)) {
            previous = next
            PlaybackResumeDisk.write(context, next)
        }
    }

    fun release() {
        checkpoint()
        ready.cancel(false)
        scope.cancel()
        handler.removeCallbacks(tick)
        player.removeListener(this)
    }
}

private data class PlaybackCheckpoint(
    val items: List<MediaItem>,
    val index: Int,
    val positionMs: Long,
    val durationMs: Long,
    val shuffle: Boolean,
    val repeatMode: Int,
) {
    fun encode(): String {
        // The codec reads only its retained window around the current index.
        val tracks = object : AbstractList<Track>() {
            override val size: Int get() = items.size

            override fun get(index: Int): Track {
                val item = items[index]
                val duration = if (index == this@PlaybackCheckpoint.index) durationMs else item.mediaMetadata.durationMs ?: 0L
                return item.localTrack(duration)
            }
        }
        return encodePlaybackSnapshot(PlaybackSnapshot(tracks, index, positionMs, shuffle, repeatMode))
    }
}

private data class SavedPlayback(val queue: PlaybackSnapshot?, val repeatMode: Int)

// Queue snapshots are read and written in order across playback service restarts.
private object PlaybackResumeDisk {
    private const val PREFS = "playback_resume"
    private const val SNAPSHOT = "queue"
    private const val REPEAT_MODE = "repeat_mode"
    private val work = Channel<() -> Unit>(Channel.UNLIMITED)

    init {
        CoroutineScope(Dispatchers.IO).launch {
            for (operation in work) operation()
        }
    }

    suspend fun read(context: Context): SavedPlayback? {
        val result = CompletableDeferred<SavedPlayback?>()
        work.send {
            val saved = runCatching {
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val queue = prefs.getString(SNAPSHOT, null)?.let(::decodePlaybackSnapshot)
                val repeatMode = prefs.getInt(REPEAT_MODE, -1)
                    .takeIf { it in Player.REPEAT_MODE_OFF..Player.REPEAT_MODE_ALL }
                if (repeatMode == null && queue != null) saveRepeatMode(context, queue.repeatMode)
                SavedPlayback(queue, repeatMode ?: queue?.repeatMode ?: Player.REPEAT_MODE_OFF)
            }.getOrNull()
            result.complete(saved)
        }
        return result.await()
    }

    fun saveRepeatMode(context: Context, repeatMode: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(REPEAT_MODE, repeatMode).apply()
    }

    fun write(context: Context, checkpoint: PlaybackCheckpoint?) {
        work.trySend {
            val result = runCatching {
                val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                if (checkpoint == null) edit.remove(SNAPSHOT)
                else edit.putString(SNAPSHOT, checkpoint.encode())
                edit.commit()
            }
            if (result.getOrNull() != true) Log.w("PlaybackResume", "Could not save playback checkpoint")
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun streamingBuffer(): DefaultLoadControl = DefaultLoadControl.Builder()
    .setBufferDurationsMsForStreaming(15_000, 50_000, 450, 2_500)
    .build()
