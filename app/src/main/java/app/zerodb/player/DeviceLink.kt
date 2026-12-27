package app.zerodb.player

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val HEARTBEAT = 25.seconds
private val JOIN_TIMEOUT = 15.seconds
private val BACKOFF = listOf(1.seconds, 2.seconds, 5.seconds, 10.seconds, 30.seconds)
private val DENIED_RETRY = 10.minutes
private val TOKEN_RETRY = 2.minutes
/** Covers a rotation of the screen and the gap between tracks. Android freezes a cached process after about 10 s. */
private val LEAVE_DELAY = 5.seconds
/** After a pause another device can still resume the music. Media3 and Android keep a paused player's service just as long. */
internal val PAUSED_HOLD = 10.minutes
private val ANSWER_TIMEOUT = 3.seconds
private val QUEUE_TIMEOUT = 5.seconds
private val TRANSFER_TIMEOUT = 30.seconds
/** The playback service may still be on its way up. */
private val STAGE_WAIT = 3.seconds

internal enum class LinkState { SignedOut, Connecting, Online, NotSetUp }

/**
 * Keeps this device visible to the other devices of the account and lists the ones online.
 * It also carries the signal that the collection on the server has changed, and what every device plays.
 * It carries commands too: from the others to the player here and from here to them.
 * The account has one player: [active] is the device it is on, and when that is another one, this device falls silent.
 * The music can be moved to a device chosen by the user: [transfer].
 * The connection is held while the app is on screen, music plays or has just been paused, changes are being sent
 * or the music is on its way here.
 * Everything here runs on the thread of [scope].
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class DeviceLink(
    private val account: AccountRepository,
    private val api: Supabase,
    private val scope: CoroutineScope,
    private val leaveDelay: Duration = LEAVE_DELAY,
    private val pausedHold: Duration = PAUSED_HOLD,
    private val answerTimeout: Duration = ANSWER_TIMEOUT,
    private val queueTimeout: Duration = QUEUE_TIMEOUT,
    private val transferTimeout: Duration = TRANSFER_TIMEOUT,
    private val log: (String) -> Unit = {},
    private val onOpen: (Boolean) -> Unit = {},
    private val onChanged: () -> Unit = {},
    /** Asks to keep the processor on while nothing plays and the connection is held for a paused player or a transfer. */
    private val keepAwake: (Boolean) -> Unit = {},
    /** The clock for positions of other devices: it does not jump and does not stop in sleep. */
    val clock: () -> Long = SystemClock::elapsedRealtime,
    private val describe: () -> Device,
) {
    var state by mutableStateOf(LinkState.Connecting)
        private set
    /** This device first. Empty while there is no connection. */
    var devices by mutableStateOf(emptyList<Device>())
        private set
    var me by mutableStateOf<Device?>(null)
        private set

    /** What the other devices play, by device ID. Includes the expected results of commands on their way. */
    private var heard = emptyMap<String, HeardState>()

    /** Devices that have not answered the last command. */
    private var silent = emptySet<String>()

    /** ID of the device the music of the account is on. */
    var active by mutableStateOf<String?>(null)
        private set
    /** The same if it is another device. What it plays is shown here instead of the own track. */
    var elsewhere by mutableStateOf<Elsewhere?>(null)
        private set
    private val start = PlaybackStart()
    /** Pauses the player here, if it plays or is going to. Called on the thread of [scope]. */
    var fallSilent: (() -> Unit)? = null

    /** Carries out a command of another device. Called on the thread of [scope]. */
    var perform: ((RemoteAction) -> Unit)? = null
    private val seen = SeenCommands()

    /** The queue of this device for another one. Read on the thread of [scope]. */
    var queue: (() -> PlayQueue?)? = null
    private val stages = MutableStateFlow<TransferStage?>(null)
    /** Takes the music over, or null while there is no player. */
    var stage by stages::value

    /** The move of the music that is going on. */
    var transfer by mutableStateOf<Transfer?>(null)
        private set
    /** Why the last one has failed, until the next one or until the user has seen it. */
    var failure by mutableStateOf<TransferFailure?>(null)
        private set
    /** The list of devices is on screen and shows [failure] itself. */
    var listOpen by mutableStateOf(false)
    private var moving: Job? = null
    /** The player here is on its last steps to the first sound of a transfer. Until then nobody is told that it plays. */
    private var starting = false
    /** The last known state of the device the music is taken from. */
    private var sourceState: HeardState? = null
    private val taking = MutableStateFlow(false)
    /** The active device and the ones online, for a transfer that waits for them. */
    private val places = MutableStateFlow<Pair<String?, Set<String>>>(null to emptySet())
    private class Question(val to: String, val id: String, val answer: CompletableDeferred<PlayQueue>)
    private var question: Question? = null
    /** Asks a device for its queue, or returns false. Null until the channel lets us in. */
    private var askQueue: ((to: String, id: String) -> Boolean)? = null
    /** Sends a command. Null until the channel lets us in. */
    private var command: ((to: String, action: RemoteAction) -> Unit)? = null

    /** What this device plays, or null while there is no player. Read on the thread of [scope]. */
    var playback: (() -> PlayState)? = null
        set(value) {
            field = value
            playbackChanged()
        }
    private val playbackChanges = Channel<Unit>(Channel.CONFLATED)
    /** Starts from the clock, so that numbers keep growing after a restart of the app. */
    private var seq = System.currentTimeMillis()

    private val screen = MutableStateFlow(false)
    private val playing = MutableStateFlow(false)
    private val sending = MutableStateFlow(false)
    /** When a paused player stops holding the connection, by [clock]. */
    private val heldUntil = MutableStateFlow<Long?>(null)
    private val retries = MutableStateFlow(0)
    /** The account whose other devices have not been told about a change yet. */
    private val unannounced = MutableStateFlow<String?>(null)
    /** Sends `changed` to the devices of this account, or returns false. Null until the channel lets us in. */
    private var announce: ((user: String) -> Boolean)? = null

    init {
        val wanted = combine(screen, playing, sending, heldUntil, taking) { visible, music, busy, until, move ->
            Triple(visible || music || busy, until, move)
        }
            .distinctUntilChanged()
            .transformLatest { (needed, until, move) ->
                if (move) {
                    emit(true)
                    keepAwake(true)
                    try { awaitCancellation() } finally { keepAwake(false) }
                }
                if (!needed) {
                    val hold = ((until ?: 0) - clock()).milliseconds
                    if (hold > leaveDelay && state != LinkState.SignedOut && state != LinkState.NotSetUp) {
                        keepAwake(true)
                        try { delay(hold) } finally { keepAwake(false) }
                    } else delay(leaveDelay)
                }
                emit(needed)
            }.distinctUntilChanged()
        scope.launch {
            combine(wanted, account.signIns, retries) { open, _, _ -> open }.collectLatest { open ->
                log(if (open) "Device channel is needed" else "Device channel is not needed")
                clear()
                state = LinkState.Connecting
                if (open) hold()
            }
        }
    }

    fun setScreenVisible(visible: Boolean) { screen.value = visible }
    fun setPlaying(music: Boolean, hasTrack: Boolean = true) {
        if (music || !hasTrack) heldUntil.value = null
        else if (playing.value) heldUntil.value = clock() + pausedHold.inWholeMilliseconds
        playing.value = music
    }
    fun setSending(busy: Boolean) { sending.value = busy }
    fun retry() { retries.value++ }

    /** What this device plays, as the others should see it. */
    private fun own(): PlayState? = playback?.invoke()?.let {
        if (starting && it.status == PlayStatus.Loading) it.copy(status = PlayStatus.Paused) else it
    }

    /** Decides where the music of the account is. */
    private fun review() {
        val own = own()
        start.observe(own, clock())
        val place = activeDevice(contenders(devices, me?.id, own, start.at, heard))
        val other = devices.find { it.id == place && it.id != me?.id }
        active = place
        elsewhere = other?.let { Elsewhere(it, heard.getValue(it.id), it.id in silent) }
        transfer?.let {
            heard[it.source]?.let { state -> sourceState = state }
            val here = it.device == me?.id
            // Something else has been chosen here or on a third device.
            if (!starting && start.at != it.startedAt && it.source != me?.id ||
                !starting && here && place != null && place != it.source && place != me?.id) stopTransfer()
        }
        places.value = place to devices.map { it.id }.toSet()
        // Comes back here through playbackChanged(), so it goes last.
        if (elsewhere?.heard?.state?.status?.running == true && !starting) fallSilent?.invoke()
    }

    /** The user has chosen [device] in the list: the music goes there. The active device calls a transfer to here off. */
    fun moveTo(device: String) {
        scope.launch {
            if (device == active && transfer?.device == me?.id) stopTransfer() else beginTransfer(device)
        }
    }

    fun forgetFailure() { failure = null }
    fun failureTold() { failure = failure?.copy(told = true) }

    private fun beginTransfer(device: String) {
        val source = active ?: return
        if (device == source || device == transfer?.device) return
        val target = devices.find { it.id == device } ?: return
        val owner = devices.find { it.id == source } ?: return
        val previous = moving
        stopTransfer()
        failure = null
        sourceState = heard[source]
        transfer = Transfer(device, source, start.at)
        val here = device == me?.id
        taking.value = here
        moving = scope.launch {
            // It has to let go of the player first.
            previous?.join()
            val failed = if (here) take(owner, target) else send(target)
            log("Transfer ${if (here) "here" else "away"}: ${if (failed == null) "done" else "failed"}")
            endTransfer()
            failure = failed
            playbackChanged()
        }
    }

    private fun stopTransfer() {
        moving?.cancel()
        endTransfer()
    }

    private fun endTransfer() {
        transfer = null
        taking.value = false
    }

    /** Leaves the work to [device] and waits for its first sound. */
    private suspend fun send(device: Device): TransferFailure? {
        command?.invoke(device.id, RemoteAction.Take)
        val moved = withTimeoutOrNull(transferTimeout) {
            places.first { (place, online) -> place == device.id || device.id !in online }.first == device.id
        }
        return if (moved == true) null else TransferFailure(device, here = false)
    }

    /** The music goes on at [owner] until the first sound here. */
    private suspend fun take(owner: Device, self: Device): TransferFailure? {
        val unavailable = TransferFailure(self, here = true)
        val stage = withTimeoutOrNull(STAGE_WAIT) { stages.filterNotNull().first() } ?: return unavailable
        return try {
            withTimeout(transferTimeout) {
                var failed: TransferFailure? = null
                while (true) {
                    val queue = queueOf(owner.id)
                    if (queue == null) {
                        failed = TransferFailure(owner, here = false)
                        break
                    }
                    val result = takeQueue(stage, queue) ?: continue
                    if (result == TakeResult.Failed) failed = unavailable
                    break
                }
                failed
            }
        } catch (_: TimeoutCancellationException) {
            unavailable
        } finally {
            stage.release()
        }
    }

    /** Null if [queue] is out of date: its owner plays something else. */
    private suspend fun takeQueue(stage: TransferStage, queue: PlayQueue): TakeResult? {
        while (true) {
            val place = queue.place(sourceState, clock()) ?: return null
            if (!stage.prepare(queue.tracks[place.index], place.positionMs)) return TakeResult.Failed
            // It may have moved on meanwhile.
            val now = queue.place(sourceState, clock()) ?: return null
            if (now.index != place.index) continue
            starting = true
            try {
                return stage.start(queue, now.index) {
                    (queue.place(sourceState, clock())?.takeIf { it.index == now.index } ?: now).positionMs
                }
            } finally {
                starting = false
            }
        }
    }

    private suspend fun queueOf(device: String): PlayQueue? {
        val asked = Question(device, UUID.randomUUID().toString(), CompletableDeferred())
        question = asked
        try {
            if (askQueue?.invoke(device, asked.id) != true) return null
            return withTimeoutOrNull(queueTimeout) { asked.answer.await() }
        } finally {
            question = null
        }
    }

    /** Sends a command to another device and shows its result at once. */
    fun control(device: String, action: RemoteAction) {
        scope.launch { command?.invoke(device, action) }
    }

    private fun clear() {
        val broken = transfer?.takeUnless { starting }
        if (broken != null) {
            val lost = devices.find { it.id == if (broken.device == me?.id) broken.source else broken.device }
            stopTransfer()
            failure = lost?.let { TransferFailure(it, here = false) }
        }
        devices = emptyList()
        heard = emptyMap()
        silent = emptySet()
        review()
    }

    /** Something about the playback of this device may have changed. */
    fun playbackChanged() {
        scope.launch { review() }
        playbackChanges.trySend(Unit)
    }

    /** Tells the other devices of [user] to fetch, now or as soon as the channel is open. Callable from any thread. */
    fun announceChange(user: String) {
        scope.launch {
            unannounced.value = user
            deliver()
        }
    }

    suspend fun awaitAnnounced() { unannounced.first { it == null } }

    private fun deliver() {
        val user = unannounced.value ?: return
        if (announce?.invoke(user) == true) unannounced.value = null
    }

    private suspend fun hold() {
        val self = me ?: withContext(Dispatchers.IO) { describe() }.also { me = it }
        var failures = 0
        var rejections = 0
        while (true) {
            var user: String? = null
            val end = try {
                val session = withContext(Dispatchers.IO) { account.restore() } ?: throw SessionExpired()
                user = session.userId
                talk(session, self, onJoined = { failures = 0 }, onAlive = { rejections = 0 })
            } catch (e: CancellationException) {
                throw e
            } catch (_: SessionExpired) {
                state = LinkState.SignedOut
                return
            } catch (e: Exception) {
                LinkEnd.Lost(e.javaClass.simpleName)
            }
            log("Device channel ended: $end")
            clear()
            state = if (end is LinkEnd.Denied) LinkState.NotSetUp else LinkState.Connecting
            delay(when (end) {
                is LinkEnd.Lost -> BACKOFF[failures++.coerceAtMost(BACKOFF.lastIndex)]
                is LinkEnd.Denied -> DENIED_RETRY
                is LinkEnd.BadToken -> {
                    user?.let { withContext(Dispatchers.IO) { account.invalidate(it) } }
                    if (rejections++ == 0) BACKOFF.first() else TOKEN_RETRY
                }
            })
        }
    }

    /** One connection, from opening the socket until it is over. */
    private suspend fun talk(session: Session, self: Device, onJoined: () -> Unit, onAlive: () -> Unit): LinkEnd =
        coroutineScope {
            val topic = deviceTopic(session.userId)
            val inbox = Channel<Incoming>(Channel.UNLIMITED)
            val socket = api.realtime(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    inbox.trySend(parseIncoming(text, topic))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = lost("closed with $code")

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                    lost(response?.let { "HTTP ${it.code}" } ?: t.javaClass.simpleName)

                private fun lost(why: String) { inbox.trySend(Incoming.Ended(LinkEnd.Lost(why))) }
            })
            var lastRef = JOIN_REF.toInt()
            var joined = false
            var beat: String? = null
            var token = session.access
            socket.send(joinFrame(topic, token, self.id))

            launch {
                delay(JOIN_TIMEOUT)
                if (!joined) inbox.trySend(Incoming.Ended(LinkEnd.Lost("no answer to join")))
            }
            launch {
                while (true) {
                    delay(HEARTBEAT)
                    if (beat != null) {
                        inbox.trySend(Incoming.Ended(LinkEnd.Lost("no answer to heartbeat")))
                        break
                    }
                    beat = "${++lastRef}".also { socket.send(heartbeatFrame(it)) }
                }
            }
            launch {
                // restore() renews a token in its last 30 s, so asking more often than that never lets it expire here.
                while (true) {
                    delay(HEARTBEAT)
                    val fresh = quietly { account.restore() } ?: continue
                    if (joined && fresh.userId == session.userId && fresh.access != token) {
                        token = fresh.access
                        socket.send(channelFrame(topic, "access_token", buildJsonObject { put("access_token", token) },
                            "${++lastRef}"))
                    }
                }
            }

            val presence = Presence()
            val states = HeardStates()
            val sender = StateSender()
            fun publish() {
                heard = states.shown
                silent = states.silent
                review()
            }
            fun broadcast(payload: JsonObject) = socket.send(channelFrame(topic, "broadcast", payload, "${++lastRef}"))

            /** Tells what plays here if it is time to, and returns when to look again. */
            fun tellState(): Long? {
                val now = clock()
                val own = own()
                start.observe(own, now)
                val state = (own ?: PlayState(PlayStatus.Stopped)).copy(activeMs = start.at?.let { (now - it).coerceAtLeast(0) })
                val others = presence.devices.any { it.id != self.id }
                if (sender.wait(state, others, now) == 0L) {
                    // A refused frame means that the socket is closing, which is about to end this connection.
                    if (!broadcast(statePayload(self.id, seq++, state))) return null
                    sender.sent(state, now)
                }
                return sender.wait(state, others, now)
            }

            fun showPresence(update: Presence.() -> Unit) {
                val before = presence.devices
                presence.update()
                devices = presence.devices.thisFirst(self.id)
                states.forget(before.map { it.id }.toSet() - presence.devices.map { it.id }.toSet())
                publish()
                playbackChanged()
            }

            fun sendCommand(to: String, action: RemoteAction) {
                if (action == RemoteAction.Take) {
                    // Works without a track there. Its answer is the first sound, and send() waits for that.
                    broadcast(commandPayload(self.id, to, UUID.randomUUID().toString(), action))
                    return
                }
                if (!states.expect(to, action, clock())) return
                val id = UUID.randomUUID().toString()
                if (broadcast(commandPayload(self.id, to, id, action))) {
                    states.sent(to, id)
                    launch {
                        delay(answerTimeout)
                        states.expire(to, id)
                        publish()
                    }
                }
                publish()
            }

            val volumes = mutableMapOf<String, VolumeSender>()
            fun sendVolume(to: String, action: RemoteAction.Volume) {
                if (!states.expect(to, action, clock())) return
                publish()
                val volume = volumes.getOrPut(to, ::VolumeSender)
                val scheduled = volume.wait(clock()) != null
                volume.offer(action.volume)
                if (!scheduled) launch {
                    delay(volume.wait(clock()) ?: 0)
                    volume.take(clock())?.let { sendCommand(to, RemoteAction.Volume(it)) }
                }
            }

            var end: LinkEnd? = null
            try {
                while (end == null) when (val message = inbox.receive()) {
                    Incoming.Joined -> {
                        joined = true
                        onJoined()
                        socket.send(channelFrame(topic, "presence", trackPayload(self), "${++lastRef}"))
                        state = LinkState.Online
                        launch { quietly { api.registerDevice(session, self) } }
                        broadcast(askPayload(self.id))
                        launch {
                            while (true) {
                                val wait = tellState()
                                if (wait == null) playbackChanges.receive()
                                else withTimeoutOrNull(wait) { playbackChanges.receive() }
                            }
                        }
                        announce = { user -> user == session.userId && broadcast(changedPayload(self.id)) }
                        command = { to, action ->
                            if (action is RemoteAction.Volume) sendVolume(to, action) else sendCommand(to, action)
                        }
                        askQueue = { to, id -> broadcast(queueAskPayload(self.id, to, id)) }
                        deliver()
                        onOpen(true)
                    }
                    is Incoming.State -> showPresence { replace(message.payload) }
                    is Incoming.Diff -> showPresence { apply(message.payload) }
                    is Incoming.Playing -> if (message.from != self.id) {
                        states.accept(message.from, message.seq, message.state, clock())
                        publish()
                    }
                    is Incoming.Ask -> if (message.from != self.id) {
                        sender.ask()
                        playbackChanged()
                    }
                    is Incoming.Command -> if (message.to == self.id && message.from != self.id && seen.add(message.id)) {
                        if (message.action == RemoteAction.Take) beginTransfer(self.id) else perform?.invoke(message.action)
                        sender.confirm()
                        playbackChanged()
                    }
                    is Incoming.QueueAsk -> if (message.to == self.id && message.from != self.id) {
                        queue?.invoke()?.let { broadcast(queuePayload(self.id, message.from, message.id, it)) }
                    }
                    is Incoming.Queue -> question?.let {
                        if (message.to == self.id && message.from == it.to && message.id == it.id) it.answer.complete(message.queue)
                    }
                    is Incoming.Beat -> if (message.ref == beat) {
                        beat = null
                        onAlive()
                    }
                    is Incoming.Changed -> if (message.from != self.id) onChanged()
                    is Incoming.Ended -> end = message.end
                    Incoming.Other -> {}
                }
            } finally {
                announce = null
                command = null
                askQueue = null
                if (joined) onOpen(false)
                // A polite close removes this device from the other lists at once.
                if (end is LinkEnd.Lost) socket.cancel() else socket.close(1000, null)
                coroutineContext.cancelChildren()
            }
            checkNotNull(end)
        }

    private suspend fun <T> quietly(block: () -> T): T? = try {
        withContext(Dispatchers.IO) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Device request failed: ${(e as? HttpFailure)?.let { "${it.status} ${it.code}" } ?: e.javaClass.simpleName}")
        null
    }
}

internal fun describeThisDevice(context: Context) = Device(
    id = installId(File(context.noBackupFilesDir, "device_id")),
    name = Build.MODEL.orEmpty().trim().take(DEVICE_NAME_MAX).ifEmpty { "Android" },
    platform = "android",
    app = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty(),
)

/** Stays the same until the app is removed. */
internal fun installId(file: File): String {
    val saved = runCatching { file.readText() }.getOrNull()
    if (saved != null && saved.matches(Regex("[0-9a-f-]{36}"))) return saved
    return UUID.randomUUID().toString().also(file::writeText)
}
