package app.zerodb.player

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.LocalPalette

/** Space the header covers. Every scrolling page adds it to the top of its content, like [LocalDockInset]. */
internal val LocalHeaderInset = compositionLocalOf { 0.dp }

private val HeaderTail = 34.dp

/** Keeps the first row of an unscrolled page out of the tail. */
internal val HeaderGap = 14.dp

private val LocalHeaderControls = staticCompositionLocalOf { mutableStateListOf<@Composable () -> Unit>() }

/** Pins the controls of a page under the screen title, so its list scrolls beneath both. */
@Composable
internal fun HeaderControls(content: @Composable () -> Unit) {
    val controls = LocalHeaderControls.current
    val latest by rememberUpdatedState(content)
    DisposableEffect(controls) {
        val entry: @Composable () -> Unit = { latest() }
        controls.add(entry)
        onDispose { controls.remove(entry) }
    }
}

@Composable
internal fun rememberHeaderControls() = remember { mutableStateListOf<@Composable () -> Unit>() }

@Composable
internal fun ProvideHeader(controls: SnapshotStateList<@Composable () -> Unit>, inset: Dp,
                           content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalHeaderControls provides controls, LocalHeaderInset provides inset + HeaderGap, content = content)
}

/** The blurred cover behind every page, recorded without the page itself. */
internal val LocalPageBackdrop = staticCompositionLocalOf<GraphicsLayer?> { null }

/**
 * Header over [scene]: strong blur that dissolves into the page, mirroring the bottom dock. It keeps the page
 * colour: [backdrop] with [veil] is the empty page, and half of it covers the blurred content for contrast.
 */
@Composable
internal fun HeaderGlass(scene: GraphicsLayer, backdrop: GraphicsLayer?, veil: Color, modifier: Modifier = Modifier,
                         content: @Composable () -> Unit) {
    val canvas = LocalPalette.current.canvas
    val blurred = LocalBackdropSettings.current.enabled && Build.VERSION.SDK_INT >= 31
    val cover = remember { Paint().apply { alpha = .5f } }
    // Taps on the title must not reach the row scrolled under it.
    Box(modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures { } }) {
        Spacer(Modifier.matchParentSize().layout { measurable, constraints ->
            val height = constraints.maxHeight + HeaderTail.roundToPx()
            val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, height))
            layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(0, 0) }
        }.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
            // Opaque behind the title and controls, then a soft tail over the page.
            val tail = Brush.verticalGradient(0f to Color.Black, .35f to Color.Black.copy(alpha = .8f),
                .7f to Color.Black.copy(alpha = .28f), 1f to Color.Transparent,
                startY = size.height - HeaderTail.toPx() - 8.dp.toPx(), endY = size.height)
            onDrawWithContent {
                drawContent()
                drawRect(tail, blendMode = BlendMode.DstIn)
            }
        }.then(if (blurred) Modifier.softBlur(30.dp) { area ->
            drawRect(canvas, size = area)
            backdrop?.let { drawLayer(it) }
            drawLayer(scene)
            drawIntoCanvas { it.saveLayer(Rect(Offset.Zero, area), cover) }
            drawRect(canvas, size = area)
            backdrop?.let { drawLayer(it) }
            drawRect(veil, size = area)
            drawIntoCanvas { it.restore() }
        } else Modifier.background(canvas)))
        content()
    }
}
