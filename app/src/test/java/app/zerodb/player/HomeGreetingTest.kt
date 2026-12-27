package app.zerodb.player

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeGreetingTest {
    @Test
    fun greetingFollowsTheHour() {
        val hours = (0..23).groupBy(::dayPart)
        assertEquals((5..11).toList(), hours[DayPart.Morning])
        assertEquals((12..17).toList(), hours[DayPart.Day])
        assertEquals((18..22).toList(), hours[DayPart.Evening])
        assertEquals(listOf(0, 1, 2, 3, 4, 23), hours[DayPart.Night])
    }
}
