package app.zerodb.player

import androidx.media3.common.Player
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

private const val TOPIC = "realtime:devices:u"

class DevicePlaybackTest {
    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/devices/$name.json")).readText()
    private fun heard(name: String) = parseIncoming(fixture(name), TOPIC) as Incoming.Playing
    private fun message(name: String) =
        Json.parseToJsonElement(fixture(name)).jsonObject["payload"]!!.jsonObject["payload"]!!.jsonObject

    private val song = PlayingTrack("Песня", "Группа", "0b7f", "ytdlp:youtube", "dQw4w9WgXcQ", "USRC17607839", "Альбом",
        215_000, "https://example.com/cover.jpg")
    private val playing = PlayState(PlayStatus.Playing, 61_500, 1f, .8f, song)

    @Test fun stateIsRead() {
        assertEquals(Incoming.Playing("pc", 1_766_500_000_017, playing.copy(activeMs = 61_600)), heard("state"))
        assertEquals(PlayState(PlayStatus.Paused, track = PlayingTrack("Песня", "Группа")), heard("state-minimal").state)
        assertEquals(PlayState(PlayStatus.Stopped, volume = 0f), heard("state-stopped").state)
        assertEquals(Incoming.Ask("pc"), parseIncoming(fixture("ask"), TOPIC))
    }

    @Test fun stateAndAskAreWrittenAsTheyAreRead() {
        assertEquals(message("state"), statePayload("pc", 1_766_500_000_017, playing.copy(activeMs = 61_600))["payload"])
        assertEquals("state", statePayload("pc", 1, playing)["event"]!!.jsonPrimitive.content)
        assertFalse("nothing played yet", "active_ms" in statePayload("pc", 1, playing)["payload"]!!.jsonObject)
        assertEquals(message("ask"), askPayload("pc")["payload"])
        assertEquals("ask", askPayload("pc")["event"]!!.jsonPrimitive.content)
        val short = statePayload("pc", 1, PlayState(PlayStatus.Paused, track = PlayingTrack("A", "")))["payload"]!!.jsonObject
        assertEquals(setOf("title", "artist"), short["track"]!!.jsonObject.keys)
        assertFalse("track" in statePayload("pc", 1, PlayState(PlayStatus.Stopped))["payload"]!!.jsonObject)
    }

    @Test fun brokenAndNewerStatesAreSkipped() {
        val good = message("state")
        fun parse(data: JsonObject) = parseIncoming("""{"topic":"$TOPIC","event":"broadcast","payload":
            {"type":"broadcast","event":"state","payload":$data}}""", TOPIC)
        assertTrue(parse(good) is Incoming.Playing)
        for ((key, value) in listOf("v" to "2", "from" to "7", "seq" to "\"1\"", "seq" to "null", "status" to "\"rewinding\"",
            "position_ms" to "-1", "position_ms" to "\"1\"", "speed" to "0", "speed" to "\"fast\"", "volume" to "[]",
            "track" to "null", "track" to "[]", "track" to """{"title":"A"}""", "track" to """{"title":1,"artist":"B"}""")) {
            assertEquals("$key = $value", Incoming.Other, parse(JsonObject(good + (key to Json.parseToJsonElement(value)))))
        }
        for (key in listOf("v", "from", "seq", "status", "position_ms", "track")) {
            assertEquals("no $key", Incoming.Other, parse(JsonObject(good - key)))
        }
    }

    @Test fun olderNumbersAreDroppedUntilTheDeviceLeaves() {
        val states = HeardStates()
        val paused = playing.copy(status = PlayStatus.Paused)
        states.accept("pc", 10, playing, 0)
        states.accept("pc", 10, paused, 1)
        states.accept("pc", 9, paused, 2)
        states.accept("tablet", 1, paused, 3)
        assertEquals(mapOf("pc" to HeardState(playing, 0), "tablet" to HeardState(paused, 3)), states.byDevice)
        states.accept("pc", 11, paused, 4)
        assertEquals(HeardState(paused, 4), states.byDevice["pc"])
        states.forget(setOf("pc"))
        assertEquals(setOf("tablet"), states.byDevice.keys)
        states.accept("pc", 1, playing, 5)
        assertEquals(HeardState(playing, 5), states.byDevice["pc"])
    }

    @Test fun positionFollowsSpeedAndStopsAtPauseAndTheEnd() {
        fun at(state: PlayState) = HeardState(state, 1_000).positionAt(11_000)
        assertEquals(71_500, at(playing))
        assertEquals(76_500, at(playing.copy(speed = 1.5f)))
        assertEquals(61_500, at(playing.copy(status = PlayStatus.Paused)))
        assertEquals(61_500, at(playing.copy(status = PlayStatus.Loading)))
        assertEquals(215_000, at(playing.copy(positionMs = 214_000)))
        assertEquals(224_000, at(playing.copy(positionMs = 214_000, track = song.copy(durationMs = 0))))
    }

    @Test fun changesAreSentAtOnceButNotTooOften() {
        val sender = StateSender()
        assertEquals("the first one", 0L, sender.wait(playing, true, 1_000))
        sender.sent(playing, 1_000)
        assertEquals("only the refresh is left", 25_000L, sender.wait(playing, true, 1_000))
        fun now(ms: Long) = playing.copy(positionMs = 61_500 + ms)
        assertEquals("plays on as expected", 24_000L, sender.wait(now(1_400), true, 2_000))
        for (change in listOf(now(100).copy(status = PlayStatus.Paused), now(100).copy(speed = 2f), now(100).copy(volume = 0f),
            now(100).copy(track = song.copy(title = "B")), now(1_200), now(-900), PlayState(PlayStatus.Stopped))) {
            assertEquals("$change", 200L, sender.wait(change, true, 1_100))
            assertEquals("$change", 0L, sender.wait(change, true, 1_600))
        }
        assertEquals("refresh", 0L, sender.wait(now(25_000), true, 26_000))
    }

    @Test fun nothingIsSentAloneWithoutATrackOrWhilePausedUnlessAsked() {
        val paused = playing.copy(status = PlayStatus.Paused)
        val sender = StateSender()
        assertNull("alone", sender.wait(playing, false, 0))
        assertNull("no track yet", sender.wait(PlayState(PlayStatus.Stopped), true, 0))
        sender.ask()
        assertNull("nothing to tell", sender.wait(PlayState(PlayStatus.Stopped), true, 0))
        assertNull("that question is over", sender.wait(paused, false, 0))
        sender.ask()
        assertEquals("the one who asks may not be listed yet", 0L, sender.wait(paused, false, 0))
        sender.sent(paused, 0)
        assertNull("no refresh while paused", sender.wait(paused, true, 60_000))
        sender.ask()
        assertEquals(200L, sender.wait(paused, true, 100))
        assertEquals(0L, sender.wait(paused, true, 60_000))
        sender.sent(paused, 60_000)
        assertNull("alone again", sender.wait(playing, false, 90_000))
    }

    @Test fun commandIsReadAndWritten() {
        assertEquals(Incoming.Command("pc", "phone", "c-1", RemoteAction.Seek(90_000)), parseIncoming(fixture("command"), TOPIC))
        assertEquals(message("command"), commandPayload("pc", "phone", "c-1", RemoteAction.Seek(90_000))["payload"])
        assertEquals("command", commandPayload("pc", "phone", "c-1", RemoteAction.Play)["event"]!!.jsonPrimitive.content)
        val good = message("command")
        fun parse(vararg changes: Pair<String, Any?>) = parseIncoming(buildJsonObject {
            put("topic", TOPIC)
            put("event", "broadcast")
            putJsonObject("payload") {
                put("event", "command")
                putJsonObject("payload") {
                    (good + changes.map { (key, value) -> key to Json.parseToJsonElement("$value") }).forEach { (key, value) -> put(key, value) }
                }
            }
        }.toString(), TOPIC)
        fun action(vararg changes: Pair<String, Any?>) = (parse(*changes) as Incoming.Command).action
        for (action in listOf(RemoteAction.Play, RemoteAction.Pause, RemoteAction.Next, RemoteAction.Previous)) {
            assertEquals(action, action("name" to "\"${action.wire}\""))
        }
        assertEquals(RemoteAction.Seek(0), action("position_ms" to -5))
        assertEquals(RemoteAction.Volume(1f), action("name" to "\"volume\"", "volume" to 7))
        assertEquals(RemoteAction.Volume(0f), action("name" to "\"volume\"", "volume" to -0.5))
        assertEquals(RemoteAction.Volume(.25f), action("name" to "\"volume\"", "volume" to 0.25))
        for (bad in listOf("name" to "\"dance\"", "name" to "\"volume\"", "position_ms" to "\"1\"", "position_ms" to null,
            "to" to null, "id" to null, "from" to null, "v" to 2)) assertEquals("$bad", Incoming.Other, parse(bad))
    }

    @Test fun lastCommandsAreNotRepeated() {
        val seen = SeenCommands()
        assertTrue(seen.add("0"))
        assertFalse(seen.add("0"))
        for (id in 1..31) assertTrue(seen.add("$id"))
        assertFalse("still among the last 32", seen.add("0"))
        assertTrue(seen.add("32"))
        assertFalse(seen.add("1"))
        assertTrue("forgotten", seen.add("0"))
    }

    @Test fun commandIsConfirmedEvenWithoutAChangeOrATrack() {
        val sender = StateSender()
        val stopped = PlayState(PlayStatus.Stopped)
        sender.confirm()
        assertEquals("the sender may not be listed yet", 0L, sender.wait(stopped, false, 0))
        sender.sent(stopped, 0)
        assertNull(sender.wait(stopped, true, 60_000))
        sender.confirm()
        assertEquals(200L, sender.wait(stopped, true, 100))
    }

    @Test fun resultOfACommandIsShownUntilAnyStateArrives() {
        val states = HeardStates()
        assertFalse("nothing to control", states.expect("pc", RemoteAction.Pause, 0))
        states.accept("pc", 1, playing, 1_000)
        assertTrue(states.expect("pc", RemoteAction.Pause, 3_000))
        assertEquals(HeardState(playing.copy(status = PlayStatus.Paused, positionMs = 63_500), 3_000), states.shown["pc"])
        states.expect("pc", RemoteAction.Seek(5_000), 4_000)
        states.expect("pc", RemoteAction.Play, 5_000)
        states.expect("pc", RemoteAction.Volume(.1f), 6_000)
        assertEquals(HeardState(playing.copy(positionMs = 5_000, volume = .1f), 5_000, 5_000), states.shown["pc"])
        states.accept("pc", 1, playing, 7_000)
        assertEquals("an old number is no answer", 5_000L, states.shown["pc"]!!.state.positionMs)
        states.accept("pc", 2, playing, 7_000)
        assertEquals(HeardState(playing, 7_000), states.shown["pc"])
        states.expect("pc", RemoteAction.Next, 8_000)
        assertEquals("the next track is unknown", HeardState(playing, 7_000), states.shown["pc"])
        states.accept("pc", 3, PlayState(PlayStatus.Stopped), 9_000)
        assertFalse(states.expect("pc", RemoteAction.Play, 9_000))
    }

    @Test fun withoutAnAnswerTheOldStateReturns() {
        val states = HeardStates()
        states.accept("pc", 1, playing, 0)
        states.expect("pc", RemoteAction.Pause, 1_000)
        states.sent("pc", "a")
        states.sent("pc", "b")
        states.expire("pc", "b")
        assertEquals("the first one counts", PlayStatus.Paused, states.shown["pc"]!!.state.status)
        states.expire("pc", "a")
        assertEquals(HeardState(playing, 0), states.shown["pc"])
        assertEquals(setOf("pc"), states.silent)
        states.accept("pc", 2, playing, 5_000)
        assertEquals(emptySet<String>(), states.silent)
        states.expect("pc", RemoteAction.Pause, 6_000)
        states.sent("pc", "c")
        states.accept("pc", 3, playing, 7_000)
        states.expire("pc", "c")
        assertEquals("answered", emptySet<String>(), states.silent)
        states.sent("pc", "d")
        states.expire("pc", "d")
        states.forget(setOf("pc"))
        assertEquals(emptySet<String>(), states.silent)
    }

    @Test fun volumeGoesFiveTimesASecondAndEndsWithTheLastValue() {
        val volume = VolumeSender()
        assertNull(volume.wait(0))
        val sent = mutableListOf<Pair<Long, Float>>()
        for (now in 1_000L..2_000L step 10) {
            if (now <= 1_950) volume.offer(now / 2_000f)
            if (volume.wait(now) == 0L) sent += now to volume.take(now)!!
        }
        assertEquals(listOf(1_000L, 1_200L, 1_400L, 1_600L, 1_800L, 2_000L), sent.map { it.first })
        assertEquals(1_950 / 2_000f, sent.last().second)
        assertNull(volume.wait(5_000))
    }

    @Test fun beginningIsOnlyTheStepFromSilenceToMusic() {
        val start = PlaybackStart()
        fun at(now: Long, status: PlayStatus?): Long? {
            start.observe(status?.let { playing.copy(status = it) }, now)
            return start.at
        }
        assertNull("restored, not played", at(1, PlayStatus.Paused))
        assertEquals(2L, at(2, PlayStatus.Loading))
        assertEquals(2L, at(3, PlayStatus.Playing))
        assertEquals("the next track loads", 2L, at(4, PlayStatus.Loading))
        assertEquals("a pause keeps it", 2L, at(5, PlayStatus.Paused))
        assertEquals(6L, at(6, PlayStatus.Playing))
        assertEquals("the player is gone", 6L, at(7, null))
        assertEquals(8L, at(8, PlayStatus.Loading))
    }

    @Test fun newBeginningIsSentAndAnOldOneIsNot() {
        val sender = StateSender()
        sender.sent(playing.copy(activeMs = 10_000), 0)
        fun later(activeMs: Long) = playing.copy(positionMs = 62_500, activeMs = activeMs)
        assertEquals(24_000L, sender.wait(later(11_000), true, 1_000))
        assertEquals("paused and resumed within the gap", 0L, sender.wait(later(200), true, 1_000))
    }

    @Test fun musicIsWhereItStartedLast() {
        fun active(vararg rivals: Contender) = activeDevice(rivals.toList()).also {
            assertEquals("the order does not matter", it, activeDevice(rivals.reversed()))
        }
        assertNull(active())
        assertEquals("b", active(Contender("a", true, 1_000), Contender("b", true, 1_500)))
        assertEquals("playing beats a later pause", "a", active(Contender("a", true, 1_000), Contender("b", false, 90_000)))
        assertEquals("all are paused", "a", active(Contender("a", false, 90_000), Contender("b", false, 1_000)))
        assertEquals("a tie", "b", active(Contender("a", true, 1_499), Contender("b", true, 1_000)))
        assertEquals("a tie is only with the latest", "b",
            active(Contender("c", true, 400), Contender("b", true, 800), Contender("a", true, 1_200)))
    }

    @Test fun onlyDevicesOnlineWithATrackAndAKnownBeginningCompete() {
        val devices = listOf("me", "pc", "old", "empty").map { Device(it, it, "", "") }
        val heard = mapOf(
            "pc" to HeardState(playing.copy(activeMs = 4_000), 10_000),
            "old" to HeardState(playing, 10_000),
            "empty" to HeardState(PlayState(PlayStatus.Stopped, activeMs = 1), 10_000),
            "gone" to HeardState(playing.copy(activeMs = 1), 10_000))
        assertEquals(listOf(Contender("pc", true, 6_000)), contenders(devices, "me", playing, null, heard))
        assertEquals(listOf(Contender("me", true, 7), Contender("pc", true, 6_000)), contenders(devices, "me", playing, 7, heard))
        assertEquals("no player here", listOf(Contender("pc", true, 6_000)), contenders(devices, "me", null, 7, heard))
        assertEquals("it has left", emptyList<Contender>(), contenders(devices.take(1), "me", null, 7, heard))
    }

    @Test fun commandsKeepTheBeginningUnlessTheyStartTheMusic() {
        val states = HeardStates()
        states.accept("pc", 1, playing.copy(activeMs = 1_000), 5_000)
        for (action in listOf(RemoteAction.Pause, RemoteAction.Seek(1), RemoteAction.Volume(0f))) {
            states.expect("pc", action, 9_000)
            assertEquals("$action", 4_000L, states.shown["pc"]!!.startedAt)
        }
        states.expect("pc", RemoteAction.Play, 10_000)
        assertEquals(10_000L, states.shown["pc"]!!.startedAt)
        states.expect("pc", RemoteAction.Play, 11_000)
        assertEquals("it already plays", 10_000L, states.shown["pc"]!!.startedAt)
    }

    @Test fun trackOfAnotherDeviceIsTiedToOurRow() {
        val snapshot = CollectionSnapshot(listOf(SyncRow("u", "recording", "0b7f", """{"title":"X","artist":"Y",
            "provider":"deezer","external_id":"42","isrc":"USRC17607839"}""", 1)))
        val row = snapshot.record(song)
        assertEquals("0b7f", row?.uid)
        assertEquals("0b7f", snapshot.record(song.copy(uid = "", provider = "deezer", externalId = "42"))?.uid)
        val track = song.track(row)
        assertEquals(listOf("Песня", "Группа", "ytdlp:youtube", "dQw4w9WgXcQ"),
            listOf(track.title, track.artist, track.provider, track.externalId))
        assertEquals("https://example.com/cover.jpg", track.uri.onlineInfo()?.queryParameter("art"))
        assertEquals("deezer" to "42", song.copy(provider = "", externalId = "").track(row).let { it.provider to it.externalId })
        assertEquals(215_000L, track.duration)
        assertEquals("the same track", track.uri, song.copy(durationMs = 0).track(row).uri)
        val unknown = PlayingTrack("A", "B")
        assertNull(snapshot.record(unknown))
        assertEquals("", unknown.track(null).provider)
    }

    @Test fun playerStateBecomesStatus() {
        fun status(state: Int, wanted: Boolean, playing: Boolean = false, failed: Boolean = false) =
            playStatus(state, wanted, playing, failed)
        assertEquals(PlayStatus.Playing, status(Player.STATE_READY, true, playing = true))
        assertEquals(PlayStatus.Loading, status(Player.STATE_BUFFERING, true))
        assertEquals("restored", PlayStatus.Paused, status(Player.STATE_IDLE, false))
        assertEquals(PlayStatus.Paused, status(Player.STATE_BUFFERING, false))
        assertEquals("failed", PlayStatus.Paused, status(Player.STATE_IDLE, true, failed = true))
        assertEquals("another app took the sound", PlayStatus.Paused, status(Player.STATE_READY, true))
        assertEquals("the queue is over", PlayStatus.Paused, status(Player.STATE_ENDED, true))
    }

    @Test fun trackIsTiedToItsRowAndNeverTellsAFilePath() {
        val row = SyncRow("u", "recording", "row", """{"title":"A","artist":"B","isrc":"USRC17607839",
            "provider":"deezer","external_id":"42"}""", 1)
        val file = Track("content://media/external/audio/media/7", "A", "B", "C", 1, 2, 3, 1_000)
        assertEquals(PlayingTrack("A", "B", "row", "deezer", "42", "USRC17607839", "C", 1_000), file.playingTrack(row))
        val alone = statePayload("me", 1, PlayState(PlayStatus.Paused, track = file.playingTrack(null))).toString()
        assertFalse(alone, "content:" in alone)

        val online = networkTrack("ytdlp:youtube", "id", "A", "B", 1_000, art = "https://example.com/a.jpg")
        assertEquals(PlayingTrack("A", "B", "row", "ytdlp:youtube", "id", "USRC17607839", "", 1_000, "https://example.com/a.jpg"),
            online.playingTrack(row))
        assertEquals("", networkTrack("subsonic:x", "id", "A", "B", 0, art = "al-7").playingTrack(null).coverUrl)
    }
}
