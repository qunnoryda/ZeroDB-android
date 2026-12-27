package app.zerodb.player

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncDatabaseTest {
    private val session = Session("sample", "test", 0, "alice", "", "")
    private val db = Room.inMemoryDatabaseBuilder(
        InstrumentationRegistry.getInstrumentation().targetContext, CollectionDatabase::class.java).build()
    private val dao = db.rows()
    private val responses = ArrayDeque<Pair<Int, String>>()
    private val requests = mutableListOf<Request>()
    private var beforeResponse: (() -> Unit)? = null
    private val api = Supabase(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests.add(request)
        val (status, json) = responses.removeFirst()
        beforeResponse?.invoke()
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
            .message("test").body(json.toResponseBody()).build()
    }.build())

    @org.junit.After fun close() { db.close() }

    private val track = Track("content://media/phone-only", "Song", "Artist", "Album", 8, 3, 1, 120000)
    private fun posted(index: Int): JsonArray {
        val b = Buffer()
        requests[index].body!!.writeTo(b)
        return Json.parseToJsonElement(b.readUtf8()).jsonObject.getValue("rows").jsonArray
    }

    @Test fun failedSendRetriesSameIdsAndTracksAreSentBeforeReferences() {
        val editor = CollectionEdits(dao, "alice", 100)
        val id = editor.playlist("First")
        val rec = editor.recording(track)
        editor.add(id, rec.uid)
        editor.favorite(rec.uid, true)
        editor.history(track, 50, 90000, false)
        assertEquals(5, dao.pending("alice").size)
        val writer = SyncWriter(db, api)
        responses.add(503 to "{}")
        assertThrows(HttpFailure::class.java) { writer.push(session) }
        assertEquals(5, dao.pending("alice").size)
        assertNull(dao.point("alice","history"))
        responses.add(200 to "5")
        writer.push(session)
        assertEquals(posted(0), posted(1))
        assertFalse(posted(0).toString().contains("phone-only"))
        assertEquals("recording", posted(0).first().jsonObject.getValue("kind").jsonPrimitive.content)
        assertEquals("/rest/v1/rpc/push_rows", requests.first().url.encodedPath)
        assertTrue(dao.pending("alice").isEmpty())
        assertEquals(50L, dao.point("alice","history"))
        writer.push(session)
        assertEquals(2, requests.size)
        editor.playlist("New", id)
        editor.remove(dao.get("alice", "playlist", id)!!)
        assertEquals(2, dao.pending("alice").count { it.deleted })
        assertTrue(dao.active("alice","playlist_item").isEmpty())
        assertTrue(dao.active("alice","playlist").isEmpty())
    }

    @Test fun oldSchemaRetainsSettingsAndRetriesOtherRows() {
        val editor = CollectionEdits(dao, "alice", 200)
        editor.theme(ThemeMode.Dark)
        editor.playlist("Test")
        responses.add(400 to """{"code":"23514","message":"sync_rows_kind_check"}""")
        responses.add(200 to "1")
        assertTrue(SyncWriter(db, api).push(session))
        assertEquals(1, posted(1).size)
        assertEquals("ui.theme", dao.pending("alice").single().uid)
        assertEquals("dark", dao.pending("alice").single().text("value"))
    }

    @Test fun duplicateHeartsConvergeAndKeepTombstones() {
        val editor = CollectionEdits(dao, "alice", 300)
        for (uid in listOf("b", "a")) {
            dao.put(SyncRow("alice", "favorite", uid, """{"recording":"r"}""", 100))
        }
        editor.deduplicateFavorites()
        assertEquals("a", dao.active("alice","favorite").single().uid)
        assertTrue(dao.pending("alice").single().deleted)
        responses.add(200 to """[{"uid":"b","kind":"favorite","data":{"recording":"r"},
            "deleted":false,"updated_at":200,"server_seq":4}]""")
        responses.add(200 to "[]")
        SyncReader(db, api).pull(session)
        assertEquals("a", dao.active("alice","favorite").single().uid)
    }

    @Test fun aliasesResolveToOneHeartAndRemovalUsesItsOriginalId() {
        val editor = CollectionEdits(dao, "alice", 300, TrackIndex(listOf(track)))
        for (uid in listOf("a","b")) {
            dao.put(SyncRow("alice", "recording", uid, """{"title":"Song","artist":"Artist"}""", 100))
            dao.put(SyncRow("alice", "favorite", uid, """{"recording":"$uid"}""", 100))
        }
        editor.deduplicateFavorites()
        assertEquals("a", dao.active("alice","favorite").single().uid)
        assertTrue(dao.get("alice","favorite","b")!!.deleted)
        editor.favorite("b", false)
        assertTrue(dao.active("alice","favorite").isEmpty())
    }

    @Test fun desktopRenameKeepsFutureFieldsAndOlderReplayCannotUndoDeletion() {
        val reader = SyncReader(db, api)
        val original = """{"kind":"playlist","uid":"p","updated_at":1,"deleted":false,
            "data":{"name":"PC","imported":true,"future":{"style":"blue"}}}"""
        fun incoming(seq: Int) = "[${original.dropLast(1)},\"server_seq\":$seq}]"
        responses.add(200 to incoming(1))
        reader.pull(session)
        val editor = CollectionEdits(dao, "alice", 100)
        editor.playlist("Phone", "p")
        responses.add(200 to "1")
        SyncWriter(db, api).push(session)
        val sent = posted(1).single().jsonObject.getValue("data").jsonObject
        assertEquals("Phone", sent.getValue("name").jsonPrimitive.content)
        assertEquals("blue", sent.getValue("future").jsonObject.getValue("style").jsonPrimitive.content)
        editor.remove(dao.get("alice", "playlist", "p")!!)
        responses.add(200 to "1")
        SyncWriter(db, api).push(session)
        responses.add(200 to incoming(2))
        reader.pull(session)
        assertTrue(dao.get("alice", "playlist", "p")!!.deleted)
        assertTrue(dao.pending("alice").isEmpty())
    }

    @Test fun fullPageContinuesAndDoesNotAdvanceWhenNextPageFails() {
        val page = (1..1000).joinToString(",", "[", "]") {
            """{"kind":"playlist","uid":"p$it","data":{"name":"T"},"updated_at":1,"deleted":false,"server_seq":$it}"""
        }
        responses.add(200 to page)
        responses.add(503 to "{}")
        assertThrows(HttpFailure::class.java) { SyncReader(db, api).pull(session) }
        assertEquals(1000L, dao.point("alice", "cursor"))
        assertEquals("gt.1000", requests.last().url.queryParameter("server_seq"))
        assertEquals(1000, dao.active("alice","playlist").size)
    }

    @Test fun mergeKeepsTombstoneWhenSamePageRepeatsAnOlderVersion() {
        responses.add(200 to """[
            {"kind":"playlist","uid":"p","data":{"name":"Old"},"updated_at":5,"deleted":false,"server_seq":1},
            {"kind":"playlist","uid":"p","data":{},"updated_at":5,"deleted":true,"server_seq":2},
            {"kind":"playlist","uid":"p","data":{"name":"Replay"},"updated_at":5,"deleted":false,"server_seq":3}
        ]""")
        SyncReader(db, api).pull(session)
        assertTrue(dao.get("alice", "playlist", "p")!!.deleted)
        assertEquals(3L, dao.point("alice", "cursor"))
    }

    @Test fun pushAcknowledgementDoesNotClearAnEditMadeDuringSend() {
        val playlist = CollectionEdits(dao, "alice", 100).playlist("Before")
        beforeResponse = { CollectionEdits(dao, "alice", 200).playlist("During send", playlist) }
        responses.add(200 to "1")
        SyncWriter(db, api).push(session)
        val remaining = dao.pending("alice").single()
        assertEquals("During send", remaining.text("name"))
        assertEquals(playlist, remaining.uid)
    }

    @Test fun pullIsReadOnlyAndFetchDoesNotSkipChanges() {
        responses.add(200 to """[{"kind":"favorite","uid":"f","data":{"recording":"r","created_at":1},
            "deleted":false,"updated_at":1,"server_seq":12}]""")
        responses.add(200 to """[{"kind":"recording","uid":"r","data":{"title":"Song","artist":"Artist"},
            "deleted":false,"updated_at":3,"server_seq":18}]""")
        val reader = SyncReader(db, api)
        reader.pull(session)
        assertEquals(12L, dao.point("alice", "cursor"))
        assertEquals("Song", dao.get("alice", "recording", "r")!!.text("title"))
        assertNull(dao.get("bob", "recording", "r"))
        assertTrue(dao.pending("alice").isEmpty())
        assertEquals("in.(r)", requests.last().url.queryParameter("uid"))
        responses.add(200 to """[{"kind":"favorite","uid":"f","data":{},"deleted":true,
            "updated_at":1,"server_seq":19}]""")
        reader.pull(session)
        assertEquals("gt.12", requests.last().url.queryParameter("server_seq"))
        assertTrue(dao.get("alice", "favorite", "f")!!.deleted)
        responses.add(200 to "[{}]")
        assertThrows(Exception::class.java) { reader.pull(session) }
        assertEquals(19L, dao.point("alice", "cursor"))
        assertTrue(requests.all { it.method == "GET" })
    }
}
