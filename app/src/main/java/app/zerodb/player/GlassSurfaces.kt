package app.zerodb.player

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Window
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector
import androidx.compose.animation.core.TwoWayConverter
import androidx.compose.animation.core.VectorizedFiniteAnimationSpec
import androidx.compose.animation.core.Easing
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Motion
import app.zerodb.player.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.roundToInt

internal val LocalGlassWindow = staticCompositionLocalOf<Window?> { null }

private data class GlassFrame(val image: ImageBitmap, val origin: IntOffset, val windowSize: IntSize)

@Composable
private fun rememberGlassFrame(): GlassFrame? {
    val source = LocalGlassWindow.current
    if (!LocalBackdropSettings.current.enabled || source == null ||
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    return produceState<GlassFrame?>(null, source) { value = captureGlass(source) }.value
}

private suspend fun captureGlass(window: Window): GlassFrame? {
    val decor = window.decorView
    val width = decor.width
    val height = decor.height
    if (width <= 0 || height <= 0) return null
    val origin = IntArray(2).also(decor::getLocationOnScreen)
    val scale = minOf(1f, 128f / width, 320f / height)
    val thumbnail = Bitmap.createBitmap(
        (width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1),
        Bitmap.Config.ARGB_8888,
    )
    val copied = suspendCancellableCoroutine { result ->
        try {
            PixelCopy.request(window, Rect(0, 0, width, height), thumbnail,
                { status -> result.resume(status == PixelCopy.SUCCESS) }, Handler(Looper.getMainLooper()))
        } catch (_: IllegalArgumentException) {
            result.resume(false)
        }
    }
    if (!copied) return null
    val image = withContext(Dispatchers.Default) { blurGrid(thumbnail, radius = 2).asImageBitmap() }
    return GlassFrame(image, IntOffset(origin[0], origin[1]), IntSize(width, height))
}

@Composable
private fun glassModifier(frame: GlassFrame?, shape: Shape): Modifier {
    val palette = LocalPalette.current
    val blurEnabled = LocalBackdropSettings.current.enabled
    val origin = remember { mutableStateOf(Offset.Unspecified) }
    return Modifier.clip(shape)
        .onGloballyPositioned { origin.value = it.positionOnScreen() }
        .drawBehind {
            val position = origin.value
            val aligned = frame != null && position.isSpecified && position.x.isFinite() && position.y.isFinite()
            if (frame != null && aligned) {
                drawImage(frame.image,
                    dstOffset = frame.origin - IntOffset(position.x.roundToInt(), position.y.roundToInt()),
                    dstSize = frame.windowSize, filterQuality = FilterQuality.Low)
            }
            drawRect(palette.surface.copy(alpha = when {
                aligned -> .85f
                blurEnabled -> .95f
                else -> 1f
            }))
        }
        .border(1.dp, palette.hairline, shape)
}

/** Opacity of a button whose glass becomes the menu: it gives way as the menu leaves and is back as the menu lands. */
@Composable
internal fun menuAnchorAlpha(expanded: Boolean): State<Float> {
    val reduced = LocalReduceMotion.current
    return animateFloatAsState(
        if (expanded && !reduced) 0f else 1f,
        if (reduced) snap() else if (expanded) tween(110) else tween(115, delayMillis = MenuMotion.closeMs - 115),
        label = "Menu button handoff",
    )
}

/** With [anchorFace] the menu grows out of the button's own shape; [above] opens it upwards, centered over a pill button. */
@Composable
internal fun MoreMenu(
    expanded: Boolean, onDismissRequest: () -> Unit, anchorFace: Brush? = null, above: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val visibility = remember { MutableTransitionState(false) }
    visibility.targetState = expanded
    if (!expanded && !visibility.currentState && visibility.isIdle) return

    val frame = rememberGlassFrame()
    val blurEnabled = LocalBackdropSettings.current.enabled
    val reduced = LocalReduceMotion.current
    val palette = LocalPalette.current
    val horizontal = 16.dp
    // Room for the overshoot, about a seventh of the way.
    val vertical = if (above) 88.dp else 60.dp
    val density = LocalDensity.current
    val margin = with(density) { Dimens.spaceXs.roundToPx() }
    val gutter = with(density) { IntOffset(horizontal.roundToPx(), vertical.roundToPx()) }
    var anchor by remember { mutableStateOf(Offset.Unspecified) }
    var anchorSize by remember { mutableStateOf(IntSize.Zero) }
    val position = remember(margin, gutter, above) {
        GlassMenuPosition(margin, gutter, above, onAnchorSize = { anchorSize = it }) { anchor = it }
    }
    val dismiss by rememberUpdatedState(onDismissRequest)

    // Space outside the final card lets the glass start over the button and overshoot both edges.
    Popup(position, onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = true, clippingEnabled = false)) {
        AnimatedVisibility(visibleState = visibility, enter = EnterTransition.None, exit = ExitTransition.None) {
            @Composable
            fun motion(name: String, easing: Easing) = transition.animateFloat(
                transitionSpec = {
                    when {
                        reduced -> snap()
                        targetState == EnterExitState.Visible -> tween(MenuMotion.openMs, easing = easing)
                        else -> tween(MenuMotion.closeMs, easing = MenuMotion.close)
                    }
                }, label = name,
            ) { if (it == EnterExitState.Visible) 1f else 0f }

            val reach by motion("Menu leading edge", MenuMotion.reach)
            val length by motion("Menu height", MenuMotion.length)
            val across by motion("Menu outer edge", MenuMotion.across)
            val width by motion("Menu width", MenuMotion.width)
            val surface by motion("Menu glass", MenuMotion.surface)
            val fade by transition.animateFloat(
                transitionSpec = {
                    if (reduced || targetState == EnterExitState.Visible) snap() else tween(120)
                }, label = "Menu dismissal",
            ) { if (it == EnterExitState.Visible) 1f else 0f }
            val outline = remember { Path() }
            val origin = remember { mutableStateOf(Offset.Unspecified) }
            Box {
                Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { dismiss() } })
                Box(Modifier.padding(horizontal, vertical)
                    .widthIn(min = 168.dp, max = 280.dp).width(IntrinsicSize.Max).heightIn(max = if (above) 560.dp else 360.dp)
                    .onGloballyPositioned { origin.value = it.positionOnScreen() }
                    .drawWithContent {
                        if (!anchor.isSpecified) return@drawWithContent
                        val x = anchor.x
                        val y = anchor.y
                        val up = y > center.y
                        val leftward = x > center.x
                        val radius = 22.dp.toPx()
                        val morph = anchorFace != null && !reduced && anchorSize != IntSize.Zero
                        val initialWidth = if (morph) anchorSize.width.toFloat() else 2 * radius
                        val initialHeight = if (morph) anchorSize.height.toFloat() else 2 * radius
                        val w = lerp(initialWidth, size.width, width)
                        val h = lerp(initialHeight, size.height, length)
                        val left = if (leftward) lerp(x - initialWidth / 2, 0f, across)
                            else lerp(x + initialWidth / 2, size.width, across) - w
                        val top = if (up) lerp(y - initialHeight / 2, 0f, reach)
                            else lerp(y + initialHeight / 2, size.height, reach) - h
                        val round = lerp(if (morph && !above) Dimens.radiusLarge.toPx() else minOf(w, h) / 2,
                            Dimens.radiusLarge.toPx(),
                            MenuMotion.smooth(.55f, .85f, surface))
                        outline.rewind()
                        outline.addRoundRect(RoundRect(left, top, left + w, top + h, CornerRadius(round)))
                        val frost = MenuMotion.smooth(0f, .3f, surface)
                        val handoff = MenuMotion.smooth(0f, .10f, surface)
                        clipPath(outline) {
                            if (morph && frost < 1f) {
                                drawRoundRect(anchorFace, Offset(left, top), Size(w, h),
                                    CornerRadius(round), alpha = handoff * (1f - frost))
                            }
                            val screen = origin.value
                            if (frame != null && screen.isSpecified && screen.x.isFinite() && screen.y.isFinite()) {
                                drawImage(frame.image,
                                    dstOffset = frame.origin - IntOffset(screen.x.roundToInt(), screen.y.roundToInt()),
                                    dstSize = frame.windowSize, filterQuality = FilterQuality.Low, alpha = frost)
                            }
                            val opacity = when {
                                frame != null -> .85f
                                blurEnabled -> .96f
                                else -> 1f
                            }
                            drawPath(outline, palette.surface.copy(alpha = opacity * frost))
                            val dx = if (leftward) left + w - size.width else left
                            val dy = if (up) top + h - size.height else top
                            translate(dx, dy) { this@drawWithContent.drawContent() }
                        }
                        if (morph) {
                            drawRoundRect(palette.text.copy(alpha = .19f * handoff),
                                Offset(left, top), Size(w, h), CornerRadius(round), style = Stroke(1.dp.toPx()))
                        }
                    }) {
                    Column(Modifier.graphicsLayer {
                        val focus = MenuMotion.smooth(.3f, .7f, surface) * fade
                        alpha = focus
                        transformOrigin = TransformOrigin(
                            if (above) .5f else if (anchor.isSpecified && anchor.x > size.width / 2) 1f else 0f,
                            if (anchor.isSpecified && anchor.y > size.height / 2) 1f else 0f,
                        )
                        scaleX = 1f + .22f * (1f - MenuMotion.smooth(.45f, 1f, surface))
                        scaleY = scaleX
                        if (blurEnabled && Build.VERSION.SDK_INT >= 31) {
                            val blur = 8.dp.toPx() * (1f - focus)
                            renderEffect = if (blur >= .5f) BlurEffect(blur, blur) else null
                        } else renderEffect = null
                    }.verticalScroll(rememberScrollState()).padding(vertical = Dimens.spaceXs),
                        content = content)
                }
            }
        }
    }
}

private class GlassMenuPosition(
    private val margin: Int,
    private val gutter: IntOffset = IntOffset.Zero,
    private val above: Boolean = false,
    private val onAnchorSize: (IntSize) -> Unit = {},
    private val onLaunchPoint: (Offset) -> Unit,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize,
    ): IntOffset {
        val width = popupContentSize.width - 2 * gutter.x
        val height = popupContentSize.height - 2 * gutter.y
        val preferredX = if (above) anchorBounds.left + (anchorBounds.width - width) / 2
            else if (layoutDirection == LayoutDirection.Ltr) anchorBounds.right - width else anchorBounds.left
        val preferredY = if (above) anchorBounds.top - margin - height
            else if (anchorBounds.bottom + height <= windowSize.height - margin) anchorBounds.bottom
            else anchorBounds.top - height
        val offset = IntOffset(
            preferredX.coerceIn(margin, (windowSize.width - width - margin).coerceAtLeast(margin)),
            preferredY.coerceIn(margin, (windowSize.height - height - margin).coerceAtLeast(margin)),
        )
        onAnchorSize(IntSize(anchorBounds.width, anchorBounds.height))
        onLaunchPoint(Offset(
            anchorBounds.left + anchorBounds.width / 2f - offset.x,
            anchorBounds.top + anchorBounds.height / 2f - offset.y,
        ))
        return offset - gutter
    }
}

@Composable
internal fun DialogAction(
    label: String,
    enabled: Boolean = true,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    PrimaryButton(onClick = onClick, enabled = enabled, destructive = destructive) { Text(label) }
}

@Composable
internal fun GlassDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable (confirm: (() -> Unit) -> Unit) -> Unit,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    dismissEnabled: Boolean = true,
    onDismissStart: () -> Unit = {},
) {
    val frame = rememberGlassFrame()
    val palette = LocalPalette.current
    val shape = RoundedCornerShape(Dimens.radiusLarge)
    val reduced = LocalReduceMotion.current
    val dismiss by rememberUpdatedState(onDismissRequest)
    var closing by remember { mutableStateOf(false) }
    val close = {
        if (dismissEnabled && !closing) {
            closing = true
            onDismissStart()
        }
    }
    val confirm: (() -> Unit) -> Unit = { action ->
        if (!closing) {
            closing = true
            action()
        }
    }
    val progress = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(closing, reduced) {
        if (reduced) progress.snapTo(if (closing) 0f else 1f)
        else progress.animateTo(if (closing) 0f else 1f, tween(
            if (closing) Motion.sheetClose else Motion.sheet,
            easing = if (closing) Motion.sheetCloseEasing else Motion.sheetOpenEasing,
        ))
        if (closing) dismiss()
    }
    AlertDialog(
        onDismissRequest = close,
        confirmButton = { confirmButton(confirm) },
        dismissButton = {
            QuietButton(onClick = close, enabled = dismissEnabled && !closing, color = palette.secondary) {
                Text(stringResource(R.string.cancel))
            }
        },
        title = title?.let { heading -> { ProvideTextStyle(Type.h3, heading) } },
        text = {
            val host = LocalView.current.parent as? DialogWindowProvider
            SideEffect { host?.window?.setWindowAnimations(0) }
            text?.invoke()
        },
        modifier = Modifier.graphicsLayer {
            if (!reduced) {
                val fraction = progress.value.coerceIn(0f, 1f)
                translationY = Motion.enterOffset.toPx() * (1f - fraction)
                scaleX = .98f + .02f * fraction
                scaleY = scaleX
                alpha = fraction
            }
        }.then(glassModifier(frame, shape)),
        shape = shape, containerColor = Color.Transparent, tonalElevation = 0.dp,
        titleContentColor = palette.text, textContentColor = palette.secondary,
    )
}

/**
 * The sheet settles after every fling of the list inside it, even when it has not moved. Such a movement to the same
 * place has to end at once: until it does, the list stays stretched at its edge and looks frozen.
 */
private class SheetMotion<T>(private val spec: FiniteAnimationSpec<T>) : FiniteAnimationSpec<T> {
    override fun <V : AnimationVector> vectorize(converter: TwoWayConverter<T, V>): VectorizedFiniteAnimationSpec<V> {
        val moving = spec.vectorize(converter)
        return object : VectorizedFiniteAnimationSpec<V> by moving {
            override fun getDurationNanos(initialValue: V, targetValue: V, initialVelocity: V) =
                if (initialValue == targetValue) 0L else moving.getDurationNanos(initialValue, targetValue, initialVelocity)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GlassSheet(
    title: String,
    onDismissRequest: () -> Unit,
    @DrawableRes icon: Int,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val frame = rememberGlassFrame()
    val palette = LocalPalette.current
    val shape = RoundedCornerShape(topStart = Dimens.radiusLarge, topEnd = Dimens.radiusLarge)
    val reduced = LocalReduceMotion.current
    val base = MaterialTheme.motionScheme
    val scheme = remember(base, reduced) {
        object : MotionScheme by base {
            override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> =
                if (reduced) snap() else SheetMotion(tween(Motion.sheet, easing = Motion.sheetOpenEasing))

            override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> =
                if (reduced) snap() else tween(Motion.sheetClose, easing = Motion.sheetCloseEasing)

            override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> =
                if (reduced) snap() else tween(Motion.sheetDim, easing = Motion.easeOutQuad)
        }
    }
    MaterialTheme(motionScheme = scheme) {
        val sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))
        val scope = rememberCoroutineScope()
        val dismiss by rememberUpdatedState(onDismissRequest)
        ModalBottomSheet(
            onDismissRequest = onDismissRequest,
            sheetState = sheetState,
            shape = shape, containerColor = Color.Transparent, contentColor = palette.text, tonalElevation = 0.dp,
            dragHandle = null, contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
            scrimColor = palette.canvas.copy(alpha = .30f),
        ) {
            Column(glassModifier(frame, shape).fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))) {
                Box(
                    Modifier.align(Alignment.CenterHorizontally).padding(top = Dimens.spaceSm)
                        .size(width = Dimens.spaceXl, height = 4.dp)
                        .background(palette.secondary.copy(alpha = .65f), CircleShape),
                )
                Row(
                    Modifier.fillMaxWidth().padding(start = Dimens.spaceLg, end = Dimens.spaceSm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconBadge(icon, Dimens.spaceXl)
                    Column(Modifier.weight(1f).padding(horizontal = Dimens.spaceSm, vertical = Dimens.spaceXs)) {
                        Text(title, Modifier.semantics { heading() }, style = Type.h3,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (!subtitle.isNullOrBlank()) {
                            Text(subtitle, style = Type.cap, color = palette.secondary,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    actions()
                    AppIconButton(onClick = {
                        scope.launch {
                            sheetState.hide()
                            if (!sheetState.isVisible) dismiss()
                        }
                    }) {
                        Box(Modifier.size(34.dp).background(palette.glassCard, CircleShape),
                            contentAlignment = Alignment.Center) {
                            Icon(painterResource(R.drawable.close), stringResource(R.string.close_panel),
                                Modifier.size(Dimens.icon), tint = palette.secondary)
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(horizontal = Dimens.spaceLg), color = palette.hairline)
                Spacer(Modifier.height(4.dp))
                content()
            }
        }
    }
}
