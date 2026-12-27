package app.zerodb.player

import androidx.compose.animation.core.Easing
import app.zerodb.player.ui.theme.Motion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SheetMotionTest {
    @Test
    fun openingMovesOnlyTowardTheRestingPosition() = assertForwardMotion(Motion.sheetOpenEasing)

    @Test
    fun closingMovesOnlyTowardTheBottomEdge() = assertForwardMotion(Motion.sheetCloseEasing)

    private fun assertForwardMotion(easing: Easing) {
        assertEquals(0f, easing.transform(0f), 0.0001f)
        assertEquals(1f, easing.transform(1f), 0.0001f)
        var previous = 0f
        for (step in 1..200) {
            val progress = easing.transform(step / 200f)
            assertTrue("Position $progress at sample $step crossed the animation bounds", progress in 0f..1f)
            assertTrue("Motion reversed at sample $step", progress >= previous)
            previous = progress
        }
    }
}
