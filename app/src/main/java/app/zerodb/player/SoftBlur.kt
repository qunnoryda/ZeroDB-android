package app.zerodb.player

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import kotlin.math.ceil

/** Side of the small picture against the real one. */
private const val SoftBlurScale = .25f

/**
 * Draws [draw] under a strong blur. The picture is made four times smaller first: after such a blur nobody sees the
 * difference, and a scrolling page costs much less to redraw. [draw] must not convert dp and must take the size it is given.
 */
internal fun Modifier.softBlur(radius: Dp, draw: DrawScope.(Size) -> Unit): Modifier = drawWithCache {
    val full = size
    val small = obtainGraphicsLayer()
    val spread = radius.toPx() * SoftBlurScale
    small.clip = true
    small.renderEffect = BlurEffect(spread, spread, TileMode.Clamp)
    val area = IntSize(ceil(full.width * SoftBlurScale).toInt(), ceil(full.height * SoftBlurScale).toInt())
    onDrawBehind {
        small.record(size = area) { scale(SoftBlurScale, SoftBlurScale, Offset.Zero) { draw(full) } }
        scale(1 / SoftBlurScale, 1 / SoftBlurScale, Offset.Zero) { drawLayer(small) }
    }
}
