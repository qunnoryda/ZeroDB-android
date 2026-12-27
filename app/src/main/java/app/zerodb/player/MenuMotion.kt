package app.zerodb.player

import androidx.compose.animation.core.Easing
import kotlin.math.*

/** Default Liquid Glass Menu timing. The leading edge rebounds independently of the size. */
internal object MenuMotion {
    const val openMs = 590
    const val closeMs = 420

    val reach = response(.43, .47)
    val length = response(.33, 0.0)
    val across = response(.54, .28)
    val width = response(.58, .20)
    val surface = response(.94, .18)
    val close = response(.56, .10, closeMs)

    private fun response(period: Double, bounce: Double, duration: Int = openMs): Easing {
        val damping = 1 - bounce
        val frequency = sqrt(1 - damping * damping)
        val radians = 2 * PI * duration / (1000 * period)
        return Easing { fraction ->
            val t = fraction * radians
            val wave = if (frequency == 0.0) 1 + t
                else cos(frequency * t) + damping / frequency * sin(frequency * t)
            // Ease the remaining spring displacement to zero at the end of the fixed duration.
            val tail = 1 - smooth(.8f, 1f, fraction)
            (1 - wave * exp(-damping * t) * tail).toFloat()
        }
    }

    fun smooth(start: Float, end: Float, value: Float): Float {
        val t = ((value - start) / (end - start)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }
}
