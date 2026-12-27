package app.zerodb.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Band centres and limit of the desktop equalizer (crates/audio/src/eq.rs). */
internal val EQ_FREQUENCIES = listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
internal const val EQ_LIMIT_MB = 1200

/** Immutable settings shared by every player. Levels are in millibels. */
internal data class EqSettings(val enabled: Boolean = false, val levelsMb: List<Int> = EQ_FREQUENCIES.map { 0 }) {
    val bypass get() = !enabled || levelsMb.all { it == 0 }

    /** Lowers the whole signal by the largest boost, so boosted peaks do not clip. */
    val headroom get() = 10.0.pow(-(levelsMb.maxOrNull() ?: 0).coerceAtLeast(0) / 2000.0)
}

/** One-octave peaking biquads (RBJ cookbook), transposed direct form II. */
internal class EqFilter(private val rate: Int, private val channels: Int) {
    private val coefficients = DoubleArray(EQ_FREQUENCIES.size * 5)
    private val state = DoubleArray(EQ_FREQUENCIES.size * channels * 2)
    private var settings = EqSettings()
    private var gain = 1.0
    val bypass get() = settings.bypass

    fun update(next: EqSettings) {
        if (next === settings) return
        if (settings.bypass) state.fill(0.0)
        settings = next
        gain = next.headroom
        // Every band keeps its slot, so moving a slider leaves the filter state intact and does not click.
        EQ_FREQUENCIES.forEachIndexed { band, frequency ->
            val db = (next.levelsMb.getOrNull(band) ?: 0) / 100.0
            val at = band * 5
            if (db == 0.0 || frequency >= rate * .45) {
                coefficients.fill(0.0, at, at + 5)
                coefficients[at] = 1.0
            } else {
                val a = 10.0.pow(db / 40)
                val w = 2 * PI * frequency / rate
                val alpha = sin(w) / (2 * sqrt(2.0))
                val a0 = 1 + alpha / a
                coefficients[at] = (1 + alpha * a) / a0
                coefficients[at + 1] = -2 * cos(w) / a0
                coefficients[at + 2] = (1 - alpha * a) / a0
                coefficients[at + 3] = -2 * cos(w) / a0
                coefficients[at + 4] = (1 - alpha / a) / a0
            }
        }
    }

    fun sample(channel: Int, input: Double): Double {
        var x = input * gain
        for (band in EQ_FREQUENCIES.indices) {
            val k = band * 5
            val z = (band * channels + channel) * 2
            val y = coefficients[k] * x + state[z]
            state[z] = coefficients[k + 1] * x - coefficients[k + 3] * y + state[z + 1]
            state[z + 1] = coefficients[k + 2] * x - coefficients[k + 4] * y
            x = y
        }
        return x
    }

}

/** Keeps raised peaks below full scale: reacts at once, recovers over about 150 ms. */
internal class PeakLimiter(rate: Int) {
    private val recovery = 1 - exp(-1.0 / (rate * .15))
    private var reduction = 1.0

    fun next(peak: Double): Double {
        reduction += (1 - reduction) * recovery
        if (peak * reduction > CEILING) reduction = CEILING / peak
        return reduction
    }

    private companion object { const val CEILING = .98 }
}

/**
 * Equalizer and ReplayGain boost inside the player. System effects share a small memory pool with every app,
 * and Android keeps the memory of effects whose process was killed, so creating them eventually fails.
 */
@OptIn(UnstableApi::class)
internal class SoundProcessor(private val settings: () -> EqSettings, private val boost: () -> Float = { 1f }) :
    BaseAudioProcessor() {
    private var filter: EqFilter? = null
    private var limiter: PeakLimiter? = null
    private var gain = 1.0
    private var frame = DoubleArray(0)

    // Stays active when nothing is changed: turning an option on must not wait for the next track.
    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat =
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT || inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT)
            inputAudioFormat else AudioFormat.NOT_SET

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        if (inputAudioFormat == AudioFormat.NOT_SET) return onReset()
        filter = EqFilter(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        limiter = PeakLimiter(inputAudioFormat.sampleRate)
        frame = DoubleArray(inputAudioFormat.channelCount)
        gain = boost().toDouble()
    }

    override fun onReset() {
        filter = null
        limiter = null
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val output = replaceOutputBuffer(inputBuffer.remaining())
        val eq = filter
        val peaks = limiter
        val target = boost().toDouble()
        eq?.update(settings())
        if (eq == null || peaks == null || eq.bypass && target == 1.0 && gain == 1.0) output.put(inputBuffer)
        else {
            val short = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT
            val glide = 1.0 / (inputAudioFormat.sampleRate * .02)
            while (inputBuffer.remaining() >= inputAudioFormat.bytesPerFrame) {
                gain = if (abs(target - gain) < 1e-4) target else gain + (target - gain) * glide
                var peak = 0.0
                for (channel in frame.indices) {
                    val input = if (short) inputBuffer.short / 32768.0 else inputBuffer.float.toDouble()
                    val value = (if (eq.bypass) input else eq.sample(channel, input)) * gain
                    frame[channel] = value
                    peak = maxOf(peak, abs(value))
                }
                val level = if (gain == 1.0) 1.0 else peaks.next(peak)
                for (value in frame) {
                    if (short) output.putShort((value * level * 32768).roundToInt().coerceIn(-32768, 32767).toShort())
                    else output.putFloat((value * level).toFloat())
                }
            }
        }
        output.flip()
    }
}

@OptIn(UnstableApi::class)
internal class SoundRenderers(context: Context, private val settings: () -> EqSettings,
                              private val boost: () -> Float) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                                enableAudioOutputPlaybackParams: Boolean): AudioSink =
        DefaultAudioSink.Builder(context).setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
            .setAudioProcessors(arrayOf(SoundProcessor(settings, boost)))
            .build()
}
