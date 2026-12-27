package app.zerodb.player

import androidx.media3.common.C
import androidx.media3.exoplayer.source.ShuffleOrder
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

private const val TOPIC = "realtime:devices:u"

class TransferTest {
    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/devices/$name.json")).readText()
    private fun message(name: String) =
        Json.parseToJsonElement(fixture(name)).jsonObject["payload"]!!.jsonObject["payload"]!!.jsonObject

    private val song = PlayingTrack("Песня", "Группа", "0b7f", "ytdlp:youtube", "dQw4w9WgXcQ", "USRC17607839", "Альбом", 215_000)
    private val queue = PlayQueue(listOf(PlayingTrack("Первая", "Группа"), song), 1, 61_500, QueueRepeat.All)

    @Test fun queueAndItsQuestionAreReadAndWritten() {
        assertEquals(Incoming.QueueAsk("pc", "phone", "q-1"), parseIncoming(fixture("queue-ask"), TOPIC))
        assertEquals(message("queue-ask"), queueAskPayload("pc", "phone", "q-1")["payload"])
        assertEquals("queue_ask", queueAskPayload("pc", "phone", "q-1")["event"]!!.jsonPrimitive.content)
        assertEquals(Incoming.Queue("pc", "phone", "q-1", queue), parseIncoming(fixture("queue"), TOPIC))
        assertEquals(message("queue"), queuePayload("pc", "phone", "q-1", queue)["payload"])
        assertEquals("queue", queuePayload("pc", "phone", "q-1", queue)["event"]!!.jsonPrimitive.content)
    }

    @Test fun takeIsACommandWithoutOtherFields() {
        val sent = commandPayload("pc", "phone", "c", RemoteAction.Take)["payload"]!!
        assertEquals(Json.parseToJsonElement("""{"v":1,"from":"pc","to":"phone","id":"c","name":"take"}"""), sent)
        assertEquals(Incoming.Command("pc", "phone", "c", RemoteAction.Take), parseIncoming(
            """{"topic":"$TOPIC","event":"broadcast","payload":{"event":"command","payload":$sent}}""", TOPIC))
    }

    @Test fun brokenPartsOfAQueueAreLeftOut() {
        fun parse(vararg changes: Pair<String, String>) = parseIncoming(
            """{"topic":"$TOPIC","event":"broadcast","payload":{"event":"queue","payload":${
                JsonObject(message("queue") + changes.map { (key, value) -> key to Json.parseToJsonElement(value) })}}}""", TOPIC)
        fun read(vararg changes: Pair<String, String>) = (parse(*changes) as Incoming.Queue).queue
        val short = read("tracks" to """[{"title":""},7,{"title":"A"},{"title":"B","artist":"C"}]""", "index" to "3")
        assertEquals(listOf("A", "B") to 1, short.tracks.map { it.title } to short.index)
        assertEquals(QueueRepeat.One, read("repeat" to "\"one\"").repeat)
        for (unknown in listOf("\"twice\"", "null", "7")) assertEquals(QueueRepeat.Off, read("repeat" to unknown).repeat)
        assertEquals(0L, read("position_ms" to "-5").positionMs)
        for (bad in listOf("index" to "2", "index" to "-1", "index" to "null", "tracks" to "{}", "tracks" to "[]", "to" to "7",
            "id" to "null", "v" to "2", "position_ms" to "\"1\"", "tracks" to """[{"title":"A"},{"title":" "}]"""))
            assertEquals("$bad", Incoming.Other, parse(bad))
    }

    @Test fun theWaveKeepsItsPlacesOnTheOtherDevice() {
        fun track(title: String) = PlayingTrack(title, "И")
        val queue = PlayQueue(listOf(track("а"), track("б"), track("в")), 1, 5_000, wave = setOf(1, 2))
        fun read(change: (JsonObject) -> JsonObject = { it }): PlayQueue {
            val payload = change(queuePayload("pc", "phone", "q", queue).getValue("payload").jsonObject)
            val message = buildJsonObject {
                put("topic", "realtime:user:u"); put("event", "broadcast")
                putJsonObject("payload") { put("event", "queue"); put("type", "broadcast"); put("payload", payload) }
            }
            return (parseIncoming(message.toString(), "realtime:user:u") as Incoming.Queue).queue
        }
        assertEquals(queue, read())
        assertEquals("an earlier version", emptySet<Int>(), read { JsonObject(it - "wave") }.wave)
        val broken = read { data ->
            val rows = data.getValue("tracks").jsonArray
            JsonObject(data + ("tracks" to JsonArray(listOf(JsonNull, rows[1], rows[2]))) + ("wave" to JsonArray(listOf(0, 2, 9).map(::JsonPrimitive))))
        }
        assertEquals("places move with the tracks", setOf(1), broken.wave)
        assertEquals(0, broken.index)
    }

    @Test fun onlyTheNeighboursOfTheTrackAreSent() {
        fun window(current: Int, size: Int) = queueWindow(current, { it - 1 }, { if (it + 1 < size) it + 1 else C.INDEX_UNSET })
        assertEquals((80..280).toList() to 20, window(100, 1_000))
        assertEquals((0..4).toList() to 3, window(3, 5))
        assertEquals(listOf(0) to 0, window(0, 1))
    }

    @Test fun shuffledQueueGoesInTheOrderOfPlayback() {
        val order = ShuffleOrder.DefaultShuffleOrder(intArrayOf(3, 0, 4, 1, 2), 1)
        assertEquals(listOf(3, 0, 4, 1, 2) to 2, queueWindow(4, order::getPreviousIndex, order::getNextIndex))
    }

    private fun heard(track: PlayingTrack, position: Long, status: PlayStatus = PlayStatus.Playing) =
        HeardState(PlayState(status, position, track = track), 1_000)

    @Test fun placeIsWhereTheOwnerIsNow() {
        assertEquals("nothing is known", QueuePlace(1, 61_500), queue.place(null, 9_000))
        assertEquals(QueuePlace(1, 72_000), queue.place(heard(song, 70_000), 3_000))
        assertEquals(QueuePlace(1, 70_000), queue.place(heard(song, 70_000, PlayStatus.Paused), 3_000))
        assertEquals("it went back", QueuePlace(0, 2_000), queue.place(heard(PlayingTrack("первая", "группа", "x"), 0), 3_000))
        assertNull(queue.place(heard(PlayingTrack("Другая", "Группа"), 0), 3_000))
        assertNull("another recording", queue.place(heard(song.copy(uid = "9"), 0), 3_000))
        assertEquals("the end of the queue there", QueuePlace(1, 0), queue.place(heard(song, 215_000, PlayStatus.Paused), 3_000))
        val twice = PlayQueue(listOf(song, queue.tracks[0], song), 1, 0)
        assertEquals("the one ahead", 2, twice.place(heard(song, 0), 1_000)!!.index)
    }

    @Test fun trackIsFoundHereFromTheSurestSignToTheName() {
        fun file(id: Int, title: String, duration: Long = 0) =
            Track("content://media/external/audio/media/$id", title, "Группа", "", 0, 0, 0, duration)
        val files = TrackIndex(listOf(file(1, "Моё имя"), file(2, "Песня", 100_000), file(3, "Песня", 214_000)))
        val rows = CollectionSnapshot(listOf(SyncRow("u", "recording", "0b7f",
            """{"title":"Моё имя","artist":"Группа","provider":"deezer","external_id":"42","isrc":"USRC17607839"}""", 1)))
        val empty = CollectionSnapshot(emptyList())
        fun PlayingTrack.uri(collection: CollectionSnapshot = rows, index: TrackIndex? = files) = here(collection, index) { false }.uri
        val first = files.match("моё  имя", "группа", 0)!!.uri
        assertEquals("uid", first, PlayingTrack("Песня", "Группа", uid = "0b7f").uri())
        assertEquals("source", first, PlayingTrack("Песня", "Группа", provider = "deezer", externalId = "42").uri())
        assertEquals("ISRC", first, PlayingTrack("Песня", "Группа", isrc = "USRC17607839").uri())
        assertEquals("name and length", "content://media/external/audio/media/3", song.uri(empty))

        val network = song.here(empty, null) { false }
        assertEquals(listOf("ytdlp:youtube", "dQw4w9WgXcQ", "Песня", "Группа"),
            listOf(network.provider, network.externalId, network.title, network.artist))
        assertEquals("215000", network.uri.onlineInfo()?.queryParameter("ms"))
        val replaced = song.here(empty, null) { it == "ytdlp:youtube" }
        assertEquals("a search by name", listOf("", "", "Песня"), listOf(replaced.provider, replaced.externalId, replaced.title))
    }
}
