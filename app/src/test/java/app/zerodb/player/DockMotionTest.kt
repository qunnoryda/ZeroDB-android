package app.zerodb.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DockMotionTest {
    private val width = 336f
    private val height = 62f
    private val places = DockPlaces(width, height, 8f, 8f, 4f)
    /** Three tabs in the bar and the round account button after a gap. */
    private val folded = places.slots(0f)
    private val open = places.slots(1f)
    private val motion = DockMotion(0, places)

    private fun run(seconds: Float): List<DockFrame> = List((seconds * 120).toInt()) { motion.step(1f / 120) }

    @Test
    fun restsOnTheChosenTab() {
        val frame = motion.step(0f)
        assertFalse(frame.moving)
        assertEquals(folded[0].x, frame.x, .01f)
        assertEquals(31f, frame.y, .01f)
        assertEquals(folded[0].width, frame.width, .01f)
        assertEquals(54f, frame.height, .01f)
        assertEquals(0f, frame.up, .001f)
        assertEquals(DockPlate(133f, 133f, 31f, 266f, 62f), frame.first)
        assertEquals(DockPlate(305f, 305f, 31f, 62f, 62f), frame.second)
    }

    @Test
    fun aTapLiftsTheLensCarriesItOverAndPutsItDown() {
        motion.press(folded[2].x, 31f)
        assertEquals(2, motion.release(true))
        val frames = run(3f)
        assertTrue(frames.maxOf { it.up } > .8f)
        assertTrue(frames.maxOf { it.height } > height)
        val last = frames.last()
        assertFalse(last.moving)
        assertEquals(folded[2].x, last.x, .05f)
        assertEquals(folded[2].width, last.width, .05f)
        assertEquals(1f, last.first.scaleX, .001f)
        assertEquals(133f, last.first.x, .05f)
    }

    @Test
    fun aDragStopsAtTheLastTabAndStretchesOnlyTheBar() {
        motion.press(folded[0].x, 31f)
        run(.2f)
        motion.move(500f, 31f)
        val held = run(1f).last()
        assertTrue(held.moving)
        assertTrue(held.first.x > held.first.rest)
        assertTrue(held.first.scaleX > held.first.scaleY)
        assertEquals(305f, held.second.x, .001f)
        assertEquals(1f, held.second.scaleX, .001f)
        assertEquals(0f, held.across, .001f)
        assertEquals(2, motion.release(true))
        assertEquals(folded[2].x, run(3f).last().x, .05f)
    }

    @Test
    fun theAccountButtonIsPressedAloneAndThePillComesAfterTheFingerLifts() {
        motion.press(305f, 31f)
        val held = run(1f).last()
        assertTrue(held.second.scaleX > 1.1f)
        assertEquals(1f, held.first.scaleX, .001f)
        assertEquals(folded[0].x, held.x, .01f)
        assertEquals(0f, held.up, .001f)
        assertEquals(3, motion.release(true))
        val frames = run(3f)
        assertTrue(frames.maxOf { it.up } > .8f)
        assertEquals(305f, frames.last().x, .05f)
        assertEquals(54f, frames.last().width, .05f)
    }

    @Test
    fun aFingerThatSlidesOffTheRoundButtonPressesNothing() {
        motion.press(305f, 31f)
        motion.move(folded[2].x, 31f)
        assertTrue(motion.away)
        assertEquals(0, motion.release(true))
        val last = run(3f).last()
        assertFalse(last.moving)
        assertEquals(folded[0].x, last.x, .05f)
        assertEquals(1f, last.second.scaleX, .001f)
    }

    @Test
    fun aPressInTheGapTakesTheNearestPiece() {
        motion.press(272f, 31f)
        assertEquals(3, motion.release(true))
    }

    @Test
    fun aCancelledDragGoesBack() {
        motion.press(folded[0].x, 31f)
        motion.move(200f, 31f)
        run(.3f)
        assertEquals(0, motion.release(false))
        assertEquals(folded[0].x, run(3f).last().x, .05f)
    }

    @Test
    fun aChoiceMadeElsewhereSlidesWithoutTheLens() {
        motion.select(3)
        val frames = run(3f)
        assertEquals(0f, frames.maxOf { it.up }, .001f)
        assertEquals(305f, frames.last().x, .05f)
        assertFalse(frames.last().moving)
    }

    @Test
    fun theTabsFoldIntoHomeAndTheAccountUnfolds() {
        assertEquals(8f + places.slot / 2, folded[0].x, .01f)
        assertEquals(places.slot, folded[2].x - folded[1].x, .01f)
        assertEquals(305f, folded[3].x, .01f)
        assertEquals(54f, folded[3].width, .01f)
        assertEquals(listOf(1f, 1f, 1f, 1f, 0f, 0f), folded.map { it.shown })
        assertEquals(listOf(1f, 0f, 0f, 1f, 1f, 1f), open.map { it.shown })
        assertEquals(31f, open[0].x, .01f)
        assertEquals(54f, open[0].width, .01f)
        // The unfolded account is as wide as the tabs were, right after the round button and the gap.
        assertEquals(70f + folded[0].x, open[3].x, .01f)
        assertEquals(folded[0].width, open[3].width, .01f)
    }

    @Test
    fun mirroredPlacesAreTheSameFromTheOtherSide() {
        val mirrored = DockPlaces(width, height, 8f, 8f, 4f, rtl = true)
        for (spread in listOf(0f, .4f, 1f)) {
            places.slots(spread).zip(mirrored.slots(spread)).forEach { (a, b) ->
                assertEquals(width - a.x, b.x, .01f)
                assertEquals(a.shown, b.shown, .001f)
            }
            for (half in 0..1) assertEquals(width - places.left(half, spread), mirrored.right(half, spread), .01f)
        }
    }

    @Test
    fun theSelectionRidesOnTheUnfoldingAccount() {
        motion.press(305f, 31f)
        assertEquals(3, motion.release(true))
        motion.unfold(true)
        val last = run(3f).last()
        assertFalse(last.moving)
        assertEquals(1f, last.spread, .0001f)
        assertEquals(open[3].x, last.x, .05f)
        assertEquals(open[3].width, last.width, .05f)
    }

    @Test
    fun aFingerFindsOnlyTheUnfoldedHalf() {
        motion.unfold(true, atOnce = true)
        motion.rest(3)
        motion.press(open[5].x, 31f)
        assertEquals(5, motion.release(true))
        motion.press(20f, 31f)
        assertEquals(0, motion.release(true))
        motion.unfold(false, atOnce = true)
        motion.press(folded[2].x, 31f)
        assertEquals(2, motion.release(true))
    }
}
