package app.zerodb.player

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

class MixSetTest {
    private val zone = ZoneOffset.ofHours(3)
    private fun at(text: String) = LocalDateTime.parse(text).toInstant(zone).toEpochMilli()
    private fun track(n: Int, artist: String = "Группа $n") = networkTrack(DEEZER, "${n + 1}", "Песня $n", artist, 200_000, "Альбом $n")
    private fun mix(kind: MixKind, id: String, from: Int = 0, count: Int = 10) =
        Mix(id, kind, List(count) { track(from + it) }, List(count) { it })

    private var built = 0
    private fun build(part: DayPart): List<Mix> {
        built++
        return listOf(mix(MixKind.Daily, "daily@$built"), mix(MixKind.PartOfDay(part), "part@$built", 20), mix(MixKind.Rewind, "rewind@$built", 40))
    }

    @Test fun theSetLastsUntilMidnightOfTheListener() {
        val first = checkNotNull(null.forNow("me", at("2026-12-24T19:00"), zone, build = ::build))
        assertEquals(DayPart.Evening, first.part)
        assertSame(first, first.forNow("me", at("2026-12-24T22:59"), zone, build = ::build))
        assertEquals(1, built)
        val next = checkNotNull(first.forNow("me", at("2026-12-25T00:00"), zone, build = ::build))
        assertEquals(first.day + 1, next.day)
        assertFalse(next.online)
        assertTrue(next.mixes.none { it in first.mixes })
        assertNotEquals("another account", next.owner, next.forNow("other", at("2026-12-25T00:01"), zone, build = ::build)?.owner)
    }

    @Test fun onlyTheMixOfThePartOfTheDayFollowsTheClock() {
        val evening = checkNotNull(null.forNow("me", at("2026-12-24T22:00"), zone, build = ::build)).copy(online = true)
        val night = checkNotNull(evening.forNow("me", at("2026-12-24T23:00"), zone, build = ::build))
        assertEquals(listOf(MixKind.Daily, MixKind.PartOfDay(DayPart.Night), MixKind.Rewind), night.mixes.map { it.kind })
        assertEquals(evening.mixes[0], night.mixes[0])
        assertEquals(evening.mixes[2], night.mixes[2])
        assertEquals(evening.at, night.at)
        assertTrue(night.online)
    }

    @Test fun nothingToTellGivesNoSet() = assertNull(null.forNow("me", at("2026-12-24T12:00"), zone) { emptyList() })

    @Test fun theNetworkReplacesAllButThePartOfTheDay() {
        val local = checkNotNull(null.forNow("me", at("2026-12-24T12:00"), zone, build = ::build))
        val fresh = listOf(mix(MixKind.Daily, "daily@1", 60, 30), mix(MixKind.PartOfDay(DayPart.Day), "part@x", 60),
            mix(MixKind.Discover, "discover@1", 100, 30), mix(MixKind.Rewind, "rewind@1", 200))
        val set = local.withNetwork(fresh)
        assertTrue(set.online)
        assertEquals(listOf("daily@1", "part@1", "discover@1", "rewind@1"), set.mixes.map { it.id })
        assertEquals(local.mixes[1], set.mixes[1])
        assertEquals(listOf(fresh[0], fresh[2], fresh[3]), set.mixes - set.mixes[1])
    }

    @Test fun theSetSurvivesARestart() {
        val local = Track("content://media/external/audio/media/7", "Файл", "Кто-то", "Альбом", 3, 4, 5, 6_000)
        val kinds = listOf(MixKind.Daily, MixKind.PartOfDay(DayPart.Night), MixKind.Artist("А, Б"), MixKind.Song("«Песня»", "А"),
            MixKind.Discover, MixKind.Genre("Rock"), MixKind.Rewind)
        val set = MixSet("me", 20_811, DayPart.Night, 123, online = true,
            kinds.mapIndexed { n, kind -> Mix("$n", kind, listOf(local, track(n)), listOf(1, 0)) }, basis = 7)
        assertEquals(set, decodeMixSet(set.encode()))
        assertNull(decodeMixSet(set.encode().dropLast(5)))
        assertNull(decodeMixSet(""))
    }

    @Test fun tracksThatCannotBePlayedLeaveTheMix() {
        val mix = mix(MixKind.Daily, "daily@1", count = 10).copy(lead = (9 downTo 0).toList())
        val rest = checkNotNull(mix.playable { it.title != "Песня 9" && it.title != "Песня 0" })
        assertEquals(8, rest.tracks.size)
        assertEquals(listOf(7, 6, 5, 4, 3, 2, 1, 0), rest.lead)
        assertEquals("Группа 8", rest.artists[0])
        assertNull(mix.playable { it.title > "Песня 2" })
        assertNull(mix(MixKind.Discover, "d", count = 19).playable { true })
    }

    @Test fun theCaptionDoesNotRepeatTheTitle() {
        val tracks = listOf(track(0, "Кино"), track(1, "Алиса feat. Кино"), track(2, "Unknown artist"), track(3, "ДДТ"))
        fun mix(kind: MixKind) = Mix("m", kind, tracks, listOf(0, 1, 2, 3))
        assertEquals(listOf("Алиса", "ДДТ"), mix(MixKind.Artist("Кино")).artists)
        assertEquals(listOf("Кино", "Алиса", "ДДТ"), mix(MixKind.Daily).artists)
    }

    @Test fun coversFillFourBars() {
        assertTrue(mixBars(0).isEmpty())
        assertEquals(listOf(0, 0, 0, 0), mixBars(1).map { it.cover })
        assertEquals(listOf(0, 0, 1, 1), mixBars(2).map { it.cover })
        assertEquals(listOf(0, 0, 1, 2), mixBars(3).map { it.cover })
        assertEquals(listOf(0, 1, 2, 3), mixBars(4).map { it.cover })
    }

    @Test fun theCollectionBecomesTaste() {
        fun row(kind: String, uid: String, data: String) = SyncRow("me", kind, uid, data, 10)
        val rows = listOf(
            row("recording", "a", """{"title":"Раз","artist":"Кино","genre":"Rock; Pop"}"""),
            row("recording", "b", """{"title":"Два","artist":"Unknown artist"}"""),
            row("favorite", "f", """{"recording":"a","created_at":50}"""),
            row("favorite", "late", """{"recording":"b","created_at":5000}"""),
            row("history", "1", """{"recording":"a","played_at":100,"listened_ms":180000,"completed":true}"""),
            row("history", "2", """{"recording":"a","played_at":2000,"listened_ms":180000,"completed":true}"""),
        )
        val cloud = CollectionSnapshot(rows)
        val taste = mixTaste(cloud, 1_000, zone)
        val song = checkNotNull(taste.find(SongKey("раз", "кино")))
        assertEquals("the later listen does not count yet", 1, song.plays)
        assertEquals(50L, song.favoriteAt)
        assertNull("liked only later", taste.find(SongKey("два", "")))
        assertEquals(2L, mixBasis(cloud, 1_000))
        assertEquals(4L, mixBasis(cloud, 6_000))
    }

    @Test fun aMuchFullerHistoryMakesTheSetAgain() {
        assertFalse(fuller(0, 0))
        assertTrue("a set of an earlier version", fuller(40, 0))
        assertFalse(fuller(1_010, 1_000))
        assertTrue(fuller(1_020, 1_000))
        val first = checkNotNull(null.forNow("me", at("2026-12-24T12:00"), zone, 100, ::build))
        assertSame(first, first.forNow("me", at("2026-12-24T12:01"), zone, 104, ::build))
        val again = checkNotNull(first.forNow("me", at("2026-12-24T12:01"), zone, 140, ::build))
        assertEquals(140L to 2, again.basis to built)
    }
}
