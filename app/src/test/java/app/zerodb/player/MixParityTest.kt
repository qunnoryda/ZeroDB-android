package app.zerodb.player

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneOffset

/** The same data give the same mixes as on the desktop, track for track: pick_tests.rs writes and checks this example. */
class MixParityTest {
    private val root = Json.parseToJsonElement(javaClass.getResourceAsStream("/mix_parity.json")!!.readBytes().decodeToString()).jsonObject
    private fun JsonElement.at(place: Int) = jsonArray[place]
    private val JsonElement.text get() = jsonPrimitive.content
    private fun rows(name: String) = root.getValue(name).jsonArray
    private fun track(row: JsonElement) = networkTrack(DEEZER, "1", row.at(0).text, row.at(1).text, 200_000)
    private fun ranked(rows: JsonElement, each: Int) =
        rows.jsonArray.mapIndexed { n, row -> track(row) to 1 / (1 + .15 * (n % each)) }

    @Test fun mixesAreTheSameAsOnTheDesktop() {
        val songs = rows("songs").map { MixRow(track(it), favoriteAt = it.at(2).jsonPrimitive.longOrNull) }
        val listens = rows("listens").map { MixListen(it.at(0).jsonPrimitive.int, it.at(1).jsonPrimitive.long,
            it.at(2).jsonPrimitive.long, it.at(3).jsonPrimitive.boolean) }
        fun forms(name: String) = rows(name).flatMapTo(HashSet()) { songForms(it.at(0).text, it.at(1).text) }
        val taste = MixTaste(root.getValue("start").jsonPrimitive.long, ZoneOffset.ofTotalSeconds(root.getValue("tz").jsonPrimitive.int * 60),
            songs, listens, forms("disliked"), forms("unwanted"))
        val answers = MixAnswers(
            rows("artists").associate { artistKey(it.at(0).text) to MixNet(ranked(it.at(1), 99), ranked(it.at(2), 5)) },
            rows("radios").associate { songKey(it.at(0).text, it.at(1).text) to it.at(2).jsonArray.map(::track) })
        val expected = root.getValue("expected").jsonObject
        for ((name, net) in listOf("local" to null, "net" to answers)) {
            val mixes = assembleMixes(taste, taste.plan(), net, DayPart.Evening)
            val wanted = expected.getValue(name).jsonArray.map { it.jsonObject }
            assertEquals(name, wanted.map { it.getValue("id").text }, mixes.map { it.id })
            for ((want, mix) in wanted.zip(mixes)) {
                assertEquals("$name ${mix.id}", want.getValue("picks").jsonArray.map { it.text }, mix.picks.map { "${it.key.title}|${it.key.artist}" })
                assertEquals("$name ${mix.id}", want.getValue("lead").jsonArray.map { it.jsonPrimitive.int }, mix.lead)
            }
        }
        val related = root.getValue("related").jsonObject
        assertEquals(expected.getValue("related").jsonArray.map { it.jsonPrimitive.long },
            pickRelated(related.getValue("day").jsonPrimitive.long, related.getValue("near").jsonArray.map { it.jsonPrimitive.long }, 8))
    }
}
