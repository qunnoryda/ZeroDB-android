package app.zerodb.player

import org.junit.Assert.*
import org.junit.Test
import androidx.media3.common.Player

class AudioControlTest {
    @Test fun sleepTimerRecognizesAutomaticAndRepeatedTrackEnds() {
        assertTrue(isAutomaticTrackEnd(Player.MEDIA_ITEM_TRANSITION_REASON_AUTO))
        assertTrue(isAutomaticTrackEnd(Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT))
        assertFalse(isAutomaticTrackEnd(Player.MEDIA_ITEM_TRANSITION_REASON_SEEK))
        assertFalse(isAutomaticTrackEnd(Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED))
    }

    @Test fun speedClampingAndFormatting() {
        assertEquals(0.5f, clampPlaybackSpeed(0.1f), 0.001f)
        assertEquals(2.0f, clampPlaybackSpeed(5.0f), 0.001f)
        assertEquals(1.0f, clampPlaybackSpeed(Float.NaN), 0.001f)
        assertEquals("1×", formatSpeed(1.0f))
        assertEquals("1.5×", formatSpeed(1.5f))
        assertEquals("1.25×", formatSpeed(1.25f))
        assertEquals("0.75×", formatSpeed(0.75f))
    }

    @Test fun eqPresetsEncodingAndFrequencyFormatting() {
        val freqs = listOf(60, 230, 910, 3600, 14000)
        assertEquals(listOf(0, 0, 0, 0, 0), presetBandLevels(EqPreset.Flat, freqs, -1500, 1500))
        val bass = presetBandLevels(EqPreset.Bass, freqs, -400, 400)
        assertEquals(400, bass[0])
        assertTrue(bass[0] > bass[2])
        assertTrue(bass.all { it in -400..400 })

        val encoded = encodeEqBands(bass)
        assertEquals(bass, decodeEqBands(encoded, 5, -400, 400))
        assertNull(decodeEqBands(encoded, 3, -400, 400))
        assertNull(decodeEqBands("", 5, -400, 400))

        assertEquals("60 Hz", formatFreqHz(60))
        assertEquals("3.6 kHz", formatFreqHz(3600))
        assertEquals("14 kHz", formatFreqHz(14000))
    }

    @Test fun sleepTimerCountdownRemaining() {
        val timer = SleepTimerState.Countdown(deadlineElapsedMs = 100_000L)
        assertEquals(40_000L, timer.remainingMs(60_000L))
        assertEquals(0L, timer.remainingMs(120_000L))
        assertEquals(0L, SleepTimerState.Off.remainingMs(60_000L))
        assertEquals(0L, SleepTimerState.EndOfTrack.remainingMs(60_000L))
    }
}
