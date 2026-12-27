package app.zerodb.player

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay

/** What the mini-player and the big player show and control: the player of this phone or the active device. */
interface Deck {
    /** Changes with every new track. */
    val key: Any?
    val track: Track
    /** Where to look for the cover, best first. */
    val covers: List<String>
    val playing: Boolean
    val buffering: Boolean
    val canSeek: Boolean
    val hasNext: Boolean
    val hasPrevious: Boolean
    val duration: Long
    fun positionNow(): Long
    fun toggle()
    fun next()
    fun previous()
    fun seek(positionMs: Long)
}

/** Another device of the account. Keeps the last known state while its screen is on its way out. */
internal class RemoteDeck(private val link: DeviceLink, private val collection: CollectionSync, first: Elsewhere) : Deck {
    private var last = first
    private val now: Elsewhere get() = link.elsewhere?.takeIf { it.device.id == last.device.id }?.also { last = it } ?: last
    private val state get() = now.heard.state
    val device get() = now.device
    val heard get() = now.heard
    val silent get() = now.silent
    val volume get() = state.volume

    private val found: Pair<SyncRow?, Track> by derivedStateOf {
        val playing = checkNotNull(state.track)
        collection.snapshot.record(playing).let { it to playing.track(it) }
    }
    /** The row of this track in the collection, if there is one. */
    val record: SyncRow? get() = found.first
    override val track: Track get() = found.second
    override val covers: List<String> by derivedStateOf {
        listOfNotNull(record?.let { collection.deviceIndex()?.match(it) }?.uri, track.uri)
    }
    override val key get() = track.uri
    override val playing get() = state.status.running
    override val buffering get() = state.status == PlayStatus.Loading
    override val canSeek get() = duration > 0
    override val hasNext get() = true
    override val hasPrevious get() = true
    override val duration get() = track.duration
    override fun positionNow() = heard.positionAt(link.clock())
    override fun toggle() = send(if (playing) RemoteAction.Pause else RemoteAction.Play)
    override fun next() = send(RemoteAction.Next)
    override fun previous() = send(RemoteAction.Previous)
    override fun seek(positionMs: Long) = send(RemoteAction.Seek(positionMs))
    fun setVolume(volume: Float) = send(RemoteAction.Volume(volume))
    private fun send(action: RemoteAction) = link.control(device.id, action)
}

/** The active device, else this phone, else null: nothing to show. */
@Composable
internal fun rememberDeck(playback: Playback?): Deck? {
    val app = LocalContext.current.applicationContext as ZeroApplication
    val link = app.devices
    val device by remember(link) { derivedStateOf { link.elsewhere?.device?.id } }
    val remote = remember(device) { link.elsewhere?.let { RemoteDeck(link, app.collection, it) } }
    return remote ?: playback?.takeIf { it.current != null }
}

@Composable
internal fun rememberPosition(deck: Deck): State<Long> {
    if (deck is Playback) return rememberPlaybackPosition(deck)
    val position = remember(deck, deck.key) { mutableLongStateOf(deck.positionNow()) }
    val heard = (deck as? RemoteDeck)?.heard
    LaunchedEffect(position, heard) {
        position.longValue = deck.positionNow()
        while (deck.playing) {
            delay(250)
            position.longValue = deck.positionNow()
        }
    }
    return position
}
