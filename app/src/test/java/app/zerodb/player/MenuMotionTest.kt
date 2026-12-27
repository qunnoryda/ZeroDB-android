package app.zerodb.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuMotionTest {
    @Test
    fun menuSettlesAtItsMeasuredBounds() {
        with(MenuMotion) {
            for (curve in listOf(reach, length, across, width, surface, close)) {
                assertEquals(0f, curve.transform(0f), .0001f)
                assertEquals(1f, curve.transform(1f), .0001f)
            }
        }
    }

    @Test
    fun leadingEdgeTravelsPastTheMenuAndReturns() {
        val samples = (0..100).map { it / 100f }
        assertTrue(samples.maxOf { MenuMotion.reach.transform(it) } in 1.13f..1.15f)
        assertTrue(samples.maxOf { MenuMotion.across.transform(it) } in 1.02f..1.05f)
        assertTrue(samples.all { MenuMotion.length.transform(it) in 0f..1f })
    }
}
