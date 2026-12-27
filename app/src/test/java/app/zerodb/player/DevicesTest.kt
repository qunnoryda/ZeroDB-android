package app.zerodb.player

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ByteString
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

private const val TOPIC = "realtime:devices:u"

class DevicesTest {
    @get:Rule val folder = TemporaryFolder()

    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/devices/$name.json")).readText()
    private fun state(name: String) = (parseIncoming(fixture(name), TOPIC) as Incoming.State).payload
    private fun diff(name: String) = (parseIncoming(fixture(name), TOPIC) as Incoming.Diff).payload
    private fun change(joins: String = "{}", leaves: String = "{}") =
        Json.parseToJsonElement("""{"joins":$joins,"leaves":$leaves}""").jsonObject
    private fun meta(key: String, ref: String, name: String) =
        """{"$key":{"metas":[{"phx_ref":"$ref","name":"$name","platform":"windows"}]}}"""

    @Test fun presenceFollowsJoinsUpdatesAndLeaves() {
        val presence = Presence()
        presence.replace(state("presence-state"))
        assertEquals(listOf(Device("phone", "Pixel 8", "android", "0.6.5"), Device("pc", "Компьютер", "windows", "2.0.0")),
            presence.devices.thisFirst("phone"))
        presence.apply(diff("presence-renamed"))
        assertEquals(listOf("Pixel 8", "Кабинет"), presence.devices.thisFirst("phone").map { it.name })
        presence.apply(diff("presence-left"))
        assertEquals(listOf("phone"), presence.devices.map { it.id })
    }

    @Test fun reconnectedDeviceIsListedOnceAndSurvivesItsOldConnectionLeaving() {
        val presence = Presence()
        presence.apply(change(joins = meta("pc", "1", "A")))
        presence.apply(change(joins = meta("pc", "2", "A")))
        assertEquals(1, presence.devices.size)
        presence.apply(change(leaves = meta("pc", "1", "A")))
        assertEquals(1, presence.devices.size)
        presence.apply(change(leaves = meta("pc", "2", "A")))
        assertTrue(presence.devices.isEmpty())
        presence.apply(change(leaves = meta("unknown", "9", "A")))
        presence.apply(change(joins = """{"pc":{"metas":[]},"bad":7}"""))
        assertTrue(presence.devices.isEmpty())
    }

    @Test fun thisDeviceGoesFirst() {
        val list = listOf("a" to "Beta", "b" to "alpha", "me" to "Zed").map { Device(it.first, it.second, "", "") }
        assertEquals(listOf("me", "b", "a"), list.thisFirst("me").map { it.id })
    }

    private fun reply(reason: String) =
        """{"topic":"$TOPIC","event":"phx_reply","ref":"1","payload":{"status":"error","response":{"reason":"$reason"}}}"""

    @Test fun refusalsAreClassified() {
        fun end(reason: String) = (parseIncoming(reply(reason), TOPIC) as Incoming.Ended).end
        assertTrue(end("Unauthorized: You do not have permissions to read from this Channel topic: devices:u") is LinkEnd.Denied)
        assertTrue(end("InvalidJWTToken: Token has expired 10 seconds ago") is LinkEnd.BadToken)
        assertTrue(end("ConnectionRateLimitReached: Too many connected users") is LinkEnd.Lost)
        val system = """{"topic":"$TOPIC","event":"system","ref":null,"payload":{"status":"error","message":"Token has expired"}}"""
        assertTrue((parseIncoming(system, TOPIC) as Incoming.Ended).end is LinkEnd.BadToken)
        val closed = """{"topic":"$TOPIC","event":"phx_close","payload":{}}"""
        assertTrue((parseIncoming(closed, TOPIC) as Incoming.Ended).end is LinkEnd.Lost)
    }

    @Test fun unrelatedMessagesAreIgnored() {
        for (text in listOf("not json", "[]", """{"topic":"realtime:other","event":"phx_close","payload":{}}""",
            """{"topic":"$TOPIC","event":"system","payload":{"status":"ok","message":"Subscribed"}}""",
            """{"topic":"$TOPIC","event":"phx_reply","ref":"4","payload":{"status":"error","response":{}}}""")) {
            assertEquals(text, Incoming.Other, parseIncoming(text, TOPIC))
        }
        assertEquals(Incoming.Beat("7"),
            parseIncoming("""{"topic":"phoenix","event":"phx_reply","ref":"7","payload":{"status":"ok"}}""", TOPIC))
    }

    private fun broadcast(event: String, data: String) =
        """{"topic":"$TOPIC","event":"broadcast","payload":{"type":"broadcast","event":"$event","payload":$data}}"""

    @Test fun changedIsReadAndNewerFormatsAreSkipped() {
        assertEquals(Incoming.Changed("pc"), parseIncoming(fixture("changed"), TOPIC))
        assertEquals(Incoming.Changed("pc"),
            parseIncoming(broadcast("changed", """{"v":1,"from":"pc","future":{}}"""), TOPIC))
        for (text in listOf(broadcast("changed", """{"v":2,"from":"pc"}"""), broadcast("changed", """{"from":"pc"}"""),
            broadcast("changed", "[]"), broadcast("state", """{"v":1,"from":"pc"}"""))) {
            assertEquals(text, Incoming.Other, parseIncoming(text, TOPIC))
        }
    }

    @Test fun installIdIsStable() {
        val file = folder.root.resolve("device_id")
        val id = installId(file)
        assertEquals(id, installId(file))
        file.writeText("")
        assertNotEquals("", installId(file))
    }

    // The connection itself, against a socket and an account service made here.

    private class Memory(var data: String? = null) : Secrets {
        override fun read() = data
        override fun write(value: String) { data = value }
        override fun clear() { data = null }
    }

    private class Socket(private val request: Request, val listener: WebSocketListener) : WebSocket {
        val sent = LinkedBlockingQueue<JsonObject>()
        @Volatile var closed = false
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = sent.add(Json.parseToJsonElement(text).jsonObject)
        override fun send(bytes: ByteString) = false
        override fun close(code: Int, reason: String?): Boolean { closed = true; return true }
        override fun cancel() { closed = true }
        fun next(): JsonObject = checkNotNull(sent.poll(5, TimeUnit.SECONDS)) { "nothing sent" }
        /** The event and the message of the device channel. */
        fun nextBroadcast(): Pair<String, JsonObject> = next()["payload"]!!.jsonObject.let {
            it["event"]!!.jsonPrimitive.content to it["payload"]!!.jsonObject
        }
        fun receive(text: String) = listener.onMessage(this, text)
        fun accept() = receive("""{"topic":"$TOPIC","event":"phx_reply","ref":"1","payload":{"status":"ok","response":{}}}""")
    }

    private val sockets = LinkedBlockingQueue<Socket>()
    private val requests = CopyOnWriteArrayList<Request>()
    private val tokens = java.util.concurrent.atomic.AtomicInteger()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request().also(requests::add)
        val body = if (request.url.encodedPath != "/auth/v1/token") "" else
            """{"access_token":"t${tokens.incrementAndGet()}","refresh_token":"r","expires_in":3600,"user":{"id":"u","email":"e"}}"""
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("test")
            .body(body.toResponseBody()).build()
    }.build()
    private val api = Supabase(client) { request, listener -> Socket(request, listener).also(sockets::add) }
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val account = AccountRepository(api, Memory("r"), Memory())
    private val opened = CopyOnWriteArrayList<Boolean>()
    private val changes = java.util.concurrent.atomic.AtomicInteger()
    private val awake = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
    private val link by lazy {
        DeviceLink(account, api, scope, leaveDelay = 50.milliseconds, pausedHold = 600.milliseconds, answerTimeout = 400.milliseconds,
            queueTimeout = 500.milliseconds, transferTimeout = 1_500.milliseconds,
            keepAwake = awake::add, onOpen = opened::add,
            onChanged = { changes.incrementAndGet() }, clock = { System.nanoTime() / 1_000_000 }) { Device("phone", "Pixel 8", "android", "1") }
    }

    @After fun stop() {
        scope.cancel()
        main.close()
    }

    private fun connection() = checkNotNull(sockets.poll(5, TimeUnit.SECONDS)) { "no connection" }
    private fun waitFor(what: String, condition: () -> Boolean) {
        val until = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < until) { "timed out: $what" }
            Thread.sleep(5)
        }
    }

    @Test fun joinsPrivateChannelAppearsAndLeavesWithoutScreenAndMusic() {
        link.setScreenVisible(true)
        val socket = connection()
        val join = socket.next()
        assertEquals(TOPIC, join["topic"]!!.jsonPrimitive.content)
        val payload = join["payload"]!!.jsonObject
        assertEquals("t1", payload["access_token"]!!.jsonPrimitive.content)
        val config = payload["config"]!!.jsonObject
        assertTrue(config["private"]!!.jsonPrimitive.boolean)
        assertEquals("phone", config["presence"]!!.jsonObject["key"]!!.jsonPrimitive.content)

        socket.accept()
        val track = socket.next()["payload"]!!.jsonObject
        assertEquals("track", track["event"]!!.jsonPrimitive.content)
        assertEquals("Pixel 8", track["payload"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        socket.receive(fixture("presence-state"))
        waitFor("the list") { link.devices.map { it.id } == listOf("phone", "pc") }
        assertEquals(LinkState.Online, link.state)
        waitFor("the devices row") { requests.any { it.url.encodedPath == "/rest/v1/devices" } }
        val row = requests.first { it.url.encodedPath == "/rest/v1/devices" }
        assertEquals("resolution=merge-duplicates,return=minimal", row.header("Prefer"))
        assertEquals("""{"id":"phone","name":"Pixel 8","platform":"android"}""",
            Buffer().also { row.body!!.writeTo(it) }.readUtf8())

        link.setPlaying(true)
        link.setScreenVisible(false)
        Thread.sleep(150)
        assertFalse("music keeps the connection", socket.closed)
        link.setPlaying(false, hasTrack = false)
        waitFor("leaving") { socket.closed && link.devices.isEmpty() }
    }

    private fun assertChanged(frame: JsonObject) {
        assertEquals(TOPIC, frame["topic"]!!.jsonPrimitive.content)
        assertEquals("broadcast", frame["event"]!!.jsonPrimitive.content)
        assertEquals(Json.parseToJsonElement("""{"type":"broadcast","event":"changed","payload":{"v":1,"from":"phone"}}"""),
            frame["payload"])
    }

    @Test fun changeIsAnnouncedNowOrRightAfterJoining() {
        link.setScreenVisible(true)
        val first = connection()
        first.next()
        link.announceChange("u")
        assertNull("not joined yet", first.sent.poll(100, TimeUnit.MILLISECONDS))
        first.accept()
        first.next()
        assertEquals("ask", first.nextBroadcast().first)
        assertChanged(first.next())
        link.announceChange("u")
        assertChanged(first.next())
        link.announceChange("someone else")
        assertNull(first.sent.poll(100, TimeUnit.MILLISECONDS))
        assertEquals(listOf(true), opened)
    }

    @Test fun changedFromAnotherDeviceIsReportedAndClosingToo() {
        link.setScreenVisible(true)
        val socket = connection()
        socket.accept()
        socket.receive(fixture("changed"))
        socket.receive(broadcast("changed", """{"v":1,"from":"phone"}"""))
        socket.receive(broadcast("changed", """{"v":1,"from":"pc"}"""))
        waitFor("two signals") { changes.get() == 2 }
        link.setSending(true)
        link.setScreenVisible(false)
        Thread.sleep(150)
        assertFalse("sending keeps the connection", socket.closed)
        link.setSending(false)
        waitFor("closing") { opened == listOf(true, false) }
        assertEquals(2, changes.get())
    }

    private val song = PlayingTrack("Песня", "Группа", durationMs = 200_000)

    @Test fun tellsWhatPlaysOnlyToOthersAndAnswersAsk() {
        val now = java.util.concurrent.atomic.AtomicReference(PlayState(PlayStatus.Paused, 1_000, track = song))
        scope.launch { link.playback = { now.get() } }
        link.setScreenVisible(true)
        val socket = connection()
        socket.next()
        socket.accept()
        socket.next()
        assertEquals("ask" to Json.parseToJsonElement("""{"v":1,"from":"phone"}"""), socket.nextBroadcast())
        assertNull("alone", socket.sent.poll(400, TimeUnit.MILLISECONDS))

        socket.receive(fixture("ask"))
        val (event, answer) = socket.nextBroadcast()
        assertEquals("state", event)
        assertEquals("paused", answer["status"]!!.jsonPrimitive.content)

        socket.receive(fixture("presence-state"))
        assertNull("nothing new", socket.sent.poll(400, TimeUnit.MILLISECONDS))
        now.set(PlayState(PlayStatus.Loading, 1_000, track = song))
        link.playbackChanged()
        val loading = socket.nextBroadcast().second
        assertEquals("loading", loading["status"]!!.jsonPrimitive.content)
        assertEquals(answer["seq"]!!.jsonPrimitive.long + 1, loading["seq"]!!.jsonPrimitive.long)
        // Two changes in a row: the last one arrives, after the gap.
        now.set(PlayState(PlayStatus.Paused, 1_000, track = song))
        link.playbackChanged()
        now.set(PlayState(PlayStatus.Paused, 90_000, track = song))
        link.playbackChanged()
        assertEquals(90_000L, socket.nextBroadcast().second["position_ms"]!!.jsonPrimitive.long)
        assertNull(socket.sent.poll(400, TimeUnit.MILLISECONDS))
    }

    @Test fun showsWhatOthersPlayUntilTheyLeave() {
        link.setScreenVisible(true)
        val socket = connection()
        socket.accept()
        socket.receive(fixture("presence-state"))
        socket.receive(fixture("state"))
        waitFor("the state") { link.elsewhere?.heard?.state?.status == PlayStatus.Playing }
        socket.receive(fixture("presence-renamed"))
        waitFor("a reconnection") { link.devices.any { it.name == "Кабинет" } }
        assertEquals("Кабинет", link.elsewhere?.device?.name)
        socket.receive(fixture("presence-left"))
        waitFor("forgetting") { link.elsewhere == null }
        socket.receive(fixture("state"))
        Thread.sleep(50)
        assertNull("came before the device itself", link.elsewhere)
        socket.receive(fixture("presence-state"))
        waitFor("the number is forgotten too") { link.active == "pc" }
        link.setScreenVisible(false)
        waitFor("closing") { socket.closed && link.elsewhere == null && link.active == null }
    }

    @Test fun onlyTheLastStartedDevicePlays() {
        val now = java.util.concurrent.atomic.AtomicReference(PlayState(PlayStatus.Paused, track = song))
        scope.launch {
            link.playback = { now.get() }
            link.fallSilent = {
                if (now.get().status == PlayStatus.Playing) {
                    now.set(now.get().copy(status = PlayStatus.Paused))
                    link.playbackChanged()
                }
            }
        }
        fun play() {
            now.set(now.get().copy(status = PlayStatus.Playing))
            link.playbackChanged()
        }
        fun state(seq: Int, status: String, activeMs: Long) = broadcast("state", """{"v":1,"from":"pc","seq":$seq,
            "status":"$status","position_ms":1,"active_ms":$activeMs,"track":{"title":"A","artist":"B"}}""")
        play()
        Thread.sleep(700)
        link.setScreenVisible(true)
        val socket = connection()
        socket.next()
        socket.accept()
        socket.next()
        socket.nextBroadcast()
        socket.receive(fixture("presence-state"))
        val own = socket.nextBroadcast().second
        assertTrue("began before the connection", own["active_ms"]!!.jsonPrimitive.long >= 700)
        waitFor("the music is here") { link.active == "phone" }

        socket.receive(state(1, "playing", 60_000))
        assertNull("the other one began earlier", socket.sent.poll(400, TimeUnit.MILLISECONDS))
        assertEquals("phone" to null, link.active to link.elsewhere)

        socket.receive(state(2, "loading", 0))
        assertEquals("paused", socket.nextBroadcast().second["status"]!!.jsonPrimitive.content)
        assertEquals("pc", link.elsewhere?.device?.id)

        Thread.sleep(600)
        play()
        val again = socket.nextBroadcast().second
        assertEquals("playing", again["status"]!!.jsonPrimitive.content)
        assertTrue(again["active_ms"]!!.jsonPrimitive.long < 500)
        assertEquals("phone" to null, link.active to link.elsewhere)
        assertEquals(PlayStatus.Playing, now.get().status)
    }

    @Test fun carriesOutCommandsForThisDeviceOnceAndAnswers() {
        val now = java.util.concurrent.atomic.AtomicReference(PlayState(PlayStatus.Paused, 1_000, track = song))
        val done = java.util.concurrent.CopyOnWriteArrayList<RemoteAction>()
        scope.launch {
            link.playback = { now.get() }
            link.perform = done::add
        }
        link.setScreenVisible(true)
        val socket = connection()
        socket.next()
        socket.accept()
        socket.next()
        assertEquals("ask", socket.nextBroadcast().first)
        fun command(to: String, id: String, from: String = "pc") = socket.receive(broadcast("command",
            """{"v":1,"from":"$from","to":"$to","id":"$id","name":"pause"}"""))
        command("tablet", "a")
        command("phone", "b", from = "phone")
        assertNull("not for us", socket.sent.poll(400, TimeUnit.MILLISECONDS))
        command("phone", "c")
        assertEquals("nothing changed, but it is confirmed", "state", socket.nextBroadcast().first)
        command("phone", "c")
        assertNull("a repeat", socket.sent.poll(400, TimeUnit.MILLISECONDS))
        assertEquals(listOf<RemoteAction>(RemoteAction.Pause), done)
    }

    @Test fun showsTheResultOfACommandAtOnceAndTakesItBackWithoutAnAnswer() {
        link.setScreenVisible(true)
        val socket = connection()
        socket.next()
        socket.accept()
        socket.next()
        socket.nextBroadcast()
        socket.receive(fixture("presence-state"))
        socket.receive(fixture("state"))
        fun status() = link.elsewhere?.heard?.state?.status
        waitFor("the state") { status() == PlayStatus.Playing }
        link.control("pc", RemoteAction.Pause)
        val (event, sent) = socket.nextBroadcast()
        assertEquals("command", event)
        assertEquals("pc", sent["to"]!!.jsonPrimitive.content)
        assertEquals("pause", sent["name"]!!.jsonPrimitive.content)
        waitFor("the expected pause") { status() == PlayStatus.Paused }
        waitFor("no answer") { status() == PlayStatus.Playing && link.elsewhere?.silent == true }

        link.control("pc", RemoteAction.Volume(.1f))
        assertEquals(.1f, socket.nextBroadcast().second["volume"]!!.jsonPrimitive.float)
        for (step in 2..10) link.control("pc", RemoteAction.Volume(step / 10f))
        assertEquals(1f, socket.nextBroadcast().second["volume"]!!.jsonPrimitive.float)
        assertNull(socket.sent.poll(300, TimeUnit.MILLISECONDS))
    }

    // Moving the music.

    private class Stage : TransferStage {
        val prepared = LinkedBlockingQueue<Pair<String, Long>>()
        val started = LinkedBlockingQueue<Triple<PlayQueue, Int, Long>>()
        val released = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var plays = CompletableDeferred(true)
        @Volatile var sound = CompletableDeferred(TakeResult.Playing)
        @Volatile var onStart = {}
        override suspend fun prepare(track: PlayingTrack, positionMs: Long): Boolean {
            prepared.add(track.title to positionMs)
            return plays.await()
        }
        override suspend fun start(queue: PlayQueue, index: Int, position: () -> Long): TakeResult {
            started.add(Triple(queue, index, position()))
            onStart()
            return sound.await()
        }
        override fun release() { released.incrementAndGet() }
    }

    private val stage = Stage()
    private val own = java.util.concurrent.atomic.AtomicReference(PlayState(PlayStatus.Paused, 1_000, track = song))
    private val silenced = java.util.concurrent.atomic.AtomicInteger()

    private fun pcState(seq: Int, title: String, position: Long, status: String = "playing", activeMs: Long = 60_000) =
        broadcast("state", """{"v":1,"from":"pc","seq":$seq,"status":"$status","position_ms":$position,"active_ms":$activeMs,
            "track":{"title":"$title","artist":"B","duration_ms":200000}}""")

    private fun pcQueue(id: String, vararg titles: String, index: Int = 0) = broadcast("queue", """{"v":1,"from":"pc","to":"phone",
        "id":"$id","index":$index,"position_ms":5,"tracks":[${titles.joinToString(",") { """{"title":"$it","artist":"B"}""" }}]}""")

    /** The computer plays "one" from 0:10, this phone is silent. */
    private fun withMusicOnPc(): Socket {
        scope.launch {
            link.playback = { own.get() }
            link.stage = stage
            link.fallSilent = { silenced.incrementAndGet() }
        }
        link.setScreenVisible(true)
        val socket = connection()
        socket.accept()
        socket.receive(fixture("presence-state"))
        socket.receive(pcState(1, "one", 10_000))
        waitFor("music on the computer") { link.elsewhere != null }
        Thread.sleep(400)
        socket.sent.clear()
        return socket
    }

    private fun play(status: PlayStatus) {
        own.set(own.get().copy(status = status))
        link.playbackChanged()
    }

    private fun Socket.nextNamed(event: String): JsonObject {
        while (true) next()["payload"]!!.jsonObject.let {
            if ((it["event"] as? JsonPrimitive)?.content == event) return it["payload"]!!.jsonObject
        }
    }

    private fun Socket.askedForQueue() = nextNamed("queue_ask").also { assertEquals("pc", it["to"]!!.jsonPrimitive.content) }
        .getValue("id").jsonPrimitive.content

    @Test fun handsOverItsQueueOnRequest() {
        scope.launch { link.queue = { PlayQueue(listOf(song), 0, 7) } }
        link.setScreenVisible(true)
        val socket = connection()
        socket.accept()
        socket.receive(broadcast("queue_ask", """{"v":1,"from":"pc","to":"tablet","id":"no"}"""))
        socket.receive(fixture("queue-ask"))
        val answer = socket.nextNamed("queue")
        assertEquals("pc" to "q-1", answer["to"]!!.jsonPrimitive.content to answer["id"]!!.jsonPrimitive.content)
    }

    @Test fun takesTheMusicAndTellsItPlaysOnlyFromTheFirstSound() {
        val socket = withMusicOnPc()
        stage.plays = CompletableDeferred()
        stage.sound = CompletableDeferred()
        stage.onStart = { play(PlayStatus.Loading) }
        link.moveTo("phone")
        val id = socket.askedForQueue()
        waitFor("the row") { link.transfer?.device == "phone" }
        socket.receive(pcQueue("another", "x"))
        assertNull("an answer to another question", stage.prepared.poll(100, TimeUnit.MILLISECONDS))
        socket.receive(pcQueue(id, "zero", "one", index = 1))
        assertEquals("one", stage.prepared.poll(5, TimeUnit.SECONDS)!!.first)
        Thread.sleep(300)
        val before = silenced.get()
        stage.plays.complete(true)
        val (queue, index, position) = stage.started.poll(5, TimeUnit.SECONDS)!!
        assertEquals(1, index)
        assertEquals(listOf("zero", "one"), queue.tracks.map { it.title })
        assertTrue("the place at the start, not at the answer: $position", position in 10_600L..14_000L)
        Thread.sleep(400)
        assertEquals("the music is still there", "pc", link.active)
        assertEquals("nothing stops the player on its way", before, silenced.get())
        for (frame in generateSequence { socket.sent.poll() }) assertFalse("$frame", "loading" in "$frame" || "playing" in "$frame")

        own.set(own.get().copy(status = PlayStatus.Playing))
        stage.sound.complete(TakeResult.Playing)
        assertEquals("playing", socket.nextNamed("state")["status"]!!.jsonPrimitive.content)
        waitFor("the end") { link.active == "phone" && link.transfer == null }
        assertNull(link.failure)
        assertEquals(1, stage.released.get())
    }

    @Test fun followsTheTrackAndAsksAgainForANewQueue() {
        val socket = withMusicOnPc()
        stage.plays = CompletableDeferred()
        link.moveTo("phone")
        socket.receive(pcQueue(socket.askedForQueue(), "one", "two"))
        assertEquals("one", stage.prepared.poll(5, TimeUnit.SECONDS)!!.first)
        socket.receive(pcState(2, "two", 0))
        waitFor("the next track there") { link.elsewhere?.heard?.state?.track?.title == "two" }
        stage.plays.complete(true)
        assertEquals("two", stage.prepared.poll(5, TimeUnit.SECONDS)!!.first)
        assertEquals(1, stage.started.poll(5, TimeUnit.SECONDS)!!.second)
        waitFor("the end") { link.transfer == null }

        // Now the computer plays something that is not in the queue it has told.
        link.moveTo("phone")
        val id = socket.askedForQueue()
        socket.receive(pcState(3, "other", 0))
        socket.receive(pcQueue(id, "one", "two"))
        socket.receive(pcQueue(socket.askedForQueue(), "other"))
        assertEquals("other", stage.prepared.poll(5, TimeUnit.SECONDS)!!.first)
    }

    @Test fun failedTransferLeavesTheMusicWhereItWas() {
        val socket = withMusicOnPc()
        link.moveTo("phone")
        waitFor("no queue") { link.failure != null }
        assertEquals("pc" to false, link.failure!!.device.id to link.failure!!.here)
        socket.sent.clear()

        stage.plays = CompletableDeferred(false)
        link.moveTo("phone")
        val id = socket.askedForQueue()
        assertNull("a new attempt", link.failure)
        socket.receive(pcQueue(id, "one"))
        waitFor("it does not play") { link.failure != null }
        assertEquals("phone" to true, link.failure!!.device.id to link.failure!!.here)

        stage.plays = CompletableDeferred()
        link.moveTo("phone")
        socket.receive(pcQueue(socket.askedForQueue(), "one"))
        waitFor("too slow") { link.failure != null && link.transfer == null }
        assertTrue(link.failure!!.here)
        assertEquals("pc", link.active)
        assertTrue(stage.started.isEmpty())
    }

    @Test fun anotherChoiceCallsTheTransferOff() {
        val socket = withMusicOnPc()
        stage.plays = CompletableDeferred()
        fun begin() {
            link.moveTo("phone")
            socket.receive(pcQueue(socket.askedForQueue(), "one"))
            checkNotNull(stage.prepared.poll(5, TimeUnit.SECONDS))
        }
        begin()
        link.moveTo("pc")
        waitFor("stay there") { link.transfer == null }
        begin()
        play(PlayStatus.Loading)
        waitFor("a track chosen here") { link.transfer == null && link.active == "phone" }
        assertNull(link.failure)
        waitFor("both let go of the player") { stage.released.get() == 2 }
        assertTrue(stage.started.isEmpty())
    }

    @Test fun lostConnectionEndsTheTransfer() {
        val socket = withMusicOnPc()
        stage.plays = CompletableDeferred()
        link.moveTo("phone")
        socket.receive(pcQueue(socket.askedForQueue(), "one"))
        checkNotNull(stage.prepared.poll(5, TimeUnit.SECONDS))
        socket.listener.onFailure(socket, java.io.IOException(), null)
        waitFor("the end") { link.transfer == null && link.failure?.device?.id == "pc" }
        assertTrue(stage.started.isEmpty())
    }

    @Test fun commandToTakeDoesTheSameAndHoldsTheConnection() {
        val socket = withMusicOnPc()
        stage.plays = CompletableDeferred()
        socket.receive(broadcast("command", """{"v":1,"from":"pc","to":"phone","id":"t","name":"take"}"""))
        val sent = List(2) { socket.nextBroadcast() }.toMap()
        assertEquals("confirmed", "paused", sent.getValue("state")["status"]!!.jsonPrimitive.content)
        link.setScreenVisible(false)
        Thread.sleep(200)
        assertFalse(socket.closed)
        assertEquals(true, awake.last())
        socket.receive(pcQueue(sent.getValue("queue_ask")["id"]!!.jsonPrimitive.content, "one"))
        stage.onStart = {
            link.setPlaying(true)
            play(PlayStatus.Playing)
        }
        stage.plays.complete(true)
        waitFor("the music is here") { link.active == "phone" && link.transfer == null }
        socket.sent.clear()
        socket.receive(broadcast("command", """{"v":1,"from":"pc","to":"phone","id":"t2","name":"take"}"""))
        assertEquals("already here", "state", socket.nextBroadcast().first)
        assertNull(socket.sent.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test fun sendsTheMusicAwayAndWaitsForItsFirstSoundThere() {
        val socket = withMusicOnPc()
        link.moveTo("pc")
        assertNull("it is there already", socket.sent.poll(200, TimeUnit.MILLISECONDS))
        play(PlayStatus.Playing)
        waitFor("music here") { link.active == "phone" }
        socket.sent.clear()
        link.moveTo("pc")
        val command = socket.nextNamed("command")
        assertEquals("take", command["name"]!!.jsonPrimitive.content)
        assertEquals(setOf("v", "from", "to", "id", "name"), command.keys)
        assertEquals("pc", link.transfer?.device)
        Thread.sleep(600)
        socket.receive(pcState(5, "one", 0, activeMs = 0))
        waitFor("it plays there") { link.active == "pc" && link.transfer == null }
        assertNull(link.failure)

        Thread.sleep(600)
        play(PlayStatus.Paused)
        Thread.sleep(50)
        play(PlayStatus.Playing)
        waitFor("music here again") { link.active == "phone" }
        link.moveTo("pc")
        waitFor("no sound there") { link.failure != null }
        assertEquals("pc" to false, link.failure!!.device.id to link.failure!!.here)
        assertEquals("phone", link.active)
    }

    @Test fun pausedMusicHoldsTheConnectionForAWhile() {
        link.setScreenVisible(true)
        val socket = connection()
        socket.accept()
        waitFor("joining") { link.state == LinkState.Online }
        link.setPlaying(true)
        link.setScreenVisible(false)
        link.setPlaying(false, hasTrack = true)
        Thread.sleep(300)
        assertFalse("another device can resume", socket.closed)
        assertEquals(listOf(true), awake)
        waitFor("leaving") { socket.closed }
        assertEquals(listOf(true, false), awake)
    }

    @Test fun refusedChannelIsNotSetUpAndRetriesOnRequest() {
        link.setScreenVisible(true)
        connection().receive(reply("Unauthorized: You do not have permissions"))
        waitFor("not set up") { link.state == LinkState.NotSetUp }
        link.retry()
        connection()
    }

    @Test fun rejectedTokenIsRenewed() {
        link.setScreenVisible(true)
        connection().receive(reply("InvalidJWTToken: Token has expired"))
        assertEquals("t2", connection().next()["payload"]!!.jsonObject["access_token"]!!.jsonPrimitive.content)
    }

    @Test fun signOutClosesAndSignInReturns() {
        link.setScreenVisible(true)
        val socket = connection()
        socket.accept()
        account.logout()
        waitFor("signed out") { socket.closed && link.state == LinkState.SignedOut }
        account.login("e", "fixture")
        connection()
    }
}
