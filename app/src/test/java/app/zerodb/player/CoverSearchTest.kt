package app.zerodb.player

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/** The cases of names are those of the desktop: `metadata/tests/matching.rs` and `core/src/enrich.rs`. */
class CoverSearchTest {
    private fun answer(name: String) =
        Json.parseToJsonElement(checkNotNull(javaClass.getResource("/covers/$name.json")).readText()).jsonObject

    private fun pairs(title: String, artist: String) = SongName(title, artist).variants().map { it.title to it.artist }

    @Test fun namesAreComparedWithoutDecoration() {
        for ((raw, plain) in listOf("Daft Punk feat. Pharrell Williams" to "daft punk", "Song (ft. Someone)" to "song",
            "Song - feat. X" to "song", "Café Déjà-Vu" to "cafe deja vu", "Don't Stop Me Now" to "dont stop me now",
            "AC/DC" to "ac dc", "  Lots   of   space  " to "lots of space", "Left Behind" to "left behind",
            "Йога, ёж" to "йога ёж", "綺羅" to "綺羅")) assertEquals(plain, plainName(raw))
        for ((raw, plain) in listOf("Hey Jude - Remastered 2015" to "Hey Jude", "Hey Jude (Remastered)" to "Hey Jude",
            "Song (feat. X)" to "Song (feat. X)", "Song - Part - Live" to "Song - Part")) assertEquals(plain, withoutVersion(raw))
        assertTrue("a word of the title is not a version", versions("Live and Let Die").isEmpty())
        assertEquals(versions("Song (Live)"), versions("Song - Live at Wembley"))
        assertTrue(versions("Song - Remastered 2011").isEmpty())
    }

    @Test fun scoresAreThoseOfTheDesktop() {
        val song = SongName("Hey Jude", "The Beatles", 431_000)
        fun off(ms: Long) = matchScore(song, song.copy(durationMs = 431_000 + ms))
        for ((ms, score) in listOf(0L to 1f, 2_000L to 1f, 8_500L to .9f, 15_000L to .8f, 40_000L to .8f))
            assertEquals(score, off(ms), 1e-4f)
        assertEquals(1f, matchScore(song, song.copy(title = "Hey Jude - Remastered 2015")), 1e-4f)
        assertEquals(.35f, matchScore(SongName("Harder, Better, Faster, Stronger", "Daft Punk", 224_000),
            SongName("Harder Better Faster Stronger (Live)", "Daft Punk", 259_000)), 1e-4f)
        assertEquals(0f, similarity("", ""), 0f)
    }

    @Test fun onlyTheSameSongIsTaken() {
        val song = SongName("Hello", "Adele", 295_000, isrc = "GB-BKS-15-00214")
        fun taken(vararg found: SongName) = surest(song, found.toList()) { it }
        val right = SongName("Hello (feat. Nobody)", "Adele", 296_000)
        assertEquals(right, taken(SongName("Hello", "Lionel Richie", 295_000), right, SongName("Hello (Live)", "Adele", 295_000)))
        assertNull("another length is another recording", taken(right.copy(durationMs = 330_000)))
        assertNull(taken(SongName("Hello Again", "Neil Diamond", 295_000)))
        val coded = SongName("Bonjour", "?", 300_000, "gbbks1500214")
        assertEquals("the code decides", coded, taken(coded))
        assertNull("but not for another length", taken(coded.copy(durationMs = 320_000)))
        assertEquals("without a length the names are enough", right, surest(song.copy(durationMs = 0), listOf(right)) { it })
    }

    @Test fun uploadsAreCleanedOfNoise() {
        assertEquals(listOf("Song" to "Band"), pairs("Song", "Band"))
        assertEquals(listOf("Star Shopping" to "lil peep"), pairs("Star Shopping (slowed + reverb)", "lil_peep_official"))
        assertEquals(listOf("Song" to "Artist"), pairs("Song w/ Friend [prod. by X]", "ArtistVEVO"))
        assertEquals(listOf("Song" to "Band"), pairs("Song", "Band.Official"))
        assertEquals(listOf("Song" to "Official"), pairs("Song", "Official"))
        assertEquals(listOf("Instant Crush" to "Daft Punk"), pairs("Instant Crush (Official Video) ft. Julian Casablancas", "Daft Punk"))
        assertEquals(listOf("Song" to "Band"), pairs("Song | Official Channel", "Band - Topic"))
        assertEquals(listOf("Song" to "Band"), pairs("\"Song\" 🔥", "Band"))
        assertEquals("the version is needed for comparing", listOf("Song (Live)" to "Band"), pairs("Song (Live)", "Band"))
        assertTrue("Get Lucky" to "Daft Punk" in pairs("Get Lucky [Original Version] - Daft Punk", "DJ KB"))
        assertEquals(listOf("Snow Strippers" to "Just Your Doll", "Just Your Doll" to "Snow Strippers"),
            pairs("Just Your Doll - Snow Strippers", "Неизвестный исполнитель"))
        assertEquals("nothing to ask about", emptyList<Any>(), pairs("Track 01", "<unknown>"))
    }

    @Test fun answersOfCatalogsAreRead() {
        val itunes = itunesCover(answer("itunes"), SongName("Дорадура", "Dora", 134_000))
        assertEquals("is1-ssl.mzstatic.com", itunes?.host)
        assertTrue("$itunes", itunes.toString().endsWith("/600x600bb.jpg"))
        assertNull(itunesCover(answer("itunes"), SongName("Втюрилась", "Dora", 134_000)))
        assertEquals("the recording of the right length", "a14d02eb-b5df-4a36-a4f7-d27793efe551",
            musicBrainzRelease(answer("musicbrainz"), SongName("One More Time", "Daft Punk", 203_000)))
        assertNull(musicBrainzRelease(answer("musicbrainz"), SongName("One More Time", "Daft Punk", 250_000)))
        assertEquals("/d3064940c131a7633c9db14562208928.1000x1000x1.png",
            geniusCover(answer("genius"), SongName("Дорадура (Dorafool)", "Дора (Dora)", 134_000))?.encodedPath)
        assertNull(geniusCover(answer("genius"), SongName("Дорадура (Dorafool)", "Кто-то", 134_000)))
    }

    @Test fun catalogsAreAskedInTurn() = runBlocking {
        val asked = mutableListOf<Pair<CoverCatalog, String>>()
        val song = SongName("Band - Song (Official Video)", "Uploader", 100_000)
        val image = ByteArray(1)
        val found = findCover(song) { catalog, variant ->
            asked += catalog to variant.title
            when {
                catalog == CoverCatalog.ITunes -> throw IOException()
                catalog == CoverCatalog.Genius && variant.artist == "Band" -> image
                else -> null
            }
        }
        assertSame(image, found.image)
        assertEquals("one that fails is not asked again", 1, asked.count { it.first == CoverCatalog.ITunes })
        assertEquals(listOf(CoverCatalog.Deezer, CoverCatalog.ITunes, CoverCatalog.MusicBrainz, CoverCatalog.Genius),
            asked.take(4).map { it.first })
        assertTrue("absence is remembered only when all have answered", findCover(song) { _, _ -> null }.complete)
        assertFalse(findCover(song) { catalog, _ -> if (catalog == CoverCatalog.Genius) throw IOException() else null }.complete)
    }

    @Test fun framesOfVideosAreToBeReplaced() {
        fun frame(provider: String, art: String) = showsVideoFrame(checkNotNull(
            networkTrack(provider, "abcdefghijk", "Song", "Band", 1_000, art = art).uri.onlineInfo()))
        assertTrue(frame(YOUTUBE, ""))
        assertTrue(frame(YOUTUBE_MUSIC, ""))
        assertTrue(frame(YOUTUBE_MUSIC, "https://i.ytimg.com/vi/abcdefghijk/hqdefault.jpg"))
        assertFalse("a real cover", frame(YOUTUBE_MUSIC, "https://lh3.googleusercontent.com/cover"))
        assertFalse(frame(SOUND, ""))
        assertFalse(frame(DEEZER, "https://e.dzcdn.net/cover"))
    }
}
