package app.zerodb.player

import kotlinx.serialization.json.*

// Messages of the account device channel. The format is shared with the desktop.

private const val FORMAT = 1
internal const val DEVICE_NAME_MAX = 64
internal const val JOIN_REF = "1"

/** A device of the account. [platform] is `windows` or `android`; anything else is shown as a generic device. */
internal data class Device(val id: String, val name: String, val platform: String, val app: String)

/** Why a connection is over. */
internal sealed interface LinkEnd {
    val why: String

    data class Lost(override val why: String) : LinkEnd
    /** The server does not let the account into its channel: SQL 0004 has not been applied. */
    data class Denied(override val why: String) : LinkEnd
    data class BadToken(override val why: String) : LinkEnd
}

internal sealed interface Incoming {
    data object Joined : Incoming
    data class State(val payload: JsonObject) : Incoming
    data class Diff(val payload: JsonObject) : Incoming
    data class Beat(val ref: String) : Incoming
    /** The device [from] has changed the collection on the server. */
    data class Changed(val from: String) : Incoming
    /** What the device [from] plays. */
    data class Playing(val from: String, val seq: Long, val state: PlayState) : Incoming
    /** The device [from] wants to know what the others play. */
    data class Ask(val from: String) : Incoming
    /** The device [from] asks the device [to] to do something. A repeat comes with the same [id]. */
    data class Command(val from: String, val to: String, val id: String, val action: RemoteAction) : Incoming
    /** The device [from] wants the queue of the device [to]. */
    data class QueueAsk(val from: String, val to: String, val id: String) : Incoming
    /** The answer, with the [id] of the question. */
    data class Queue(val from: String, val to: String, val id: String, val queue: PlayQueue) : Incoming
    data class Ended(val end: LinkEnd) : Incoming
    data object Other : Incoming
}

internal fun deviceTopic(userId: String) = "realtime:devices:$userId"

internal fun joinFrame(topic: String, token: String, key: String) = channelFrame(topic, "phx_join", buildJsonObject {
    putJsonObject("config") {
        putJsonObject("broadcast") {
            put("ack", false)
            put("self", false)
        }
        putJsonObject("presence") {
            put("enabled", true)
            put("key", key)
        }
        putJsonArray("postgres_changes") {}
        put("private", true)
    }
    put("access_token", token)
}, JOIN_REF)

internal fun channelFrame(topic: String, event: String, payload: JsonObject, ref: String) = buildJsonObject {
    put("topic", topic)
    put("event", event)
    put("payload", payload)
    put("ref", ref)
    put("join_ref", JOIN_REF)
}.toString()

internal fun heartbeatFrame(ref: String) = buildJsonObject {
    put("topic", "phoenix")
    put("event", "heartbeat")
    putJsonObject("payload") {}
    put("ref", ref)
}.toString()

internal fun trackPayload(me: Device) = buildJsonObject {
    put("type", "presence")
    put("event", "track")
    putJsonObject("payload") {
        put("v", FORMAT)
        put("name", me.name)
        put("platform", me.platform)
        put("app", me.app)
    }
}

private fun broadcastPayload(event: String, from: String, fields: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("type", "broadcast")
    put("event", event)
    putJsonObject("payload") {
        put("v", FORMAT)
        put("from", from)
        fields()
    }
}

internal fun changedPayload(from: String) = broadcastPayload("changed", from)

internal fun askPayload(from: String) = broadcastPayload("ask", from)

internal fun statePayload(from: String, seq: Long, state: PlayState) = broadcastPayload("state", from) {
    put("seq", seq)
    put("status", state.status.wire)
    put("position_ms", state.positionMs)
    put("speed", state.speed)
    put("volume", state.volume)
    state.activeMs?.let { put("active_ms", it) }
    state.track?.let { put("track", it.json()) }
}

internal fun PlayingTrack.json() = buildJsonObject {
    fun known(key: String, value: String) { if (value.isNotBlank()) put(key, value) }
    known("uid", uid)
    known("provider", provider)
    known("external_id", externalId)
    known("isrc", isrc)
    put("title", title)
    put("artist", artist)
    known("album", album)
    if (durationMs > 0) put("duration_ms", durationMs)
    known("cover_url", coverUrl)
}

internal fun queueAskPayload(from: String, to: String, id: String) = broadcastPayload("queue_ask", from) {
    put("to", to)
    put("id", id)
}

internal fun queuePayload(from: String, to: String, id: String, queue: PlayQueue) = broadcastPayload("queue", from) {
    put("to", to)
    put("id", id)
    put("index", queue.index)
    put("position_ms", queue.positionMs)
    put("repeat", queue.repeat.wire)
    if (queue.wave.isNotEmpty()) put("wave", JsonArray(queue.wave.sorted().map(::JsonPrimitive)))
    put("tracks", JsonArray(queue.tracks.map { it.json() }))
}

internal fun commandPayload(from: String, to: String, id: String, action: RemoteAction) = broadcastPayload("command", from) {
    put("to", to)
    put("id", id)
    put("name", action.wire)
    when (action) {
        is RemoteAction.Seek -> put("position_ms", action.positionMs)
        is RemoteAction.Volume -> put("volume", action.volume)
        else -> {}
    }
}

/** Unknown messages and formats newer than ours are skipped. */
private fun parseBroadcast(message: JsonObject): Incoming {
    val data = message.child("payload")
    val version = (data["v"] as? JsonPrimitive)?.intOrNull ?: return Incoming.Other
    if (version > FORMAT) return Incoming.Other
    val from = data.string("from")
    return when (message.string("event")) {
        "changed" -> Incoming.Changed(from)
        "ask" -> if (from.isEmpty()) Incoming.Other else Incoming.Ask(from)
        "state" -> {
            val seq = data.number("seq")?.longOrNull
            val state = parsePlayState(data)
            if (from.isEmpty() || seq == null || state == null) Incoming.Other else Incoming.Playing(from, seq, state)
        }
        "command" -> {
            val to = data.string("to")
            val id = data.string("id")
            val action = parseAction(data)
            if (from.isEmpty() || to.isEmpty() || id.isEmpty() || action == null) Incoming.Other
            else Incoming.Command(from, to, id, action)
        }
        "queue_ask", "queue" -> {
            val to = data.string("to")
            val id = data.string("id")
            if (from.isEmpty() || to.isEmpty() || id.isEmpty()) Incoming.Other
            else if (message.string("event") == "queue_ask") Incoming.QueueAsk(from, to, id)
            else parseQueue(data)?.let { Incoming.Queue(from, to, id, it) } ?: Incoming.Other
        }
        else -> Incoming.Other
    }
}

/** Null if the current track is broken. The others that are broken are left out. */
private fun parseQueue(data: JsonObject): PlayQueue? {
    val index = data.number("index")?.intOrNull ?: return null
    val position = data.number("position_ms")?.longOrNull ?: return null
    val rows = (data["tracks"] as? JsonArray)?.map { (it as? JsonObject)?.playingTrack()?.takeIf { track -> track.title.isNotBlank() } }
    if (rows?.getOrNull(index) == null) return null
    val repeat = QueueRepeat.entries.find { it.wire == data.string("repeat") } ?: QueueRepeat.Off
    fun place(row: Int) = rows.take(row).count { it != null }
    val wave = (data["wave"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.intOrNull }
        .filter { rows.getOrNull(it) != null }.mapTo(HashSet(), ::place)
    return PlayQueue(rows.filterNotNull(), place(index), position.coerceAtLeast(0), repeat, wave)
}

internal fun JsonObject.playingTrack() = PlayingTrack(
    title = string("title"), artist = string("artist"), uid = string("uid"), provider = string("provider"),
    externalId = string("external_id"), isrc = string("isrc"), album = string("album"),
    durationMs = number("duration_ms")?.longOrNull?.coerceAtLeast(0) ?: 0, coverUrl = string("cover_url"))

/** Null if the command is unknown or lacks its value. The end of the track is known only to the player. */
private fun parseAction(data: JsonObject): RemoteAction? = when (data.string("name")) {
    "play" -> RemoteAction.Play
    "pause" -> RemoteAction.Pause
    "next" -> RemoteAction.Next
    "previous" -> RemoteAction.Previous
    "take" -> RemoteAction.Take
    "seek" -> data.number("position_ms")?.longOrNull?.let { RemoteAction.Seek(it.coerceAtLeast(0)) }
    "volume" -> data.number("volume")?.floatOrNull?.takeIf(Float::isFinite)?.let { RemoteAction.Volume(it.coerceIn(0f, 1f)) }
    else -> null
}

/** Null if the message is broken: without a track, a known status or a sensible position. */
private fun parsePlayState(data: JsonObject): PlayState? {
    val status = PlayStatus.entries.find { it.wire == data.string("status") } ?: return null
    val speed = data.number("speed").let { if (it == null) 1f else it.floatOrNull ?: return null }
    val volume = data.number("volume").let { if (it == null) 1f else it.floatOrNull ?: return null }
    if (!speed.isFinite() || speed <= 0 || !volume.isFinite()) return null
    val active = data.number("active_ms")?.longOrNull?.coerceAtLeast(0)
    if (status == PlayStatus.Stopped) {
        return PlayState(status, speed = speed, volume = volume.coerceIn(0f, 1f), activeMs = active)
    }
    val position = data.number("position_ms")?.longOrNull?.takeIf { it >= 0 } ?: return null
    val track = data["track"] as? JsonObject ?: return null
    if (listOf("title", "artist").any { (track[it] as? JsonPrimitive)?.isString != true }) return null
    return PlayState(status, position, speed, volume.coerceIn(0f, 1f), track.playingTrack(), active)
}

/** Null if the field is absent. A field of another type stays and does not read as a number. */
private fun JsonObject.number(key: String) = get(key)?.takeIf { it != JsonNull }?.let {
    if (it is JsonPrimitive && !it.isString) it else JsonPrimitive("")
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
private fun JsonObject.child(key: String) = get(key) as? JsonObject ?: JsonObject(emptyMap())

internal fun parseIncoming(text: String, topic: String): Incoming {
    val frame = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return Incoming.Other
    val payload = frame.child("payload")
    val event = frame.string("event")
    val ref = frame.string("ref")
    val status = payload.string("status")
    if (frame.string("topic") == "phoenix") {
        return if (event == "phx_reply") Incoming.Beat(ref) else Incoming.Other
    }
    if (frame.string("topic") != topic) return Incoming.Other
    return when (event) {
        "phx_reply" -> when {
            ref != JOIN_REF -> Incoming.Other
            status == "ok" -> Incoming.Joined
            else -> Incoming.Ended(refusal(payload.child("response").string("reason").ifEmpty { "join refused" }))
        }
        "presence_state" -> Incoming.State(payload)
        "presence_diff" -> Incoming.Diff(payload)
        "broadcast" -> parseBroadcast(payload)
        "system" -> if (status == "error") Incoming.Ended(refusal(payload.string("message").ifEmpty { "channel error" }))
            else Incoming.Other
        "phx_close", "phx_error" -> Incoming.Ended(LinkEnd.Lost("channel closed by the server"))
        else -> Incoming.Other
    }
}

internal fun refusal(reason: String): LinkEnd {
    fun mentions(vararg words: String) = words.any { reason.contains(it, ignoreCase = true) }
    return when {
        mentions("token", "jwt", "expired") -> LinkEnd.BadToken(reason)
        mentions("unauthorized", "permission") -> LinkEnd.Denied(reason)
        else -> LinkEnd.Lost(reason)
    }
}

/** Who is online. One key may hold several connections: a device can return before the server notices it was gone. */
internal class Presence {
    private val byKey = sortedMapOf<String, LinkedHashMap<String, Device>>()

    val devices: List<Device> get() = byKey.values.map { it.values.last() }

    fun replace(state: JsonObject) {
        byKey.clear()
        join(state)
    }

    fun apply(diff: JsonObject) {
        // Joins go first: an update arrives as a new connection together with the old one leaving.
        join(diff.child("joins"))
        diff.child("leaves").forEach { (key, entry) ->
            val known = byKey[key] ?: return@forEach
            metas(entry).forEach { known.remove(it.string("phx_ref")) }
            if (known.isEmpty()) byKey.remove(key)
        }
    }

    private fun join(joins: JsonObject) = joins.forEach { (key, entry) ->
        metas(entry).forEach { meta ->
            val known = byKey.getOrPut(key) { linkedMapOf() }
            val ref = meta.string("phx_ref")
            known.remove(ref)
            known[ref] = Device(key, meta.label("name"), meta.label("platform"), meta.label("app"))
        }
    }

    private fun metas(entry: JsonElement) =
        ((entry as? JsonObject)?.get("metas") as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()

    private fun JsonObject.label(key: String) = string(key).trim().take(DEVICE_NAME_MAX)
}

/** This device first, the others by name. */
internal fun List<Device>.thisFirst(id: String) =
    sortedWith(compareBy<Device> { it.id != id }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
