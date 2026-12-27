package app.zerodb.player

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Motion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val PageBackMs = 300
private const val Parallax = .22f
private const val Dim = .32f
private val SheetShape = RoundedCornerShape(28.dp)

/** Set while a route slides off, by gesture or by the back button; every other transition leaves it off. */
internal class RouteBack {
    var active by mutableStateOf(false)
        private set

    // A gesture sets the pace itself, a button press needs its own.
    var easing: Easing = LinearEasing
        private set

    fun follow() {
        easing = LinearEasing
        active = true
    }

    /** Ignores a second press while the first one is still sliding, which would skip a route. */
    fun press(reduced: Boolean, pop: () -> Boolean) {
        if (active) return
        easing = Motion.easeOutQuad
        active = !reduced
        if (!pop()) active = false
    }

    fun settle() {
        active = false
    }
}

/** Forgets the gesture once this route has settled, whether the gesture was finished or cancelled. */
@Composable
internal fun AnimatedVisibilityScope.SettleRouteBack(back: RouteBack) {
    val settled = transition.currentState == EnterExitState.Visible && transition.targetState == EnterExitState.Visible
    LaunchedEffect(settled) { if (settled) back.settle() }
}

/** Slides the leaving route off as a sheet and lets the previous one catch up beneath it. */
@Composable
internal fun AnimatedVisibilityScope.routeBack(back: RouteBack, backdrop: GraphicsLayer?): Modifier {
    val away = transition.animateFloat(
        transitionSpec = { if (back.active) tween(PageBackMs, easing = back.easing) else snap() },
        label = "Route back",
    ) { if (it == EnterExitState.Visible) 0f else 1f }
    return when {
        !back.active -> Modifier
        transition.targetState == EnterExitState.PostExit -> Modifier.backSheet(backdrop) { away.value }
        else -> Modifier.backUnderlay { away.value }
    }
}

// The sheet always leaves to the right, whichever edge the gesture started from.
@Composable
private fun Modifier.backSheet(backdrop: GraphicsLayer?, away: () -> Float): Modifier {
    val canvas = LocalPalette.current.canvas
    return graphicsLayer {
        val shift = away()
        translationX = size.width * shift
        shape = SheetShape
        clip = shift > 0f
        shadowElevation = if (shift > 0f) 16.dp.toPx() else 0f
    }.drawBehind {
        // Pages are translucent, so the sheet needs its own copy of the backdrop to hide the page beneath.
        drawRect(canvas)
        backdrop?.let { drawLayer(it) }
    }
}

/** [away] is 1 while the page is fully covered and 0 once it has taken its place. */
private fun Modifier.backUnderlay(away: () -> Float) = graphicsLayer {
    translationX = -size.width * Parallax * away()
}.drawWithContent {
    drawContent()
    drawRect(Color.Black.copy(alpha = Dim * away()))
}

private class PageBack {
    private val shift = Animatable(0f)
    var active by mutableStateOf(false)
        private set
    val away = { shift.value }

    suspend fun follow(progress: Float) {
        active = true
        shift.snapTo(progress)
    }

    suspend fun cancel() {
        shift.animateTo(0f, tween(Motion.pop, easing = Motion.easeOutQuad))
        active = false
    }

    suspend fun finish(close: () -> Unit) {
        active = true
        val duration = if (shift.value == 0f) PageBackMs else Motion.pop
        shift.animateTo(1f, tween(duration, easing = Motion.easeOutQuad))
        close()
        // The page is removed a frame later and cancels this. Bring it back only if it chose to stay open.
        delay(300)
        cancel()
    }
}

/** [name] must be stable: it keys the saved state of the page. */
internal class PageLayer(val name: String, val close: () -> Unit, val body: @Composable () -> Unit) {
    private val back = PageBack()

    /** While idle an open page hides everything beneath it. */
    val covers get() = !back.active

    @Composable
    fun sheet(backdrop: GraphicsLayer?): Modifier = if (back.active) Modifier.backSheet(backdrop, back.away) else Modifier

    fun underlay(): Modifier = if (back.active) Modifier.backUnderlay { 1f - back.away() } else Modifier

    /** Handles the back gesture and returns the action for the back button of this page. */
    @Composable
    fun backAction(): () -> Unit {
        val scope = rememberCoroutineScope()
        val reduced by rememberUpdatedState(LocalReduceMotion.current)
        PredictiveBackHandler { events ->
            var moved = false
            try {
                events.collect { event ->
                    if (!reduced) {
                        moved = true
                        back.follow(event.progress)
                    }
                }
            } catch (e: CancellationException) {
                if (moved) scope.launch { back.cancel() }
                throw e
            }
            // Key presses and the three-button bar send no movement.
            if (moved) scope.launch { back.finish(close) } else close()
        }
        return { if (reduced) close() else scope.launch { back.finish(close) } }
    }
}

/** Slides the opened page off before closing it; null on a page that is a route of its own. */
internal val LocalPageClose = staticCompositionLocalOf<(() -> Unit)?> { null }

internal val LocalPageLayers = staticCompositionLocalOf<MutableList<PageLayer>> { error("No PageStack") }

/**
 * Opens a page, such as a playlist, above the one that calls this. The caller stays composed and keeps its scroll
 * position, so the back gesture reveals the real page. The page closes when the call leaves the composition.
 */
@Composable
internal fun OpenPage(name: String, close: () -> Unit, body: @Composable () -> Unit) {
    val layers = LocalPageLayers.current
    val focus = LocalFocusManager.current
    val latestClose by rememberUpdatedState(close)
    val latestBody by rememberUpdatedState(body)
    DisposableEffect(layers, name) {
        val layer = PageLayer(name, { latestClose() }) { latestBody() }
        // The covered page keeps its focused field, which would hold the keyboard open.
        focus.clearFocus()
        layers.add(layer)
        onDispose { layers.remove(layer) }
    }
}

/** Draws [root] and the pages opened from it, each in its own [chrome]. */
@Composable
internal fun PageStack(
    backdrop: GraphicsLayer?,
    chrome: @Composable (opened: Boolean, body: @Composable () -> Unit) -> Unit,
    root: @Composable () -> Unit,
) {
    val layers = remember { mutableStateListOf<PageLayer>() }
    CompositionLocalProvider(LocalPageLayers provides layers) {
        Page(Modifier, layers.firstOrNull()) { chrome(false, root) }
        layers.forEachIndexed { index, layer ->
            key(layer.name) {
                val goBack = layer.backAction()
                Page(layer.sheet(backdrop), layers.getOrNull(index + 1)) {
                    CompositionLocalProvider(LocalPageClose provides goBack) { chrome(true, layer.body) }
                }
            }
        }
    }
}

@Composable
private fun Page(sheet: Modifier, cover: PageLayer?, content: @Composable () -> Unit) {
    val hidden = cover?.covers == true
    // A page that is not placed is neither drawn, touched nor read aloud, but keeps its state.
    Box(sheet.then(cover?.underlay() ?: Modifier).fillMaxSize().layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) { if (!hidden) placeable.place(0, 0) }
    }) { content() }
}
