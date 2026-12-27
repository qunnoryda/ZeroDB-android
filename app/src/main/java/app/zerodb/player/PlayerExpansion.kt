package app.zerodb.player

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Motion

internal const val PlayerOpenMs = 250
internal const val PlayerCloseMs = 200

// The anchor survives disposal of the mini-player while the full player is visible.
internal val LocalPlayerAnchor = staticCompositionLocalOf { mutableStateOf(Rect.Zero) }

@Composable
internal fun AnimatedVisibilityScope.playerExpansion(back: RouteBack): State<Float> {
    val reduced = LocalReduceMotion.current
    return transition.animateFloat(
        transitionSpec = {
            when {
                reduced -> snap()
                targetState == EnterExitState.Visible -> tween(PlayerOpenMs, easing = LinearEasing)
                else -> tween(PlayerCloseMs, easing = LinearEasing)
            }
        },
        label = "Player expansion",
    ) {
        // Already open beneath a page that is being swiped away.
        if (it == EnterExitState.Visible || it == EnterExitState.PreEnter && back.active) 1f else 0f
    }
}

@Composable
internal fun Modifier.expandFromTrack(progress: State<Float>, anchor: State<Rect>, canvas: Color): Modifier {
    val path = remember { Path() }
    return drawWithContent {
        val time = progress.value
        if (time >= 1f) {
            drawContent()
            return@drawWithContent
        }
        if (time <= 0f) return@drawWithContent
        val screen = Rect(Offset.Zero, size)
        val start = anchor.value.takeIf { !it.isEmpty && screen.contains(it.center) }
            ?: Rect(0f, size.height - 60.dp.toPx(), size.width, size.height)
        val along = Motion.easeOutQuad.transform(time)
        val across = Motion.easeOutQuint.transform(time)
        val bounds = Rect(
            start.left * (1f - across),
            start.top * (1f - along),
            start.right + (size.width - start.right) * across,
            start.bottom + (size.height - start.bottom) * along,
        )
        val curve = CornerRadius((24.dp.toPx() + 16.dp.toPx() * across) * (1f - time * time))
        path.rewind()
        path.addRoundRect(RoundRect(bounds, curve))
        clipPath(path) {
            drawRect(canvas)
            // The backdrop covers the entire outline. Only the controls and artwork shrink.
            translate(bounds.center.x - center.x, bounds.center.y - center.y) {
                this@drawWithContent.drawContent()
            }
            val shine = (1f - time) * .17f
            drawRect(Brush.verticalGradient(listOf(Color.White.copy(alpha = shine), Color.Transparent),
                bounds.top, bounds.top + 84.dp.toPx()))
        }
        drawPath(path, Color.White.copy(alpha = .44f * (1f - time)), style = Stroke(1.dp.toPx()))
    }
}

internal fun Modifier.playerPart(progress: State<Float>, delay: Float): Modifier = graphicsLayer {
    val fraction = ((progress.value - delay) / (1f - delay)).coerceIn(0f, 1f)
    val revealed = Motion.easeOutQuad.transform(fraction)
    alpha = revealed
    translationY = 18.dp.toPx() * (1f - revealed)
}
