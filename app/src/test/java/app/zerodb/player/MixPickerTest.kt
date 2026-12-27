package app.zerodb.player

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** The same cases as in pick_tests.rs of the desktop. */
class MixPickerTest {
    private val zone = ZoneOffset.ofHours(3)
    private val now = 1_790_000_000_000
    private val day = 86_400_000L

    private inner class World {
        val rows = ArrayList<MixRow>()
        val listens = ArrayList<MixListen>()
        val disliked = HashSet<SongKey>()

        fun song(title: String, artist: String, genre: String = "", playable: Boolean = true, local: Boolean = false,
                 likedDaysAgo: Int? = null): Int {
            val track = networkTrack(YOUTUBE, "id${rows.size}", title, artist, 200_000)
            rows += MixRow(track, genre, likedDaysAgo?.let { now - it * day }, playable, local)
            return rows.lastIndex
        }

        fun heardAt(row: Int, at: Long, ms: Long = 200_000, completed: Boolean = true) {
            listens += MixListen(row, at, ms, completed)
        }

        /** Finished [count] times, once a day, the last time [daysAgo] days ago. */
        fun heard(row: Int, count: Int, daysAgo: Int) = repeat(count) { heardAt(row, now - (daysAgo + it) * day - row * 1000L) }

        fun taste() = MixTaste(now, zone, rows, listens, disliked)
        fun mixes(net: MixAnswers? = null, part: DayPart = DayPart.Night) =
            taste().let { assembleMixes(it, it.plan(), net, part) }
    }

    private fun crowd(artists: Int, each: Int, times: Int) = World().apply {
        for (a in 0 until artists) for (s in 0 until each) {
            heard(song("Песня $a-$s", "Группа $a", if (a % 2 == 0) "Rock" else "Jazz"), times, a % 5)
        }
    }

    private fun deezer(id: Int, title: String, artist: String) = networkTrack(DEEZER, "$id", title, artist, 200_000)

    private fun network(taste: MixTaste) = MixAnswers(taste.plan().seeds.withIndex().associate { (n, seed) ->
        seed.first to MixNet(
            own = List(12) { deezer(n * 1000 + 500 + it, "Хит $n-$it", seed.second) to 1.0 },
            related = List(40) { deezer(n * 1000 + it, "Новая $n-$it", "Похожая $n-${it / 5}") to 1.0 },
        )
    })

    private fun MixDraft.repeatsArtist() = picks.zipWithNext().any { (a, b) -> a.key.artist == b.key.artist }

    @Test fun mainArtistOfCombinedNames() {
        for ((name, main) in listOf("Кино, Алиса" to "Кино", "Drake feat. Rihanna" to "Drake",
            "Drake ft. Rihanna, Future" to "Drake", "A (feat. B)" to "A", "Tyler, The Creator" to "Tyler, The Creator",
            "Tyler, The Creator feat. X" to "Tyler, The Creator", "Earth, Wind & Fire" to "Earth, Wind & Fire",
            "Simon & Garfunkel" to "Simon & Garfunkel", "Кино - Topic" to "Кино", "" to "")) assertEquals(main, mainArtist(name))
        assertEquals(songKey("one [live]", "a"), songKey("One (feat. X) [Live]", "A feat. X"))
        assertEquals("Rock", firstGenre("Rock; Pop"))
        assertEquals("", firstGenre("Other"))
    }

    @Test fun tooLittleHistoryGivesNothing() {
        val world = crowd(3, 3, 1)
        repeat(30) { world.heardAt(0, now - it * 1000, 5_000, completed = false) }
        assertTrue(world.mixes().isEmpty())
        assertTrue(World().mixes().isEmpty())
    }

    @Test fun oneDayGivesOneSet() {
        fun ids() = crowd(12, 5, 3).mixes().map { mix -> mix.id to mix.picks.map { it.key } }
        assertTrue(ids().isNotEmpty())
        assertEquals(ids(), ids())
    }

    @Test fun everyMixKeepsTheRules() {
        val world = crowd(14, 6, 3)
        for (net in listOf(null, network(world.taste()))) {
            val mixes = world.mixes(net)
            assertTrue(mixes.size >= 5)
            assertEquals(mixes.map { it.kind.rank }.sorted(), mixes.map { it.kind.rank })
            assertEquals(mixes.size, mixes.distinctBy { it.id }.size)
            for (mix in mixes) {
                assertTrue(mix.id, mix.picks.size in MIX_MIN..MIX_SIZE)
                if (mix.picks.any { it.fromNet }) assertTrue(mix.id, mix.picks.size >= MIX_MIN_NET)
                assertEquals(mix.id, mix.picks.size, mix.picks.distinctBy { it.key }.size)
                assertEquals(mix.picks.indices.toList(), mix.lead.sorted())
                if (mix.kind !is MixKind.Artist) {
                    assertTrue(mix.id, mix.picks.groupingBy { it.key.artist }.eachCount().values.max() <= 4)
                    assertFalse(mix.id, mix.repeatsArtist())
                }
            }
            for ((i, a) in mixes.withIndex()) for (b in mixes.drop(i + 1)) {
                val common = a.picks.count { pick -> b.picks.any { it.key == pick.key } }
                assertTrue("${a.id} ${b.id}", common < .6 * minOf(a.picks.size, b.picks.size))
            }
        }
    }

    @Test fun dailyIsMostlyFamiliar() {
        val world = crowd(12, 5, 3)
        val daily = world.mixes(network(world.taste())).first()
        assertEquals(MixKind.Daily, daily.kind)
        assertEquals(MIX_SIZE, daily.picks.size)
        assertEquals(9, daily.picks.count { it.fromNet })
        assertEquals(MIX_SIZE, world.mixes().first().picks.size)
    }

    @Test fun recentAndFinishedListensWeighMore() {
        val world = World()
        val recent = world.song("Недавняя", "X")
        val old = world.song("Давняя", "Y")
        val partial = world.song("Недослушанная", "Z")
        world.heard(recent, 3, 0)
        world.heard(old, 3, 45)
        repeat(3) { world.heardAt(partial, now - it * day, 60_000, completed = false) }
        val taste = world.taste()
        val love = listOf(recent, partial, old).map { row ->
            taste.love(taste.songs.first { it.row === world.rows[row] })
        }
        assertEquals(love.sortedDescending(), love)
        assertEquals(3, love.toSet().size)
    }

    @Test fun skippedDislikedAndUnplayableTracksAreLeftOut() {
        val world = crowd(10, 3, 3)
        val skipped = world.song("Пропуск", "Группа 0", "Rock", likedDaysAgo = 1)
        repeat(6) { world.heardAt(skipped, now - it * day, 12_000, completed = false) }
        val disliked = world.song("Дизлайк", "Группа 1", "Rock", likedDaysAgo = 1)
        world.disliked += songForms("Дизлайк", "Группа 1")
        val silent = world.song("Не сыграть", "Группа 1", "Rock", playable = false)
        world.heard(silent, 9, 0)
        val left = listOf(skipped, disliked, silent).map { world.rows[it].track }
        val mixes = world.mixes()
        assertTrue(mixes.isNotEmpty())
        assertTrue(mixes.flatMap { it.picks }.none { it.track in left })
    }

    @Test fun copiesOfOneSongAreOneSong() {
        val world = World()
        val net = world.song("Общая", "Дуэт, Гость")
        val file = world.song("общая", "Дуэт", local = true)
        world.heard(net, 5, 0)
        val song = world.taste().songs.single()
        assertSame(world.rows[file], song.row)
        assertEquals(5, song.plays)
    }

    @Test fun artistMixesStartFromTheFavouriteOne() {
        val world = crowd(12, 5, 2)
        repeat(10) { world.heard(world.song("Звезда $it", "Звезда feat. Гость", "Pop"), 5, 0) }
        val mixes = world.mixes(network(world.taste())).filter { it.kind is MixKind.Artist }
        assertEquals(3, mixes.distinctBy { it.kind }.size)
        assertEquals(MixKind.Artist("Звезда"), mixes.first().kind)
        assertTrue(mixes.first().picks.count { it.key.artist == "звезда" } in 3..12)
        assertFalse(mixes.first().repeatsArtist())
    }

    @Test fun artistMixIsAboutTheArtist() {
        val world = crowd(8, 3, 4)
        val taste = world.taste()
        val alias = List(8) { deezer(9000 + it, "Как другая $it", "Псевдоним") to 1.0 }
        val mixes = world.mixes(MixAnswers(network(taste).artists.mapValues { MixNet(alias, it.value.related) }))
            .filter { it.kind is MixKind.Artist }
        assertTrue(mixes.isNotEmpty())
        for (mix in mixes) {
            val artist = (mix.kind as MixKind.Artist).name.lowercase()
            assertEquals(artist, mix.picks[0].key.artist)
            assertTrue(mix.picks.count { it.key.artist == artist || it.key.artist == "псевдоним" } >= 5)
            assertTrue(mix.picks.count { !it.fromNet && it.key.artist != artist } <= 5)
            assertEquals(MIX_SIZE, mix.picks.size)
            assertEquals(0, mix.lead[0])
            assertTrue(mix.picks[mix.lead[1]].fromNet)
        }
    }

    @Test fun songMixStartsWithTheSong() {
        val world = crowd(12, 5, 4)
        val seed = world.song("Затравка", "Новичок", "Rock", likedDaysAgo = 1)
        repeat(6) { world.heardAt(seed, now - it * 3_600_000) }
        // The artist is not strong enough for an own mix while others have more, or takes it: then the song is not repeated.
        val plan = world.taste().plan()
        val mixes = world.mixes()
        val songs = mixes.mapNotNull { it.kind as? MixKind.Song }
        val artists = mixes.mapNotNull { (it.kind as? MixKind.Artist)?.name }
        assertTrue(songs.none { it.artist in artists })
        assertTrue(plan.songs.size <= 2)
        for (mix in mixes.filter { it.kind is MixKind.Song }) {
            assertEquals((mix.kind as MixKind.Song).title, mix.picks[0].track.title)
            assertEquals(0, mix.lead[0])
        }
        assertTrue(songs.isNotEmpty())
    }

    @Test fun aFreshLikeBecomesASongMix() {
        val world = crowd(12, 5, 2)
        world.song("Новый лайк", "Новичок", "Rock", likedDaysAgo = 1)
        val mix = world.mixes().first { it.kind is MixKind.Song }
        assertEquals(MixKind.Song("Новый лайк", "Новичок"), mix.kind)
        assertEquals("Новый лайк", mix.picks[0].track.title)
    }

    @Test fun discoverHasOnlyUnknownTracks() {
        val world = crowd(12, 5, 3)
        world.heard(world.song("Новая 0-0", "Похожая 0-0"), 1, 3)
        world.song("Новая 0-5", "Похожая 0-1")
        val mix = world.mixes(network(world.taste())).first { it.kind == MixKind.Discover }
        assertTrue(mix.picks.all { it.fromNet })
        assertTrue(mix.picks.none { it.key.title == "новая 0-0" || it.key.title == "новая 0-5" })
        assertTrue(world.mixes().none { it.kind == MixKind.Discover })
    }

    @Test fun aSongMixFollowsTheRadioOfTheSong() {
        val world = crowd(12, 5, 2)
        world.song("Новый лайк", "Новичок", "Rock", likedDaysAgo = 1)
        val seed = world.taste().plan().songs.first { it.key.title == "новый лайк" }
        val radio = List(40) { networkTrack(YOUTUBE_MUSIC, "radio$it", "Похожая песня $it", "Артист ${it / 2}", 200_000) }
        val mix = world.mixes(MixAnswers(network(world.taste()).artists, mapOf(seed.key to radio)))
            .first { it.kind == MixKind.Song("Новый лайк", "Новичок") }
        assertEquals("Новый лайк", mix.picks[0].track.title)
        assertEquals(MIX_SIZE, mix.picks.size)
        assertTrue(mix.picks.count { it.track in radio } >= 15)
    }

    @Test fun newMusicIsWhatSeveralSongsLeadTo() {
        val world = crowd(12, 5, 3)
        val shared = List(30) { networkTrack(YOUTUBE_MUSIC, "shared$it", "Общая $it", "Общий ${it / 2}", 200_000) }
        val radios = world.taste().plan().radios.withIndex().associate { (n, song) ->
            song.key to List(20) { networkTrack(YOUTUBE_MUSIC, "one$n-$it", "Одиночка $n-$it", "Редкий $n-$it", 200_000) } + shared
        }
        val mix = world.mixes(MixAnswers(emptyMap(), radios)).first { it.kind == MixKind.Discover }
        assertTrue(mix.picks.count { it.track in shared } >= 15)
    }

    @Test fun unwantedVersionsAndKnownSongsUnderOtherNamesAreNotNew() {
        val world = crowd(12, 5, 3)
        world.heard(world.song("Cubibibism", "Angel"), 1, 3)
        val bad = listOf("Karaoke hit (カラオケ)" to "X", "Song (Sped Up)" to "Y", "きゅびずむ - Cubibibism" to "Angel", "Intro" to "Z")
            .mapIndexed { n, (title, artist) -> networkTrack(YOUTUBE_MUSIC, "bad$n", title, artist, if (n == 3) 20_000 else 200_000) }
        val good = List(150) { networkTrack(YOUTUBE_MUSIC, "good$it", "Хорошая $it", "Новый ${it / 2}", 200_000) }
        val radios = world.taste().plan().radios.associate { it.key to bad + good }
        val mix = world.mixes(MixAnswers(emptyMap(), radios)).first { it.kind == MixKind.Discover }
        assertTrue(mix.picks.none { it.track in bad })
    }

    @Test fun aShortAnswerLeavesALocalMix() {
        val world = crowd(4, 3, 3)
        val related = listOf(deezer(1, "Новая", "Похожая") to 1.0, deezer(2, "Новая 2", "Похожая 2") to 1.0)
        val mixes = world.mixes(MixAnswers(mapOf(world.taste().plan().seeds[0].first to MixNet(emptyList(), related))))
        assertTrue(mixes.isNotEmpty())
        assertTrue(mixes.none { mix -> mix.picks.any { it.fromNet } })
    }

    @Test fun genreNeedsEnoughMaterial() {
        val world = crowd(12, 5, 2)
        val genre = checkNotNull(world.taste().plan().genre)
        repeat(60) { world.song("Запас $it", "Другая ${it / 3}", "$genre; Прочее") }
        val mix = world.mixes().first { it.kind is MixKind.Genre }
        assertTrue(mix.picks.size >= 15)
        assertTrue(mix.picks.distinctBy { it.key.artist }.size >= 4)
        val unknown = World().apply { repeat(60) { heard(song("Песня $it", "Группа ${it / 5}"), 2, 0) } }
        assertTrue(unknown.mixes().none { it.kind is MixKind.Genre })
    }

    @Test fun partOfDayOnlyWhenItDiffers() {
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        fun at(date: LocalDate, hour: Int) = date.atTime(hour, 0).toInstant(zone).toEpochMilli()
        fun world(separate: Boolean, days: Int = 5) = World().apply {
            for (a in 0 until 10) for (s in 0 until 4) {
                val row = song("П $a-$s", "И $a")
                for (d in 1..days) {
                    val morning = if (separate) a < 5 else (a + s + d) % 2 == 0
                    heardAt(row, at(today.minusDays(d.toLong()), if (morning) 8 else 20) + row * 60_000L)
                }
            }
        }
        fun heard(world: World, part: DayPart) = world.taste().heardIn(part)
        assertTrue(heard(world(true), DayPart.Morning)!!.all { it.first.key.artist < "и 5" })
        assertTrue(heard(world(true), DayPart.Evening)!!.all { it.first.key.artist >= "и 5" })
        assertNull(heard(world(true), DayPart.Night))
        assertNull(heard(world(false), DayPart.Morning))
        assertNull("two days are not a habit", heard(world(true, days = 2), DayPart.Morning))
    }

    @Test fun rewindIsOldAndFrequent() {
        val world = crowd(10, 3, 3)
        val old = List(9) { world.song("Старая $it", "Прошлое ${it / 3}") }
        old.forEach { world.heard(it, 4, 90) }
        world.heard(world.song("Старая редкая", "Прошлое 9"), 1, 90)
        val mix = world.mixes().last()
        assertEquals(MixKind.Rewind, mix.kind)
        assertEquals(old.map { world.rows[it].track }.toSet(), mix.picks.map { it.track }.toSet())
    }

    @Test fun spreadUsesOthersBeforeRepeating() {
        fun pick(artist: String, n: Int) = MixPick(deezer(n + 1, "$n", artist), SongKey("$n", artist), 1.0, false)
        repeat(60) { seed ->
            val list = List(6) { pick("a", it) } + List(3) { pick("b", it) } + List(2) { pick("c", it) }
            val result = spread(list, null, MixChance("$seed"))
            assertEquals(11, result.size)
            assertTrue(result.zipWithNext().all { (a, b) -> a.key.artist != b.key.artist })
        }
        assertEquals("b", spread(listOf(pick("a", 1), pick("b", 2)), "a", MixChance("3"))[0].key.artist)
    }
}
