package app.zerodb.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Type
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun liquidPosition(target: Float): State<Float> = animateFloatAsState(
    target, if (LocalReduceMotion.current) snap() else spring(.73f, 520f), label = "Lens position",
)

/** Swelling of a selection pill while it moves, is held or answers a tap. */
@Composable
internal fun lensLift(active: Boolean): State<Float> {
    val reduced = LocalReduceMotion.current
    return animateFloatAsState(if (active && !reduced) 1f else 0f,
        if (reduced) snap() else spring(dampingRatio = 1f, stiffness = 500f), label = "Lens lift")
}

/** Lifts the pill for a moment when the option that is already selected is tapped. */
internal class TapPulse(private val scope: CoroutineScope) {
    var active by mutableStateOf(false)
        private set
    private var job: Job? = null

    fun fire() {
        job?.cancel()
        active = true
        job = scope.launch {
            delay(170)
            active = false
        }
    }
}

@Composable
internal fun rememberTapPulse(): TapPulse {
    val scope = rememberCoroutineScope()
    return remember(scope) { TapPulse(scope) }
}

@Composable
internal fun LiquidSwitch(checked: Boolean, pressed: Boolean) {
    val palette = LocalPalette.current
    val position by liquidPosition(if (checked) 1f else 0f)
    val touch by liquidPosition(if (pressed && !LocalReduceMotion.current) 1f else 0f)
    Canvas(Modifier.size(52.dp, 32.dp)) {
        val fraction = position.coerceIn(0f, 1f)
        val transit = 4 * fraction * (1 - fraction)
        val off = palette.track
        drawRoundRect(lerp(off, palette.accent, fraction), cornerRadius = CornerRadius(size.height / 2))
        drawRoundRect(palette.trackRim.copy(alpha = palette.trackRim.alpha * (1f - fraction)),
            cornerRadius = CornerRadius(size.height / 2), style = Stroke(1.dp.toPx()))
        val progress = if (layoutDirection == LayoutDirection.Rtl) 1 - fraction else fraction
        val x = center.y + (size.width - size.height) * progress
        val halfWidth = (12.dp + 5.dp * transit + 2.dp * touch).toPx()
        val halfHeight = (12.dp + 2.dp * transit + 2.dp * touch).toPx()
        val origin = Offset(x - halfWidth, center.y - halfHeight)
        val knob = Size(halfWidth * 2, halfHeight * 2)
        drawRoundRect(Color.White.copy(alpha = 1f - (1f - palette.lensAlpha * .6f) * transit), origin, knob,
            CornerRadius(halfHeight))
        drawRoundRect(palette.lensRim.copy(alpha = .12f + palette.lensRimAlpha * transit), origin, knob,
            CornerRadius(halfHeight), style = Stroke(1.dp.toPx()))
    }
}

@Composable
internal fun Modifier.glassSweep(key: Any): Modifier {
    if (LocalReduceMotion.current) return this
    val phase = remember(key) { Animatable(0f) }
    LaunchedEffect(phase) { phase.animateTo(1f, tween(560)) }
    val color = MaterialTheme.colorScheme.primary.copy(alpha = .16f)
    return drawWithContent {
        drawContent()
        val progress = phase.value
        if (progress in 0f..<1f && size.width > 0) {
            val x = size.width * (1.8f * progress - .4f)
            val band = size.width * .22f
            drawRect(Brush.linearGradient(listOf(Color.Transparent, color, Color.Transparent),
                Offset(x - band, center.y), Offset(x + band, center.y + band * .15f)))
        }
    }
}

@Composable
internal fun Modifier.glassReaction(interactions: MutableInteractionSource, radius: Dp): Modifier {
    val pressed by interactions.collectIsPressedAsState()
    return gleam(pressed, radius)
}

@Composable
private fun Modifier.gleam(active: Boolean, radius: Dp): Modifier {
    val reduced = LocalReduceMotion.current
    val strength by liquidPosition(if (active) 1f else 0f)
    val accent = MaterialTheme.colorScheme.primary
    return graphicsLayer {
        if (!reduced) {
            scaleX = 1f + .015f * strength
            scaleY = 1f + .06f * strength
        }
    }.drawWithContent {
        drawContent()
        val amount = strength.coerceIn(0f, 1f)
        if (amount < .01f || size.width == 0f) return@drawWithContent
        val x = size.width * (.12f + amount * .72f)
        val shine = Brush.radialGradient(listOf(
            accent.copy(alpha = .20f * amount), Color.Transparent,
        ), Offset(x, 0f), size.width * .64f)
        drawRoundRect(shine, cornerRadius = CornerRadius(radius.toPx()))
    }
}

@Composable
internal fun GlassFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    val palette = LocalPalette.current
    FilterChip(
        selected, tap(onClick), {
            ProvideTextStyle(Type.cap.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal), label)
        },
        modifier = modifier,
        enabled = enabled, leadingIcon = leadingIcon, trailingIcon = trailingIcon,
        shape = CircleShape,
        border = BorderStroke(1.dp, palette.trackRim),
        colors = FilterChipDefaults.filterChipColors(
            containerColor = palette.track, labelColor = palette.text,
            selectedContainerColor = palette.pill, selectedLabelColor = palette.text,
            disabledContainerColor = palette.track, disabledLabelColor = palette.disabledFg,
        ),
    )
}
