package app.zerodb.player

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

class SharedStateTest {
    private fun rows(values: Map<String, String>) = CollectionSnapshot(values.map { (key, value) ->
        SyncRow("me", "setting", key, buildJsonObject { put("value", value) }.toString(), 10)
    })

    @Test fun aDocumentSurvivesCutting() {
        val text = buildJsonObject { put("a", "Ж😀/".repeat(4_000)) }.toString()
        val parts = splitDoc(MIX_SET, 7, text)
        assertTrue(parts.values.all { it.toByteArray().size < 16_000 })
        fun read(parts: Map<String, String>) = joinDoc { parts["$MIX_SET$it"] }
        assertEquals(text, read(parts)?.data.toString())
        assertEquals(7L, read(parts)?.stamp)
        assertNull("a part is on its way", read(parts - "${MIX_SET}2"))
        assertNull("a part of another version", read(parts + ("${MIX_SET}2" to "8/${parts.size}/x")))
        assertEquals(7L, rows(parts).shared(MIX_SET)?.stamp)
        assertNull(rows(emptyMap()).shared(MIX_SET))
    }

    /** The desktop reads the same lines: shared.rs. */
    @Test fun reactionsLookTheSameOnTheDesktop() {
        val event = WaveMemory(null).add(WaveEvent(5, WaveSignal.Skip, "Раз\tдва", "Кино"))
        assertEquals("5\tSkip\tРаз два\tКино", event.line())
        assertEquals(event, parseWaveEvent(event.line()))
        assertNull(parseWaveEvent("5\t\tРаз\tКино")!!.signal)
        assertNull(parseWaveEvent("5\tЧто\tРаз\tКино"))
        assertNull(parseWaveEvent(""))
        val full = event.copy(energy = 70, known = false, seconds = 12, sources = listOf(SongKey("звезда", "кино"), SongKey("ночь", "дом")))
        assertEquals("5\tSkip\tРаз два\tКино\t70\t0\t\t12\tзвезда\tкино\tночь\tдом", full.line())
        assertEquals(full, parseWaveEvent(full.line()))
        val (key, line) = event.row()
        assertTrue(isSyncedSetting(key) && key.length <= 64)
        assertEquals(key, event.copy().row().first)
        assertEquals(listOf(event), rows(mapOf(key to line)).reactions)
        assertFalse(isSyncedSetting("wave.queue"))
    }

    @Test fun settingsUseTheCodesOfTheDesktop() {
        val settings = WaveSettings(WaveActivity.WakeUp, null, WaveMood.Calm)
        assertEquals("wake_up,,calm", settings.encode())
        assertEquals(settings, WaveSettings.restore("wake_up,,calm"))
        assertEquals("saved by an earlier version", settings, WaveSettings.restore("WakeUp,,Calm"))
    }

    @Test fun reactionsOfTwoDevicesAddUp() {
        fun event(at: Long, signal: WaveSignal) = WaveEvent(at, signal, "Т$at", "И")
        val memory = WaveMemory(null)
        val own = memory.add(event(20, WaveSignal.Dislike))
        val others = listOf(event(5, WaveSignal.Skip), event(10, WaveSignal.Dislike), event(40, WaveSignal.Like))
        assertTrue(memory.merge(others, 0, 0))
        assertEquals(listOf(5L, 10L, 20L, 40L), memory.lines().map { it.substringBefore('\t').toLong() })
        assertFalse("nothing new", memory.merge(others, 0, 0))
        assertEquals(listOf(own), memory.missingIn(others))
        assertTrue(memory.merge(others, forgiven = 10, forgotten = 5))
        assertEquals(listOf(20L, 40L), memory.lines().map { it.substringBefore('\t').toLong() })
        repeat(2_100) { memory.add(event(100L + it, WaveSignal.Finish)) }
        assertEquals(2_000, memory.lines().size)
        assertEquals("a dislike stays", listOf(own), memory.dislikes)
    }

    /** The desktop reads the same text: mixes/tests.rs. */
    private val desktopSet = """{"day":20812,"mixes":[{"id":"song:кино:группа крови@20812","kind":["song","Группа крови","Кино"],"tracks":[{"provider":"adapter:zerodb-ytdlp/deezer","external_id":"12","title":"Группа крови","artist":"Кино","duration_ms":285000}],"lead":[0]}]}"""

    private val zone = ZoneOffset.ofHours(3)
    private val noon = LocalDateTime.parse("2026-12-25T12:30").toInstant(zone).toEpochMilli()
    private val find: suspend (List<PlayingTrack>) -> List<Track> = { list -> list.map { it.here(rows(emptyMap()), null) { false } } }

    @Test fun mixesOfAnotherDeviceReplaceTheOwnOnes() = runBlocking {
        val own = checkNotNull(null.forNow("me", noon, zone) { part ->
            listOf(Mix("daily", MixKind.Daily, emptyList(), emptyList()), Mix("part", MixKind.PartOfDay(part), emptyList(), emptyList()))
        })
        assertEquals(20_812L, own.day)
        val evening = """{"day":20812,"part":"Evening","mix":null}"""
        val set = own.adopt(rows(splitDoc(MIX_SET, 7, desktopSet) + splitDoc(MIX_PART, 8, evening)), find)
        assertEquals(listOf("part", "song:кино:группа крови@20812"), set.mixes.map { it.id })
        assertEquals(MixKind.Song("Группа крови", "Кино"), set.mixes[1].kind)
        val track = set.mixes[1].tracks.single()
        assertEquals(DEEZER to "12", track.provider to track.externalId)
        assertTrue(set.online && set.shared == 7L && set.partShared == 0L && set.at > own.at)
        assertSame("the same set is taken once", set, set.adopt(rows(splitDoc(MIX_SET, 7, desktopSet)), find))
        assertEquals(set, decodeMixSet(set.encode()))

        val day = set.adopt(rows(splitDoc(MIX_PART, 9, evening.replace("Evening", "Day"))), find)
        assertEquals("no mix for this time", listOf("song:кино:группа крови@20812"), day.mixes.map { it.id })
        assertEquals(9L, day.partShared)
        val yesterday = desktopSet.replace("""{"day":20812""", """{"day":20811""")
        assertSame(own, own.adopt(rows(splitDoc(MIX_SET, 7, yesterday)), find))
    }

    @Test fun ownMixesLookTheSameOnTheDesktop() {
        val track = networkTrack(DEEZER, "12", "Группа крови", "Кино", 285_000)
        val mix = Mix("song:кино:группа крови@20812", MixKind.Song("Группа крови", "Кино"), listOf(track), listOf(0)).share(rows(emptyMap()))
        assertEquals(Json.parseToJsonElement(desktopSet).jsonObject.entriesOf("mixes").single(), mix)
    }

    @Test fun ownMixesWaitForAnExchangeThatBeganLater() {
        val set = checkNotNull(null.forNow("me", 1_000, zone) { listOf(Mix("daily", MixKind.Daily, emptyList(), emptyList())) })
        assertFalse(set.maySend(0, set.at, 0))
        assertFalse(set.maySend(999, set.at, 0))
        assertTrue(set.maySend(1_000, set.at, 0))
        assertFalse("already shared", set.maySend(1_000, set.at, 5))
    }
}
