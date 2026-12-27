package app.zerodb.player

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class WavePickerTest {
    private val day = 86_400_000L
    private val now = 1_000 * day

    private fun cand(id: Int, artist: String, energy: Float? = null, known: Boolean = false, rank: Long = 0) =
        WaveCandidate(networkTrack(DEEZER, "$id", "Song $id", artist, 180_000), rank, known, energy)

    private fun WavePicker.take(signal: WaveSignal, candidate: WaveCandidate) = signal(candidate.event(now, signal), candidate)

    private fun tasteOf(vararg names: String) =
        WaveTaste(names.associate { artistKey(it) to 1f }, names.associate { artistKey(it) to it }, emptySet())

    private fun choose(
        picker: WavePicker, pool: List<WaveCandidate>, settings: WaveSettings,
        disliked: Set<List<String>> = emptySet(), used: Set<List<String>> = emptySet(), count: Int = 5,
        taste: WaveTaste = WaveTaste(emptyMap(), emptyMap(), emptySet()),
    ) = picker.choose(pool, taste, settings, disliked, used, emptyList(), count)

    @Test
    fun dislikedAndUsedTracksAreNeverChosen() {
        val pool = (1..5).map { cand(it, "Artist $it") }
        val result = choose(WavePicker(Random(1)), pool, WaveSettings(familiarity = WaveFamiliarity.Popular),
            disliked = setOf(pool[0].key), used = setOf(pool[1].key), count = 5)
        assertEquals(3, result.size)
        assertFalse(result.any { it.key == pool[0].key || it.key == pool[1].key })
    }

    @Test
    fun sameArtistIsNotRepeatedWithinThreeTracks() {
        // 6 artists with 2 tracks each: a free artist always exists within the first six picks.
        val pool = (1..12).map { cand(it, "Artist ${it % 6}") }
        val result = choose(WavePicker(Random(7)), pool, WaveSettings(familiarity = WaveFamiliarity.Popular), count = 6)
        assertEquals(6, result.size)
        val artists = result.map { artistKey(it.track.artist) }
        for (i in artists.indices) {
            for (j in i + 1..minOf(i + 3, artists.lastIndex)) {
                assertTrue("repeat at $i and $j", artists[i] != artists[j])
            }
        }
    }

    @Test
    fun favoriteAndDiscoverFilterByKnown() {
        val pool = (1..10).map { cand(it, "Known $it", known = true) } +
            (11..20).map { cand(it, "New $it", known = false) }
        val favorite = choose(WavePicker(Random(2)), pool, WaveSettings(familiarity = WaveFamiliarity.Favorite))
        assertTrue(favorite.size == 5 && favorite.all { it.known })
        val discover = choose(WavePicker(Random(2)), pool, WaveSettings(familiarity = WaveFamiliarity.Discover))
        assertTrue(discover.size == 5 && discover.none { it.known })
    }

    @Test
    fun sleepPrefersQuietAndSportPrefersLoud() {
        val pool = (1..5).map { cand(it, "Quiet $it", energy = .05f) } +
            (6..10).map { cand(it, "Loud $it", energy = .95f) }
        val sleep = choose(WavePicker(Random(3)), pool, WaveSettings(WaveActivity.Sleep, WaveFamiliarity.Popular))
        assertTrue(sleep.all { it.track.artist.startsWith("Quiet") })
        val sport = choose(WavePicker(Random(3)), pool, WaveSettings(WaveActivity.Sport, WaveFamiliarity.Popular))
        assertTrue(sport.all { it.track.artist.startsWith("Loud") })
    }

    @Test
    fun afterSkippingCalmAndFinishingLoudLoudComesFirst() {
        val picker = WavePicker(Random(4))
        for (i in 1..3) picker.take(WaveSignal.Skip, cand(100 + i, "Calm skipped $i", energy = .1f))
        for (i in 1..5) picker.take(WaveSignal.Finish, cand(200 + i, "Loud played $i", energy = .9f))
        val pool = (1..3).map { cand(it, "Calm $it", energy = .1f) } +
            (4..6).map { cand(it, "Loud $it", energy = .9f) }
        val result = choose(picker, pool, WaveSettings(familiarity = WaveFamiliarity.Popular), count = 3)
        assertTrue(result.all { it.track.artist.startsWith("Loud") })
    }

    @Test
    fun skippedArtistFallsBehind() {
        val picker = WavePicker(Random(5))
        picker.take(WaveSignal.Skip, cand(300, "Bad", energy = .5f))
        picker.take(WaveSignal.Skip, cand(301, "Bad", energy = .5f))
        val pool = listOf(cand(1, "Bad", energy = .5f), cand(2, "Good", energy = .5f))
        val result = choose(picker, pool, WaveSettings(familiarity = WaveFamiliarity.Popular), count = 1,
            taste = tasteOf("Bad", "Good"))
        assertEquals("Good", result.single().track.artist)
    }

    @Test
    fun mixContainsKnownAndUnknownTracks() {
        val pool = (1..30).map { cand(it, "Known $it", known = true) } +
            (31..60).map { cand(it, "New $it", known = false) }
        val result = choose(WavePicker(Random(6)), pool, WaveSettings(), count = 9)
        assertEquals(9, result.size)
        // Every third pick is known: slots 2, 5 and 8.
        assertEquals(3, result.count { it.known })
    }

    @Test
    fun mixStaysTheSameWhenTracksAreAddedOneByOne() {
        val picker = WavePicker(Random(6))
        val pool = (1..30).map { cand(it, "Known $it", known = true) } + (31..60).map { cand(it, "New $it") }
        val queue = mutableListOf<WaveCandidate>()
        repeat(9) {
            queue += picker.choose(pool, tasteOf(), WaveSettings(), emptySet(), queue.map { it.key }.toSet(),
                queue.takeLast(8), 1)
        }
        assertEquals(listOf(2, 5, 8), queue.indices.filter { queue[it].known })
    }

    @Test
    fun aKnownTrackThatDoesNotFitTheMoodIsNotForcedIn() {
        val pool = (1..10).map { cand(it, "Known $it", energy = .9f, known = true) } +
            (11..20).map { cand(it, "New $it", energy = .05f) }
        val result = choose(WavePicker(Random(6)), pool, WaveSettings(WaveActivity.Sleep), count = 6)
        assertTrue(result.none { it.known })
    }

    @Test
    fun tracksOfUnknownSoundWaitBehindThoseThatFit() {
        val pool = (1..10).map { cand(it, "Known $it", known = true) } +
            (11..20).map { cand(it, "New $it", energy = .05f) }
        val result = choose(WavePicker(Random(6)), pool, WaveSettings(WaveActivity.Sleep), count = 6)
        assertTrue(result.none { it.known })
    }

    @Test
    fun resultIsFilledWhenOneKindIsMissing() {
        val unknownOnly = (1..10).map { cand(it, "New $it", known = false) }
        assertEquals(6, choose(WavePicker(Random(8)), unknownOnly, WaveSettings(), count = 6).size)
        val knownOnly = (1..10).map { cand(it, "Known $it", known = true) }
        assertEquals(6, choose(WavePicker(Random(8)), knownOnly, WaveSettings(), count = 6).size)
    }

    @Test
    fun recentPlayOutweighsOldOne() {
        val plays = listOf(
            WaveListen("Old", "old song", now - 90 * day),
            WaveListen("New", "new song", now - day),
        )
        val taste = waveTaste(plays, emptyList(), now)
        assertEquals(1f, taste.artists.getValue(artistKey("New")), .001f)
        assertTrue(taste.artists.getValue(artistKey("Old")) < .2f)
        assertTrue(taste.recent.contains(trackKey("new song", "New")))
        assertFalse(taste.recent.contains(trackKey("old song", "Old")))
    }

    @Test
    fun likedTracksCountDoubleAndBlankArtistsAreSkipped() {
        val liked = networkTrack(DEEZER, "9", "Fav", "Liked", 180_000)
        val plays = listOf(WaveListen("Other", "x", now), WaveListen("", "y", now), WaveListen("<unknown>", "z", now))
        val taste = waveTaste(plays, listOf(liked), now)
        assertEquals(1f, taste.artists.getValue(artistKey("Liked")), .001f)
        assertEquals(.5f, taste.artists.getValue(artistKey("Other")), .001f)
        assertFalse(taste.artists.containsKey(""))
        assertEquals(2, taste.artists.size)
    }

    private fun songsOf(vararg artists: String) = waveTaste(
        artists.mapIndexed { n, name -> track("$n", "Любимая $n", name).let { WaveListen(name, it.title, now, it) } },
        emptyList(), now)

    private fun track(id: String, title: String, artist: String, ms: Long = 180_000) = networkTrack(DEEZER, id, title, artist, ms)

    @Test
    fun seedsAreSongsOfDifferentArtists() {
        val seeds = WavePicker(Random(9)).seeds(songsOf("A One", "B Two", "C Three", "A One"), 10)
        assertEquals(setOf("A One", "B Two", "C Three"), seeds.map { it.track.artist }.toSet())
        assertEquals(3, seeds.size)
        assertTrue(WavePicker(Random(9)).seeds(WaveTaste(emptyMap(), emptyMap(), emptySet()), 5).isEmpty())
    }

    @Test
    fun aWelcomeFindBecomesTheNextLandmark() {
        val picker = WavePicker(Random(10))
        val find = cand(400, "Found")
        assertFalse(picker.foundSomething)
        picker.take(WaveSignal.Like, find)
        assertTrue(picker.foundSomething)
        assertEquals("Found", picker.seeds(songsOf("A", "B"), 2).first().track.artist)
        assertFalse("each find is looked around once", picker.foundSomething)
    }

    @Test
    fun aRejectedArtistIsNotALandmark() {
        val picker = WavePicker(Random(10))
        repeat(2) { picker.take(WaveSignal.Skip, cand(401 + it, "A")) }
        assertFalse(picker.seeds(songsOf("A", "B"), 5).any { it.track.artist == "A" })
    }

    @Test
    fun aMoodStartsFromSongsThatSoundLikeIt() {
        val taste = songsOf("Quiet 1", "Quiet 2", "Loud 1", "Loud 2", "Loud 3", "Loud 4")
        val seeds = WavePicker(Random(3)).seeds(taste, 2, wish = 0f) { if (it.artist.startsWith("Quiet")) .02f else .98f }
        assertTrue(seeds.all { it.track.artist.startsWith("Quiet") })
    }

    @Test
    fun whatSeveralLandmarksAdviseComesFirst() {
        val pool = (1..20).map { cand(it, "One $it").copy(sources = mapOf("a\nx" to 1f)) } +
            (21..24).map { cand(it, "Many $it").copy(sources = mapOf("a\nx" to .8f, "b\nx" to .8f, "c\nx" to .8f)) }
        val result = choose(WavePicker(Random(2)), pool, WaveSettings(familiarity = WaveFamiliarity.Discover), count = 4)
        assertTrue(result.all { it.track.artist.startsWith("Many") })
    }

    @Test
    fun aLandmarkWithBadAdviceLosesTrust() {
        val picker = WavePicker(Random(2))
        repeat(3) { picker.take(WaveSignal.Skip, cand(500 + it, "Bad $it").copy(sources = mapOf("a\nx" to 1f))) }
        assertTrue(picker.agreement(cand(1, "X").copy(sources = mapOf("a\nx" to 1f))) <
            picker.agreement(cand(2, "Y").copy(sources = mapOf("b\nx" to 1f))))
    }

    @Test
    fun versionsAreOfferedOnlyToThoseWhoPlayThem() {
        fun named(id: String, title: String, artist: String, ms: Long = 180_000) = WaveCandidate(track(id, title, artist, ms))
        val pool = listOf(named("1", "Song (Sped Up)", "A"), named("2", "Song カラオケ", "B"), named("3", "Tune (Live at Home)", "C"),
            named("4", "Skit", "D", 20_000), named("5", "Live Forever", "E"), named("6", "Cover Me", "F"))
        val settings = WaveSettings(familiarity = WaveFamiliarity.Discover)
        assertEquals(setOf("E", "F"), choose(WavePicker(Random(1)), pool, settings, count = 6).map { it.track.artist }.toSet())
        val slow = listOf("X (slowed)", "Y (super slowed)").mapIndexed { n, title -> track("9$n", title, "S$n") }
        val taste = waveTaste(emptyList(), slow, now)
        assertEquals(setOf(TrackVersion.Speed), taste.versions)
        assertTrue(choose(WavePicker(Random(1)), pool, settings, count = 6, taste = taste).any { it.track.artist == "A" })
    }

    @Test
    fun oneSongComesInOneVersion() {
        val used = setOf(trackKey("Песня", "Группа"))
        val pool = listOf(WaveCandidate(track("1", "Песня (Remastered 2011)", "Группа")), WaveCandidate(track("2", "Другая", "Группа 2")))
        assertEquals(listOf("Другая"), choose(WavePicker(Random(1)), pool, WaveSettings(), used = used).map { it.track.title })
    }

    @Test
    fun newMusicGivesWayWhenItIsSkipped() {
        val pool = (1..30).map { cand(it, "Known $it", known = true) } + (31..60).map { cand(it, "New $it") }
        val picker = WavePicker(Random(6))
        repeat(5) { picker.take(WaveSignal.Skip, cand(700 + it, "Чужая $it")) }
        assertTrue(choose(picker, pool, WaveSettings(), count = 9).count { it.known } >= 5)
    }

    /** The same example is checked by pick_tests.rs of the desktop: both programs follow one set of rules. */
    @Test
    fun desktopAndPhoneAgree() {
        val text = javaClass.getResourceAsStream("/wave_parity.json")!!.readBytes().decodeToString()
        val root = Json.parseToJsonElement(text).jsonObject
        val at = root.getValue("now").jsonPrimitive.long
        fun JsonElement.objects(name: String) = jsonObject[name]?.jsonArray.orEmpty().map { it.jsonObject }
        fun JsonElement.word(name: String) = jsonObject[name]?.jsonPrimitive?.contentOrNull
        fun JsonElement.floats(name: String) = jsonObject[name]?.jsonObject.orEmpty().mapValues { it.value.jsonPrimitive.float }
        fun JsonElement.keys(name: String) = jsonObject[name]?.jsonArray.orEmpty()
            .map { key -> key.jsonArray.map { it.jsonPrimitive.content } }

        fun memory(case: JsonObject) = WaveMemory(null).apply {
            for (e in case.objects("events")) add(WaveEvent(
                e.getValue("at").jsonPrimitive.long, e.word("signal")?.let(WaveSignal::valueOf),
                e.word("title")!!, e.word("artist")!!, e.word("energy")?.toInt(), e.word("known")?.toBoolean(),
                e.word("part")?.toInt(), e.word("seconds")?.toInt(), e.keys("sources").map { SongKey(it[0], it[1]) },
            ))
        }
        fun candidate(c: JsonObject, id: Int) = WaveCandidate(
            networkTrack(DEEZER, "$id", c.word("title")!!, c.word("artist")!!, 180_000),
            c.word("rank")?.toLong() ?: 0, c.word("known").toBoolean(), c.word("energy")?.toFloat(),
            c.floats("sources"), c.word("resting").toBoolean(),
        )
        fun close(expected: Map<String, Float>, got: Map<String, Float>, name: String) {
            assertEquals(name, expected.keys, got.keys)
            expected.forEach { (key, value) -> assertEquals("$name $key", value, got.getValue(key), .001f) }
        }

        for (case in root.objects("profiles")) {
            val name = case.word("name")!!
            val expected = case.getValue("expect")
            val got = memory(case).profile(at)
            close(expected.floats("artists"), got.artists, name)
            close(expected.floats("trust"), got.trust, name)
            assertEquals(name, expected.jsonObject.getValue("rejected").jsonArray.map { it.jsonPrimitive.content }.toSet(),
                got.rejected)
            val energy = expected.word("energy")?.toFloat()
            assertEquals(name, energy == null, got.energy == null)
            if (energy != null) assertEquals(name, energy, got.energy!!, .001f)
            close(
                listOf("strength", "known_share", "explore_share").associateWith { expected.word(it)!!.toFloat() },
                mapOf("strength" to got.strength, "known_share" to got.knownShare, "explore_share" to got.exploreShare), name)
            assertEquals(name, expected.word("run")!!.toInt(), got.run)
        }
        for (case in root.objects("picks")) {
            val t = case.getValue("taste")
            val songs = t.floats("weights").entries.associate { (id, weight) ->
                val (title, artist) = id.split("\n")
                SongKey(title, artist) to WaveSong(track(id, title, artist), weight)
            }
            val taste = WaveTaste(t.floats("artists"), emptyMap(), t.keys("lately").toSet(), songs, emptySet(),
                t.keys("just_now").toSet())
            val pool = case.objects("pool").mapIndexed { n, c -> candidate(c, n) }
            val before = case.objects("before").mapIndexed { n, c -> candidate(c, 900 + n) }
            val picker = WavePicker(Random(1), memory(case).profile(at), case.word("salt")!!.toLong())
            val got = picker.choose(pool, taste, WaveSettings.restore(case.word("settings")), emptySet(),
                before.map { it.key }.toSet(), before, case.word("count")!!.toInt())
            assertEquals(case.word("name"), case.getValue("expect").jsonArray.map { it.jsonPrimitive.content },
                got.map { it.track.title })
        }
    }

    private fun quickSkip(picker: WavePicker, candidate: WaveCandidate) =
        picker.signal(candidate.event(now, WaveSignal.Skip, 5_000L to 180_000L), candidate)

    private fun past(ago: Long, signal: WaveSignal, artist: String, energy: Int? = null, seconds: Int? = null,
                     known: Boolean? = null) =
        WaveEvent(now - ago, signal, "t", artist, energy, known, seconds = seconds)

    private fun profileOf(vararg events: WaveEvent, at: Long = now) =
        WaveMemory(null).apply { events.forEach { add(it) } }.profile(at)

    private val hour = 3_600_000L

    @Test
    fun whatTheListenerDoesWeighsMoreThanButtons() {
        val artists = profileOf(
            past(0, WaveSignal.Like, "like"), past(0, WaveSignal.Finish, "full"),
            past(0, WaveSignal.Skip, "at once", seconds = 5), past(0, WaveSignal.Skip, "soon", seconds = 20),
            past(0, WaveSignal.Skip, "late", seconds = 60),
        ).artists
        fun a(name: String) = artists.getValue(name)
        assertTrue(a("full") > a("like") && a("like") > 0)
        assertTrue(a("at once") < a("soon") && a("soon") < a("late") && a("late") < 0)
        assertTrue(-a("at once") > a("like"))
        val rejected = Array(8) { past(hour, WaveSignal.Finish, "x") } + past(0, WaveSignal.Dislike, "x")
        assertTrue("x" in profileOf(*rejected).rejected)
        assertFalse("x" in profileOf(*rejected, at = now + WAVE_SESSION_MS).rejected)
    }

    @Test
    fun aSittingFadesSmoothlyAndLongTasteStays() {
        val event = past(0, WaveSignal.Finish, "a", energy = 90)
        fun at(hours: Int) = profileOf(event, at = now + hours * hour)
        val artist = listOf(0, 2, 5, 7, 48).map { at(it).artists.getValue("a") }
        assertTrue(artist.zipWithNext().all { it.first > it.second })
        assertTrue(artist[2] - artist[3] < .1f && artist[4] > .2f)
        assertTrue(at(0).strength > at(2).strength && at(2).strength > at(5).strength)
        assertEquals(null, at(48).energy)
    }

    @Test
    fun anEmptySittingTakesTheUsualEnergyOfTheHour() {
        fun on(days: Int) = past(days * day, WaveSignal.Finish, "a", energy = 20)
        val usual = profileOf(on(3), on(2), on(1))
        assertEquals(.2f, usual.energy!!, .001f)
        assertTrue(usual.strength < 1)
        assertEquals(null, profileOf(on(2), on(1)).energy)
        assertEquals(null, profileOf(on(3), on(2), on(1), at = now + 12 * hour).energy)
    }

    @Test
    fun threeQuickSkipsChangeDirection() {
        fun by(id: Int, song: String) = cand(id, "Miss $id").copy(sources = mapOf("$song\nx" to 1f))
        val picker = WavePicker(Random(1))
        quickSkip(picker, by(1, "a"))
        quickSkip(picker, by(2, "a"))
        val two = picker.agreement(by(9, "a"))
        assertFalse(picker.foundSomething)
        quickSkip(picker, by(3, "b"))
        assertTrue(picker.foundSomething)
        assertTrue(two - picker.agreement(by(9, "a")) > .05f)
        picker.seeds(songsOf("A"), 2)
        assertFalse(picker.foundSomething)
    }

    @Test
    fun exploringIsSpreadAndFollowsHowItIsReceived() {
        val pool = (1..30).map { cand(it, "Usual $it").copy(sources = mapOf("a\nx" to 1f, "b\nx" to 1f)) } +
            (31..60).map { cand(it, "Far $it") }
        fun places(picker: WavePicker) = choose(picker, pool, WaveSettings(), count = 20)
            .withIndex().filter { it.value.track.artist.startsWith("Far") }.map { it.index }
        val usual = places(WavePicker(Random(4)))
        assertTrue("$usual", usual.size in 4..8 && usual.zipWithNext().all { it.second > it.first + 1 })
        val picker = WavePicker(Random(4))
        repeat(6) { picker.take(WaveSignal.Skip, cand(500 + it, "Other $it")) }
        assertTrue(places(picker).size < usual.size)
        fun share(signal: WaveSignal) = profileOf(*Array(20) { past(0, signal, "n", known = false) }).exploreShare
        assertEquals(.45f, share(WaveSignal.Finish), .001f)
        assertEquals(.15f, share(WaveSignal.Skip), .001f)
    }

    @Test
    fun neighboursDoNotComeFromTheSameAdvisers() {
        val pool = (0..2).map { cand(it, "Same $it").copy(sources = mapOf("a\nx" to 1f, "b\nx" to .9f)) } +
            cand(9, "Other").copy(sources = mapOf("c\nx" to 1f, "d\nx" to .9f))
        for (seed in 1..19) {
            val got = choose(WavePicker(Random(seed)), pool, WaveSettings(familiarity = WaveFamiliarity.Discover), count = 2)
            assertTrue(got.any { it.track.artist == "Other" })
        }
    }

    @Test
    fun noiseDependsOnTheSongAndSaltOnly() {
        assertEquals(waveNoise(7, "Song", "Band"), waveNoise(7, " song ", "Band feat. Guest"))
        assertTrue(waveNoise(7, "Song", "Band") != waveNoise(8, "Song", "Band"))
        assertTrue((0L..199L).all { waveNoise(it, "Song", "Band") in 0f..<.15f })
    }

    @Test
    fun memoryKeepsHabitsAndLetsSongsRest() {
        val memory = WaveMemory(null)
        fun add(signal: WaveSignal?, title: String, artist: String, daysAgo: Int) =
            memory.add(WaveEvent(now - daysAgo * day, signal, title, artist))
        repeat(3) { add(WaveSignal.Finish, "Хорошая $it", "Друг", 1) }
        add(WaveSignal.Skip, "Раз", "Чужой", 1)
        add(WaveSignal.Skip, "Раз", "Чужой", 40)
        add(WaveSignal.Skip, "Давно", "Далёкий", 100)
        add(null, "Просто", "Кто-то", 5)
        val habits = memory.habits(now)
        assertTrue(habits.getValue("друг") > .3f && habits.getValue("чужой") < -.2f)
        assertTrue(habits.getValue("далёкий") > habits.getValue("чужой"))
        val resting = memory.resting(now)
        assertTrue(resting(SongKey("раз", "чужой"), true))
        assertTrue(resting(SongKey("просто", "кто-то"), false))
        assertFalse(resting(SongKey("просто", "кто-то"), true))
        assertFalse(resting(SongKey("давно", "далёкий"), false))
        assertEquals(setOf(SongKey("раз", "чужой")), memory.unwanted(now))
        val file = java.io.File.createTempFile("memory", ".tsv")
        try {
            WaveMemory(file).save(memory.lines())
            assertEquals(memory.lines(), WaveMemory(file).lines())
            file.writeText("broken\n" + memory.lines().first())
            assertEquals(1, WaveMemory(file).lines().size)
        } finally {
            file.delete()
        }
    }
}
