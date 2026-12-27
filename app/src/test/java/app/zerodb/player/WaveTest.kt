package app.zerodb.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveTest {
    @Test
    fun leavingATrackTellsHowItWasTaken() {
        assertEquals(WaveSignal.Finish, waveSignal(true, 0, 0))
        assertEquals(WaveSignal.Skip, waveSignal(false, 5_000, 200_000))
        assertEquals(WaveSignal.Finish, waveSignal(false, 190_000, 200_000))
        assertNull(waveSignal(false, 130_000, 200_000))
        assertEquals(WaveSignal.Skip, waveSignal(false, 5_000, 0))
        assertNull(waveSignal(false, 60_000, 0))
    }

    @Test
    fun settingsSurviveARestartAndBrokenText() {
        val settings = WaveSettings(mood = WaveMood.Calm, familiarity = WaveFamiliarity.Discover)
        assertEquals(settings, WaveSettings.restore(settings.encode()))
        assertEquals(WaveSettings(), WaveSettings.restore(null))
        assertEquals(WaveSettings(), WaveSettings.restore("a,b"))
    }

    @Test
    fun energyFollowsLoudnessAndTempo() {
        assertNull(WaveSound(0f, 0f).energy)
        assertTrue(WaveSound(-6f, 0f).energy!! > WaveSound(-12f, 0f).energy!!)
        assertTrue(WaveSound(-9f, 160f).energy!! > WaveSound(-9f, 70f).energy!!)
        assertNull(WaveSettings().energy)
        assertEquals(.2f, WaveSettings(mood = WaveMood.Calm).energy!!, .001f)
    }
}
