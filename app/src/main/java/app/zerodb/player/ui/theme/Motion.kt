package app.zerodb.player.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.ui.unit.dp

internal object Motion {
    const val press = 80
    const val pop = 180
    const val popClose = 130
    const val expand = 240
    const val enter = 320
    const val slide = 460
    const val sheet = 420
    const val sheetClose = 300
    const val sheetDim = 200
    const val backdrop = 600

    val pressOffset = 1.dp
    val enterOffset = 16.dp
    val riseOffset = 24.dp
    val slideOffset = 28.dp

    val easeOutQuad = Easing { fraction ->
        val remaining = 1f - fraction
        1f - remaining * remaining
    }
    val easeOutQuint = Easing { fraction ->
        val remaining = 1f - fraction
        val squared = remaining * remaining
        1f - squared * squared * remaining
    }
    val sheetOpenEasing = CubicBezierEasing(0.20f, 0.35f, 0.30f, 1f)
    val sheetCloseEasing = CubicBezierEasing(0.40f, 0f, 1f, 1f)
    val backdropEasing = LinearEasing

    fun itemDelay(index: Int) = index.coerceIn(0, 12) * 35
    fun sectionDelay(index: Int) = index.coerceIn(0, 8) * 70
}
