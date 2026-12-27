package app.zerodb.player.ui.theme

import android.animation.ValueAnimator
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext

internal val LocalReduceMotion = staticCompositionLocalOf { false }

@Composable
internal fun rememberReduceMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    val key = Settings.Global.ANIMATOR_DURATION_SCALE
    fun reduced() = Settings.Global.getFloat(resolver, key, 1f) == 0f || !ValueAnimator.areAnimatorsEnabled()
    var reduce by remember(resolver) { mutableStateOf(reduced()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { reduce = reduced() }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(key), false, observer)
        reduce = reduced()
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return reduce
}

@Composable
internal fun Modifier.entering(
    index: Int = 0,
    heading: Boolean = false,
    large: Boolean = false,
    item: Boolean = false,
    panel: Boolean = false,
    /** The content draws past its bounds. A fading layer would cut that off until the fade ends. */
    spills: Boolean = false,
): Modifier {
    val window = LocalItemEntrance.current
    val animate = remember(window) { !item || window?.open == true }
    val reduced = LocalReduceMotion.current
    if (!animate) return this
    val progress = remember { Animatable(if (reduced) 1f else 0f) }
    val duration = when {
        large -> Motion.slide
        panel -> Motion.expand
        else -> Motion.enter
    }
    val delay = if (item && !heading && !large && !panel) Motion.itemDelay(index) else Motion.sectionDelay(index)
    LaunchedEffect(progress, reduced) {
        if (reduced) progress.snapTo(1f)
        else if (progress.value < 1f) {
            progress.animateTo(1f, tween(durationMillis = duration, delayMillis = delay, easing = LinearEasing))
        }
    }
    if (reduced) return this
    return graphicsLayer {
        val fraction = progress.value
        alpha = Motion.easeOutQuad.transform(fraction)
        if (spills) compositingStrategy = CompositingStrategy.ModulateAlpha
        val remaining = 1f - Motion.easeOutQuint.transform(fraction)
        if (heading) translationX = -Motion.slideOffset.toPx() * remaining
        else translationY = (if (large) Motion.riseOffset else Motion.enterOffset).toPx() * remaining
    }
}

private class InitialViewport { var open = true }
private val LocalItemEntrance = staticCompositionLocalOf<InitialViewport?> { null }

@Composable
internal fun ItemEntrance(enabled: Boolean = true, content: @Composable () -> Unit) {
    if (!enabled) {
        content()
        return
    }
    val window = remember { InitialViewport() }
    LaunchedEffect(window) {
        // The lazy list composes its first viewport during layout.
        withFrameNanos {}
        withFrameNanos { window.open = false }
    }
    CompositionLocalProvider(LocalItemEntrance provides window, content = content)
}

@Composable
internal fun Modifier.pressMotion(pressed: Boolean, idle: Color, pressedColor: Color): Modifier {
    val reduced = LocalReduceMotion.current
    if (reduced) return background(if (pressed) pressedColor else idle)
    // Scrolling composes many untouched tiles. Only a press needs a layer and an animator.
    var releasing by remember { mutableStateOf(false) }
    if (!pressed && !releasing) return if (idle == Color.Transparent) this else background(idle)
    val progress = remember { Animatable(0f) }
    LaunchedEffect(pressed) {
        releasing = true
        progress.animateTo(if (pressed) 1f else 0f, tween(Motion.press, easing = Motion.easeOutQuad))
        if (!pressed) releasing = false
    }
    return graphicsLayer { translationY = Motion.pressOffset.toPx() * progress.value }
        .drawBehind { drawRect(lerp(idle, pressedColor, progress.value)) }
}

@Composable
internal fun Modifier.buttonPress(interactions: InteractionSource): Modifier {
    if (LocalReduceMotion.current) return this
    val pressed by interactions.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) .97f else 1f,
        tween(if (pressed) Motion.press else Motion.popClose, easing = Motion.easeOutQuad),
        label = "Button press",
    )
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}
