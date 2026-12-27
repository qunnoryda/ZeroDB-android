package app.zerodb.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class SoundProcessorTest {
    private val rate = 48_000

    private fun levels(vararg gains: Pair<Int, Int>) = EQ_FREQUENCIES.map { hz -> gains.toMap()[hz] ?: 0 }

    private fun sine(hz: Int, channels: Int = 1, amplitude: Double = 8000.0) =
        ShortArray(rate * channels) { (amplitude * sin(2 * PI * hz * (it / channels) / rate)).toInt().toShort() }

    private fun rms(samples: List<Short>) = sqrt(samples.sumOf { it.toDouble() * it } / samples.size)

    private fun SoundProcessor.process(samples: ShortArray): ShortArray {
        val input = ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.nativeOrder())
        input.asShortBuffer().put(samples)
        queueInput(input)
        assertFalse(input.hasRemaining())
        val output = getOutput().asShortBuffer()
        return ShortArray(output.remaining()).also(output::get)
    }

    private fun processor(channels: Int = 1, settings: () -> EqSettings) = SoundProcessor(settings).apply {
        configure(AudioFormat(rate, channels, C.ENCODING_PCM_16BIT))
        flush(StreamMetadata.DEFAULT)
    }

    private fun gainDb(settings: EqSettings, hz: Int): Double {
        val source = sine(hz)
        val result = processor { settings }.process(source)
        return 20 * log10(rms(result.drop(rate / 2)) / rms(source.drop(rate / 2)))
    }

    @Test fun disabledAndFlatEqualizerKeepSamplesExactly() {
        val source = sine(440)
        assertArrayEquals(source, processor { EqSettings(false, levels(1000 to 1200)) }.process(source))
        assertArrayEquals(source, processor { EqSettings(true) }.process(source))
    }

    @Test fun cutLowersItsBandOnly() {
        val settings = EqSettings(true, levels(1000 to -600))
        assertEquals(-6.0, gainDb(settings, 1000), .2)
        assertEquals(0.0, gainDb(settings, 62), .2)
    }

    @Test fun boostKeepsBandLevelAndLowersTheRest() {
        val settings = EqSettings(true, levels(1000 to 600))
        assertEquals(0.0, gainDb(settings, 1000), .2)
        assertEquals(-6.0, gainDb(settings, 62), .2)
    }

    @Test fun settingsApplyWhileTheTrackPlays() {
        var settings = EqSettings()
        val processor = processor { settings }
        val source = sine(1000)
        assertArrayEquals(source, processor.process(source))
        settings = EqSettings(true, levels(1000 to -1200))
        assertTrue(rms(processor.process(source).drop(rate / 2)) < rms(source.toList()) / 3)
    }

    @Test fun stereoChannelsStayIndependent() {
        val source = sine(1000, channels = 2)
        for (i in 1 until source.size step 2) source[i] = 0
        val result = processor(channels = 2) { EqSettings(true, levels(1000 to -600)) }.process(source)
        assertTrue(result.filterIndexed { i, _ -> i % 2 == 1 }.all { it == 0.toShort() })
    }

    @Test fun loudInputWithEveryBandRaisedStaysInRange() {
        val settings = EqSettings(true, EQ_FREQUENCIES.map { EQ_LIMIT_MB })
        val filter = EqFilter(rate, 1).apply { update(settings) }
        assertTrue(sine(31, amplitude = 32767.0).all { filter.sample(0, it.toDouble()).isFinite() })
        // 16 kHz is above the usable range of a 22 kHz stream and must be skipped.
        val narrow = EqFilter(22_050, 1).apply { update(EqSettings(true, levels(16000 to -1200))) }
        assertTrue(listOf(1.0, 2.0, 3.0).all { abs(narrow.sample(0, it) - it) < 1e-9 })
    }

    private fun boosted(boost: Float, amplitude: Double): ShortArray =
        SoundProcessor({ EqSettings() }, { boost }).apply {
            configure(AudioFormat(rate, 1, C.ENCODING_PCM_16BIT))
            flush(StreamMetadata.DEFAULT)
        }.process(sine(440, amplitude = amplitude))

    @Test fun replayGainRaisesQuietTracks() {
        val gain = 20 * log10(rms(boosted(2f, 4000.0).toList()) / rms(sine(440, amplitude = 4000.0).toList()))
        assertEquals(6.02, gain, .05)
    }

    @Test fun replayGainDoesNotClipLoudPeaks() {
        val peak = boosted(4f, 30000.0).maxOf { abs(it.toInt()) }
        assertTrue("peak $peak", peak in 31000..32120)
    }

    @Test fun replayGainChangesWithoutAJump() {
        var boost = 1f
        val processor = SoundProcessor({ EqSettings() }, { boost }).apply {
            configure(AudioFormat(rate, 1, C.ENCODING_PCM_16BIT))
            flush(StreamMetadata.DEFAULT)
        }
        val level = ShortArray(rate) { 5000 }
        assertEquals(5000.toShort(), processor.process(level).last())
        boost = 2f
        val raised = processor.process(level)
        assertTrue(raised.first() < 5020)
        assertEquals(10000.0, raised.last().toDouble(), 2.0)
    }
}
