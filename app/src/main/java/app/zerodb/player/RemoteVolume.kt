package app.zerodb.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import kotlin.math.pow
import kotlin.math.roundToInt

/** The media volume of the phone, in its own steps. */
internal interface PhoneVolume {
    val min: Int
    val max: Int
    /** The step that is set now, [min] while muted. */
    val index: Int
    /** Android may ignore it without telling. */
    fun set(index: Int)
    /** How much quieter step [to] sounds than step [from]: a factor for the samples. */
    fun gain(from: Int, to: Int): Float
}

/**
 * The volume that other devices of the account see and set. It is the media volume of the phone as long as Android
 * lets the app change it. Android 17 refuses that if the music was started while the app was not on the screen.
 * Then the player itself plays quieter than the phone allows, by [onGain]; louder is not possible.
 */
internal class RemoteVolume(private val phone: PhoneVolume, private val onGain: (Float) -> Unit) {
    /** What is heard, if that is quieter than the media volume. */
    private var quieter: Int? = null
    private var system = phone.index

    val value: Float get() {
        val steps = phone.max - phone.min
        if (steps <= 0) return 1f
        val index = phone.index
        return ((minOf(quieter ?: index, index) - phone.min) * 100f / steps).roundToInt().coerceIn(0, 100) / 100f
    }

    fun set(volume: Float) {
        val steps = phone.max - phone.min
        if (steps > 0) apply(phone.min + (volume * steps).roundToInt().coerceIn(0, steps))
    }

    /** The app is on the screen again, so the media volume can take over what the player did. */
    fun settle() { quieter?.let(::apply) }

    /** The volume buttons or another app. Louder means that the music has to be heard at the new volume. */
    fun systemChanged() {
        val now = phone.index
        if (now == system) return
        quieter = quieter?.takeIf { now < system }?.let {
            val scaled = phone.min + ((it - phone.min) * (now - phone.min).toFloat() / (system - phone.min)).roundToInt()
            // Rounding must not turn quiet into silence.
            if (it > phone.min) scaled.coerceAtLeast(phone.min + 1) else scaled
        }?.takeIf { it < now }
        system = now
        tell()
    }

    /** A new player starts at the media volume. */
    fun reset() {
        quieter = null
        system = phone.index
        tell()
    }

    private fun apply(target: Int) {
        phone.set(target)
        system = phone.index
        quieter = target.takeIf { it < system }
        tell()
    }

    private fun tell() = onGain(quieter?.let { if (it <= phone.min) 0f else phone.gain(system, it).coerceIn(0f, 1f) } ?: 1f)
}

internal class MediaVolume(context: Context) : PhoneVolume {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val stream = AudioManager.STREAM_MUSIC

    override val min get() = if (Build.VERSION.SDK_INT >= 28) manager.getStreamMinVolume(stream) else 0
    override val max get() = manager.getStreamMaxVolume(stream)
    override val index get() = if (manager.isStreamMute(stream)) min else manager.getStreamVolume(stream)

    override fun set(index: Int) {
        try {
            if (index > min && manager.isStreamMute(stream)) manager.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
            manager.setStreamVolume(stream, index, 0)
        } catch (_: SecurityException) {
            // "Do not disturb" may forbid it.
        }
    }

    override fun gain(from: Int, to: Int): Float {
        // The steps of the phone are not even, and its own curve makes both ways of changing the volume sound the same.
        val db = if (Build.VERSION.SDK_INT < 28) null else runCatching {
            val device = output()
            manager.getStreamVolumeDb(stream, to, device) - manager.getStreamVolumeDb(stream, from, device)
        }.getOrNull()?.takeIf { it.isFinite() && it <= 0 }
        return if (db != null) 10f.pow(db / 20) else (to.toFloat() / from).pow(2)
    }

    private fun output(): Int = if (Build.VERSION.SDK_INT < 33) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        else manager.getAudioDevicesForAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .firstOrNull()?.type ?: AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
}
