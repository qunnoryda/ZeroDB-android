package app.zerodb.player

import androidx.media3.common.Player
import kotlin.math.abs

// What a device of the account plays and how it is controlled from another one.
// of the desktop.

private const val STATE_GAP_MS = 300L
private const val STATE_REFRESH_MS = 25_000L
private const val POSITION_SLACK_MS = 500L
/** Beginnings of playback closer than this count as simultaneous. */
private const val SAME_START_MS = 500L
private const val VOLUME_GAP_MS = 200L
private const val REMEMBERED_COMMANDS = 32

internal enum class PlayStatus(val wire: String) {
    Playing("playing"), Paused("paused"), Loading("loading"), Stopped("stopped");

    /** Music sounds or is about to. */
    val running get() = this == Playing || this == Loading
}

/** The IDs are those of the synced `recording` row. Never holds a path to a file. */
internal data class PlayingTrack(
    val title: String, val artist: String, val uid: String = "", val provider: String = "", val externalId: String = "",
    val isrc: String = "", val album: String = "", val durationMs: Long = 0, val coverUrl: String = "",
)

/**
 * [track] is null only when stopped. [activeMs] is how long ago playback began on that device,
 * null if nothing has been played there since its app was started.
 */
internal data class PlayState(
    val status: PlayStatus, val positionMs: Long = 0, val speed: Float = 1f, val volume: Float = 1f,
    val track: PlayingTrack? = null, val activeMs: Long? = null,
) {
    /** Where playback is [elapsedMs] after this state was true. */
    fun positionAfter(elapsedMs: Long): Long {
        if (status != PlayStatus.Playing) return positionMs
        val position = positionMs + (elapsedMs.coerceAtLeast(0) * speed.toDouble()).toLong()
        val end = track?.durationMs ?: 0
        return if (end > 0) position.coerceAtMost(end) else position
    }
}

/** What one device may ask another to do. */
internal sealed class RemoteAction(val wire: String) {
    data object Play : RemoteAction("play")
    data object Pause : RemoteAction("pause")
    data object Next : RemoteAction("next")
    data object Previous : RemoteAction("previous")
    data class Seek(val positionMs: Long) : RemoteAction("seek")
    data class Volume(val volume: Float) : RemoteAction("volume")
    /** Move the music of the account there. */
    data object Take : RemoteAction("take")
}

/** Commands already carried out. */
internal class SeenCommands {
    private val ids = LinkedHashSet<String>()

    /** False for a repeat. */
    fun add(id: String): Boolean {
        if (!ids.add(id)) return false
        if (ids.size > REMEMBERED_COMMANDS) ids.remove(ids.first())
        return true
    }
}

/** Thins out the values of a volume slider without losing the last one. */
internal class VolumeSender {
    private var waiting: Float? = null
    private var sentAt: Long? = null

    fun offer(volume: Float) { waiting = volume }

    /** In how many ms to send, or null if there is nothing to send. */
    fun wait(now: Long): Long? = if (waiting == null) null
        else sentAt?.let { (VOLUME_GAP_MS - (now - it)).coerceAtLeast(0) } ?: 0

    fun take(now: Long): Float? = waiting?.also {
        waiting = null
        sentAt = now
    }
}

/** Decides when this device tells the others what it plays. One per connection. */
internal class StateSender {
    private var sent: PlayState? = null
    private var sentAt = 0L
    private var asked = false
    private var confirming = false

    fun ask() { asked = true }

    /** A command has been carried out: its sender waits for a state, even an unchanged or empty one. */
    fun confirm() { confirming = true }

    fun sent(state: PlayState, now: Long) {
        sent = state
        sentAt = now
        asked = false
        confirming = false
    }

    /** In how many ms to look again and send what is true then: 0 is now, null is not until something changes. */
    fun wait(state: PlayState, others: Boolean, now: Long): Long? {
        if (state.track == null) asked = false
        val last = sent ?: return if (confirming || asked || others && state.track != null) 0 else null
        val since = now - sentAt
        return when {
            // A device that asks may not be in our list yet.
            confirming || asked -> STATE_GAP_MS - since
            !others -> null
            differs(last, state, since) -> STATE_GAP_MS - since
            state.status == PlayStatus.Playing -> STATE_REFRESH_MS - since
            else -> null
        }?.coerceAtLeast(0)
    }

    private fun differs(last: PlayState, state: PlayState, since: Long) =
        last.copy(positionMs = 0, activeMs = last.activeMs?.plus(since)) != state.copy(positionMs = 0) ||
            state.track != null && abs(last.positionAfter(since) - state.positionMs) > POSITION_SLACK_MS
}

/** A state of another device, when it came and when playback began there, by the clock of this one. */
internal data class HeardState(val state: PlayState, val at: Long, val startedAt: Long? = state.activeMs?.let { at - it }) {
    fun positionAt(now: Long) = state.positionAfter(now - at)
}

/** The latest state of every other device, and what it should be after a command it has not answered yet. */
internal class HeardStates {
    private val seqs = mutableMapOf<String, Long>()
    private var guesses = emptyMap<String, HeardState>()
    /** The first command without an answer, by device. */
    private val unanswered = mutableMapOf<String, String>()
    var byDevice = emptyMap<String, HeardState>()
        private set
    /** Devices that have not answered a command in time. */
    var silent = emptySet<String>()
        private set
    /** [byDevice] with the expected results of commands. */
    val shown get() = byDevice + guesses

    fun accept(from: String, seq: Long, state: PlayState, now: Long) {
        if (seq <= (seqs[from] ?: Long.MIN_VALUE)) return
        seqs[from] = seq
        byDevice = byDevice + (from to HeardState(state, now))
        settle(setOf(from))
    }

    /** Shows the result of [action] in advance. False if the device has no track to control. */
    fun expect(device: String, action: RemoteAction, now: Long): Boolean {
        val heard = shown[device]?.takeIf { it.state.track != null } ?: return false
        val state = heard.state
        val guess = when (action) {
            RemoteAction.Play -> HeardState(state.copy(status = PlayStatus.Playing, positionMs = heard.positionAt(now)), now,
                if (state.status.running) heard.startedAt else now)
            RemoteAction.Pause -> heard.copy(
                state = state.copy(status = PlayStatus.Paused, positionMs = heard.positionAt(now)), at = now)
            is RemoteAction.Seek -> heard.copy(state = state.copy(positionMs = action.positionMs), at = now)
            is RemoteAction.Volume -> heard.copy(state = state.copy(volume = action.volume))
            RemoteAction.Next, RemoteAction.Previous, RemoteAction.Take -> return true
        }
        guesses = guesses + (device to guess)
        return true
    }

    fun sent(device: String, id: String) { unanswered.putIfAbsent(device, id) }

    /** The time to answer [id] is over: without any state since then, what was before is shown again. */
    fun expire(device: String, id: String) {
        if (unanswered[device] != id) return
        settle(setOf(device))
        silent = silent + device
    }

    private fun settle(devices: Set<String>) {
        guesses = guesses - devices
        unanswered.keys.removeAll(devices)
        silent = silent - devices
    }

    fun forget(devices: Set<String>) {
        seqs.keys.removeAll(devices)
        byDevice = byDevice - devices
        settle(devices)
    }
}

/** Notices when playback begins on this device. The next track, seeking and loading are not a new beginning. */
internal class PlaybackStart {
    private var running = false
    var at: Long? = null
        private set

    fun observe(state: PlayState?, now: Long) {
        val runs = state?.status?.running == true
        if (runs && !running) at = now
        running = runs
    }
}

/** A device with a track that has been played since its app was started. */
internal data class Contender(val id: String, val running: Boolean, val startedAt: Long)

/** The one device of the account whose music everyone shows and controls. */
internal fun activeDevice(contenders: List<Contender>): String? {
    val rivals = contenders.filter { it.running }.ifEmpty { contenders }
    val latest = rivals.maxOfOrNull { it.startedAt } ?: return null
    return rivals.filter { latest - it.startedAt < SAME_START_MS }.maxOf { it.id }
}

/** [own] is what this device plays and [startedAt] when that began. Devices that are not online do not count. */
internal fun contenders(devices: List<Device>, me: String?, own: PlayState?, startedAt: Long?,
                        heard: Map<String, HeardState>): List<Contender> = devices.mapNotNull {
    val (state, start) = if (it.id == me) own to startedAt else heard[it.id].let { other -> other?.state to other?.startedAt }
    if (state?.track == null || start == null) null else Contender(it.id, state.status.running, start)
}

/** The other device the music of the account is on. [heard] always has a track. */
internal data class Elsewhere(val device: Device, val heard: HeardState, val silent: Boolean)

internal fun playStatus(playbackState: Int, playWhenReady: Boolean, playing: Boolean, failed: Boolean) = when {
    playing -> PlayStatus.Playing
    failed || !playWhenReady -> PlayStatus.Paused
    playbackState == Player.STATE_BUFFERING -> PlayStatus.Loading
    else -> PlayStatus.Paused
}

/** [record] is the row of this track in the collection, if there is one. */
internal fun Track.playingTrack(record: SyncRow?): PlayingTrack {
    val own = provider.isNotBlank() && externalId.isNotBlank()
    return PlayingTrack(
        title = title, artist = artist, uid = record?.uid.orEmpty(),
        provider = if (own) provider else record?.text("provider").orEmpty(),
        externalId = if (own) externalId else record?.text("external_id").orEmpty(),
        isrc = isrc.ifBlank { record?.text("isrc").orEmpty() },
        album = album, durationMs = duration,
        // Covers of a personal music server are IDs, not addresses.
        coverUrl = uri.onlineInfo()?.queryParameter("art")?.takeIf { it.startsWith("https://") }.orEmpty(),
    )
}

/** The row of a track another device plays. */
internal fun CollectionSnapshot.record(playing: PlayingTrack) =
    records[playing.uid] ?: localRecord(playing.track(null))

/** The same track for the screens of this phone. What the other device did not tell comes from [record]. */
internal fun PlayingTrack.track(record: SyncRow?): Track {
    val known = provider.isNotBlank() && externalId.isNotBlank()
    return networkTrack(
        if (known) provider else record?.text("provider").orEmpty(),
        if (known) externalId else record?.text("external_id").orEmpty(),
        // The length may become known later, and the address tells one track from another.
        title, artist, 0, album, coverUrl, isrc.ifBlank { record?.text("isrc").orEmpty() }).copy(duration = durationMs)
}

/** [volume] is the one of [RemoteVolume]: the player's own one belongs to loudness levelling and crossfade. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun Player.playState(collection: CollectionSnapshot, volume: Float): PlayState {
    val speed = playbackParameters.speed
    val item = currentMediaItem ?: return PlayState(PlayStatus.Stopped, speed = speed, volume = volume)
    val track = item.localTrack(duration.takeIf { it > 0 } ?: item.mediaMetadata.durationMs ?: 0)
    return PlayState(playStatus(playbackState, playWhenReady, isPlaying, playerError != null),
        currentPosition.coerceAtLeast(0), speed, volume, track.playingTrack(collection.localRecord(track)))
}

/** Does what the same button on this phone does. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun Player.perform(action: RemoteAction, volume: RemoteVolume) {
    when (action) {
        RemoteAction.Play -> resume()
        RemoteAction.Pause -> pause()
        RemoteAction.Next -> seekToNextMediaItem()
        RemoteAction.Previous -> seekToPrevious()
        is RemoteAction.Seek -> if (currentMediaItem != null) {
            val end = duration.takeIf { it > 0 } ?: currentMediaItem?.mediaMetadata?.durationMs?.takeIf { it > 0 }
            seekTo(action.positionMs.coerceIn(0, end ?: Long.MAX_VALUE))
        }
        is RemoteAction.Volume -> volume.set(action.volume)
        RemoteAction.Take -> {} // DeviceLink sees to it.
    }
}
