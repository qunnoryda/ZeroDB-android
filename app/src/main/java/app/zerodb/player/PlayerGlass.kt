package app.zerodb.player

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import app.zerodb.player.ui.theme.LocalReduceMotion

@Composable
internal fun Modifier.playerGlass(
    tint: Color,
    highlight: Color,
    interactions: InteractionSource,
): Modifier {
    val pressed by interactions.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) 1.07f else 1f,
        if (LocalReduceMotion.current) snap() else spring(dampingRatio = .58f, stiffness = 520f),
        label = "Glass expansion",
    )
    val reduced = LocalReduceMotion.current
    return graphicsLayer {
        scaleX = if (reduced) 1f else scale
        scaleY = if (reduced) 1f else 1f + (scale - 1f) * .55f
        shape = CircleShape
        clip = true
    }.drawWithCache {
        val radius = CornerRadius(size.minDimension / 2)
        val surface = Brush.linearGradient(listOf(
            lerp(tint, highlight, .22f), tint, tint.copy(alpha = tint.alpha * .7f),
        ))
        onDrawWithContent {
            drawRoundRect(surface, cornerRadius = radius)
            drawContent()
        }
    }
}
