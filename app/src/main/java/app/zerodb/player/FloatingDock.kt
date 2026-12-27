package app.zerodb.player

import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import androidx.compose.foundation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Type
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

internal val LocalDockInset = compositionLocalOf { 0.dp }

// SegmentTick only exists on Android 14+; older versions ignore it silently.
internal val SlotTick = if (Build.VERSION.SDK_INT >= 34) HapticFeedbackType.SegmentTick else HapticFeedbackType.TextHandleMove

internal fun Modifier.recordScene(scene: GraphicsLayer, visible: Boolean): Modifier {
    if (!visible || Build.VERSION.SDK_INT < 31) return this
    return drawWithContent {
        scene.record { this@drawWithContent.drawContent() }
        drawLayer(scene)
    }
}

@Composable
internal fun FloatingDock(
    selected: DockItem,
    onSelect: (DockItem) -> Unit,
    account: AccountViewModel,
    deck: Deck?,
    scene: GraphicsLayer,
    pageBackdrop: GraphicsLayer,
    modifier: Modifier,
    openDevices: () -> Unit,
    open: () -> Unit,
) {
    val rim = rememberGlassRim()
    val frame = modifier.windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)
        .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
        .padding(horizontal = 12.dp).padding(bottom = 7.dp).widthIn(max = 540.dp).fillMaxWidth()
    val haze = rememberGraphicsLayer()
    val behind = remember(scene, pageBackdrop, haze) { DockScene(scene, pageBackdrop, haze) }
    var navigationHeight by remember { mutableIntStateOf(0) }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        if (LocalBackdropSettings.current.enabled && Build.VERSION.SDK_INT >= 31 && navigationHeight > 0) {
            val bottomInset = WindowInsets.systemBars.union(WindowInsets.displayCutout)
                .asPaddingValues().calculateBottomPadding()
            val fadeHeight = bottomInset + 7.dp + with(LocalDensity.current) { navigationHeight.toDp() / 2 }
            DockBackdrop(behind, Modifier.matchParentSize(), fadeHeight)
        }
        Column(frame, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (deck != null) {
                GlassPlate(behind, PlayerCorner, Modifier.fillMaxWidth(), rim) {
                    MiniPlayer(deck, Modifier.fillMaxWidth(), openDevices = openDevices, open = open)
                }
            }
            DockNavigation(selected, onSelect, account, behind, rim,
                Modifier.fillMaxWidth().onSizeChanged { navigationHeight = it.height })
        }
    }
}

@Composable
private fun DockBackdrop(scene: DockScene, modifier: Modifier, fadeHeight: Dp) {
    val canvas = LocalPalette.current.canvas
    val blurRadius = 19.dp
    Box(modifier.wrapContentHeight(Alignment.Bottom, unbounded = true)) {
        Spacer(Modifier.fillMaxWidth().height(fadeHeight + blurRadius)
            .onGloballyPositioned { scene.hazeOrigin = it.positionInRoot() }
            .drawWithContent {
                if (scene.lensUp) {
                    scene.haze.record { this@drawWithContent.drawContent() }
                    drawLayer(scene.haze)
                } else drawContent()
            }
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithCache {
                val fade = Brush.verticalGradient(listOf(Color.Transparent, Color.Black),
                    startY = blurRadius.toPx(), endY = size.height)
                onDrawWithContent {
                    drawContent()
                    drawRect(Color.Black.copy(alpha = .20f))
                    drawRect(fade, blendMode = BlendMode.DstIn)
                }
            }
            .softBlur(blurRadius) { area ->
                drawRect(canvas, size = area)
                translate(-scene.hazeOrigin.x, -scene.hazeOrigin.y) { drawLayer(scene.page) }
            })
    }
}

private val PlayerCorner = 24.dp
private val DockHeight = 62.dp
/** Gap between the resting pill and the edge of the bar. */
private val DockPillInset = 4.dp
/** The row starts this far from the ends of the bar, the pill reaches this far past its tab. */
private val DockRowInset = 8.dp
/** Between the two pieces of glass. */
private val DockGap = 8.dp
private val DockAvatar = 52.dp
/** The avatar as an icon among the pages of the account. */
private val DockSmallAvatar = 26.dp
private val DockLargeAvatar = 32.dp
private val DockIcon = 24.dp
private val DockLargeIcon = 28.dp
private val DockLabelGap = 2.dp
private val DockLabelHeight = 14.sp

/** Room for the glass past the dock at rest: it swells and stretches after the finger. */
private val DockRoomX = 24.dp
private val DockRoomY = 18.dp

/** One piece of the glass, for its shadow. */
private data class PieceShape(val area: Rect) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density) =
        Outline.Rounded(RoundRect(area, CornerRadius(area.minDimension / 2)))
}

private fun DockPlate.area(unit: Float, at: Offset = Offset.Zero) =
    Rect(at + Offset((x - width / 2) * unit, (y - height / 2) * unit), Size(width * unit, height * unit))

/** Both pieces of glass in pixels. */
private class DockShape(density: Density, private val rtl: Boolean) {
    private val unit = density.density
    private val first = Path()
    private val second = Path()
    private val neck = Path()
    private val glass = Path()
    /** The last [outline] for the shader of the glass. */
    var edges = GlassOutline(Rect.Zero)
        private set

    private fun Rect.inDp() = Rect(left / unit, top / unit, right / unit, bottom / unit)

    /**
     * While the selection crosses the gap, a neck of glass joins both pieces, thins out and snaps.
     * The corner of the dock is drawn at [at].
     */
    fun outline(frame: DockFrame, at: Offset = Offset.Zero): Path {
        val a = frame.first.area(unit, at)
        val b = frame.second.area(unit, at)
        val radiusA = a.minDimension / 2
        val radiusB = b.minDimension / 2
        first.rewind()
        first.addRoundRect(RoundRect(a, CornerRadius(radiusA)))
        second.rewind()
        second.addRoundRect(RoundRect(b, CornerRadius(radiusB)))
        glass.rewind()
        val strength = MenuMotion.smooth(0f, .3f, frame.across) * (1f - MenuMotion.smooth(.55f, .95f, frame.across))
        if (strength < .01f) {
            edges = GlassOutline(a.inDp(), second = b.inDp())
            if (a.overlaps(b)) glass.op(first, second, PathOperation.Union)
            else {
                glass.addPath(first)
                glass.addPath(second)
            }
            return glass
        }
        val angle = lerp(.12f, .85f, strength)
        val sine = sin(angle)
        val cosine = cos(angle)
        val side = if (rtl) -1f else 1f
        val fromX = (if (rtl) a.left + radiusA else a.right - radiusA) + side * radiusA * cosine
        val toX = (if (rtl) b.right - radiusB else b.left + radiusB) - side * radiusB * cosine
        val middle = (a.center.y + b.center.y) / 2
        val half = minOf(radiusA, radiusB) * sine
        // The handles follow both round ends; their length leaves the neck this share of its root height.
        val handle = half * (1f - .8f * strength) / (.75f * cosine)
        val along = side * sine * handle
        val inwards = cosine * handle
        edges = GlassOutline(a.inDp(), second = b.inDp(), neckStart = fromX / unit, neckEnd = toX / unit,
            neckHalf = half / unit, neckPinch = inwards / unit, neckY = middle / unit)
        neck.rewind()
        neck.moveTo(fromX, middle - half)
        neck.cubicTo(fromX + along, middle - half + inwards, toX - along, middle - half + inwards, toX, middle - half)
        neck.lineTo(toX, middle + half)
        neck.cubicTo(toX - along, middle + half - inwards, fromX + along, middle + half - inwards, fromX, middle + half)
        neck.close()
        glass.op(first, second, PathOperation.Union)
        glass.op(glass, neck, PathOperation.Union)
        return glass
    }
}

/** Runs [DockMotion] frame by frame while something moves. */
@Stable
private class DockState(selected: DockItem) {
    var places by mutableStateOf(DockPlaces(360f, DockHeight.value, DockGap.value, DockRowInset.value, DockPillInset.value))
        private set
    val motion = DockMotion(selected.ordinal, places).apply {
        unfold(selected.ofAccount, atOnce = true)
        rest(selected.ordinal)
    }
    var frame by mutableStateOf(motion.step(0f))
        private set
    /** From here on the lens covers what is under it, and the tabs around it read as not chosen. */
    val covers by derivedStateOf { frame.up >= .25f }
    private val wake = Channel<Unit>(Channel.CONFLATED)

    fun change(action: DockMotion.() -> Unit) {
        motion.action()
        wake.trySend(Unit)
    }

    /** Steps only while the pieces of glass fold. */
    val spread by derivedStateOf { frame.spread }
    val slots by derivedStateOf { places.slots(spread) }
    val first by derivedStateOf { frame.first }
    val second by derivedStateOf { frame.second }

    fun layout(width: Float, height: Float, rtl: Boolean) {
        places = DockPlaces(width, height, DockGap.value, DockRowInset.value, DockPillInset.value, rtl)
        motion.layout(places)
        if (!motion.moving) frame = motion.step(0f)
    }

    suspend fun run(onFrame: (DockFrame) -> Unit) {
        while (true) {
            wake.receive()
            var last = withFrameNanos { it }
            do {
                withFrameNanos { now ->
                    frame = motion.step(((now - last) / 1e9f).coerceIn(0f, .05f))
                    last = now
                    onFrame(frame)
                }
            } while (frame.moving)
        }
    }
}

/** The node takes more room on each side, its neighbours do not notice. */
private fun Modifier.outset(x: Dp, y: Dp) = layout { measurable, constraints ->
    val left = x.roundToPx()
    val top = y.roundToPx()
    val placeable = measurable.measure(constraints.offset(2 * left, 2 * top))
    layout(placeable.width - 2 * left, placeable.height - 2 * top) { placeable.place(-left, -top) }
}

/** The tabs and the pages of the account, one half unfolded at a time. The selection rises into a lens that flies over both, the glass gives way to the finger. */
@Composable
private fun DockNavigation(
    selected: DockItem,
    onSelect: (DockItem) -> Unit,
    account: AccountViewModel,
    scene: DockScene,
    rim: Brush,
    modifier: Modifier,
) {
    val palette = LocalPalette.current
    val reduced = LocalReduceMotion.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val chosen = selected.ordinal
    val current by rememberUpdatedState(chosen)
    val state = remember { DockState(selected) }
    LaunchedEffect(state) { state.run { scene.lensUp = it.up >= .002f } }
    LaunchedEffect(selected, reduced) {
        state.change {
            unfold(selected.ofAccount, atOnce = reduced)
            if (reduced) rest(chosen) else select(chosen)
        }
    }
    val choose by rememberUpdatedState { slot: Int -> onSelect(DockItem.entries[slot]) }

    val place = remember { PagePlace() }
    val glassPlace = remember { PagePlace() }
    val room = with(density) { Offset(DockRoomX.roundToPx().toFloat(), DockRoomY.roundToPx().toFloat()) }
    val glass = rememberGraphicsLayer()
    val labels = rememberGraphicsLayer()
    val shape = remember(density, rtl) { DockShape(density, rtl) }
    val rimWidth = with(density) { 2.dp.toPx() }
    val lens = rememberDockLens(dark = palette.lensRim == Color.White)
    val blurred = LocalBackdropSettings.current.enabled && Build.VERSION.SDK_INT >= 31
    val resting = palette.pill.copy(alpha = .48f)

    val touch = if (reduced) Modifier else Modifier.pointerInput(state) {
        awaitEachGesture {
            val down = awaitFirstDown(pass = PointerEventPass.Initial)
            // The tabs keep their own clicks for the keyboard and TalkBack only.
            down.consume()
            val start = down.position
            state.change { press(start.x.toDp().value, start.y.toDp().value) }
            val from = state.motion.over
            var slot = from
            var chose = false
            try {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    change.consume()
                    if (!change.pressed) {
                        chose = !state.motion.away
                        break
                    }
                    val at = change.position
                    state.change { move(at.x.toDp().value, at.y.toDp().value) }
                    if (state.motion.over != slot) {
                        slot = state.motion.over
                        haptics.performHapticFeedback(SlotTick)
                    }
                }
            } finally {
                state.change { release(chose) }
            }
            if (chose) {
                if (slot == from) haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                choose(state.motion.selected)
                scope.launch {
                    // The screen may stay where it was: the pill goes back.
                    delay(600)
                    state.change { select(current) }
                }
            }
        }
    }

    Box(modifier.onGloballyPositioned(place::update)) {
        Box(Modifier.fillMaxWidth().height(DockHeight).onSizeChanged {
            with(density) { state.layout(it.width.toDp().value, it.height.toDp().value, rtl) }
        }) {
            repeat(2) { piece ->
                Spacer(Modifier.matchParentSize().graphicsLayer {
                    shadowElevation = 10.dp.toPx()
                    this.shape = PieceShape((if (piece == 0) state.first else state.second).area(this.density))
                })
            }
            Box(Modifier.matchParentSize().outset(DockRoomX, DockRoomY).onGloballyPositioned(glassPlace::update).drawWithContent {
                if (scene.lensUp) {
                    glass.record { this@drawWithContent.drawContent() }
                    drawLayer(glass)
                } else drawContent()
            }.drawWithContent {
                val outline = shape.outline(state.frame, room)
                clipPath(outline) {
                    this@drawWithContent.drawContent()
                    // Half of the line falls outside the glass and is cut off.
                    drawPath(outline, rim, style = Stroke(rimWidth))
                }
            }) {
                if (blurred && Build.VERSION.SDK_INT >= 33) BentFill(scene, glassPlace) { _, _ ->
                    shape.outline(state.frame, room)
                    shape.edges
                }
                else GlassFill(scene.page, glassPlace)
            }
            Spacer(Modifier.matchParentSize().drawBehind {
                val frame = state.frame
                val pill = Size(frame.width.dp.toPx(), frame.height.dp.toPx())
                if (frame.up < 1f) clipPath(shape.outline(frame)) {
                    drawRoundRect(resting.copy(alpha = resting.alpha * (1f - frame.up)),
                        Offset(frame.x.dp.toPx() - pill.width / 2, frame.y.dp.toPx() - pill.height / 2), pill,
                        CornerRadius(minOf(pill.width, pill.height) / 2))
                }
            })
            DockTabs(account, state, { if (state.covers) null else chosen }, Modifier.matchParentSize().then(touch).drawWithContent {
                // Without the shader the lens is see-through, so the plain labels give way to the magnified ones.
                if (lens.bends || state.frame.up < .002f) drawContent()
                else clipPath(lens.outline(this, state.frame), ClipOp.Difference) { this@drawWithContent.drawContent() }
            }, selected) { slot ->
                haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                choose(slot)
            }
            // The same tabs in the accent colour; they show only through the lens.
            if (!reduced) DockTabs(account, state, { ALL_TABS }, Modifier.matchParentSize().clearAndSetSemantics {}.drawWithContent {
                if (state.frame.up >= .002f) labels.record { this@drawWithContent.drawContent() }
            })
            if (!reduced) Spacer(Modifier.matchParentSize().drawBehind {
                val frame = state.frame
                if (frame.up < .002f) return@drawBehind
                val pill = lens.outline(this, frame)
                lens.draw(this, frame, labels) {
                    if (blurred) with(place) {
                        onPage {
                            drawLayer(scene.backdrop)
                            drawLayer(scene.page)
                            translate(scene.hazeOrigin.x, scene.hazeOrigin.y) { drawLayer(scene.haze) }
                        }
                    }
                    translate(-room.x, -room.y) { drawLayer(glass) }
                    if (frame.up < 1f) drawPath(pill, resting.copy(alpha = resting.alpha * (1f - frame.up)))
                }
            })
        }
    }
}

/** What lies behind the dock, in pixels of the whole window. */
private class DockScene(val page: GraphicsLayer, val backdrop: GraphicsLayer, val haze: GraphicsLayer) {
    var hazeOrigin by mutableStateOf(Offset.Zero)
    /** Only the raised lens needs [haze] and the glass as pictures of their own. */
    var lensUp by mutableStateOf(false)
}

/** Where a piece of the dock stands in the window. */
private class PagePlace {
    private var origin by mutableStateOf(Offset.Zero)

    fun update(at: LayoutCoordinates) {
        origin = at.positionInRoot()
    }

    /** Draws in pixels of the window. */
    fun DrawScope.onPage(draw: DrawScope.() -> Unit) = translate(-origin.x, -origin.y, draw)
}

@Composable
private fun rememberGlassRim(): Brush {
    val textColor = LocalPalette.current.text
    return remember(textColor) {
        Brush.linearGradient(listOf(
            Color.White.copy(alpha = .44f), textColor.copy(alpha = .09f),
            textColor.copy(alpha = .18f), Color.White.copy(alpha = .35f),
        ))
    }
}

/** The glass of the mini player. */
@Composable
private fun GlassPlate(scene: DockScene, corner: Dp, modifier: Modifier, rim: Brush, content: @Composable () -> Unit) {
    val place = remember { PagePlace() }
    val shape = RoundedCornerShape(corner)
    Box(modifier.onGloballyPositioned(place::update).shadow(10.dp, shape, clip = false).clip(shape).border(1.dp, rim, shape)) {
        if (LocalBackdropSettings.current.enabled && Build.VERSION.SDK_INT >= 33) BentFill(scene, place) { size, density ->
            GlassOutline(Rect(0f, 0f, size.width / density, size.height / density), corner.value)
        } else GlassFill(scene.page, place)
        content()
    }
}

/** Round button of the same glass as the mini player. [page] is the list below it, recorded from the corner of the window. */
@Composable
internal fun GlassRoundButton(page: GraphicsLayer, @DrawableRes icon: Int, label: Int, onClick: () -> Unit) {
    val palette = LocalPalette.current
    val backdrop = LocalPageBackdrop.current
    val rim = rememberGlassRim()
    val button = @Composable {
        AppIconButton(onClick, Modifier.size(Dimens.touchTarget)) {
            Icon(painterResource(icon), stringResource(label), Modifier.size(Dimens.icon), tint = palette.text)
        }
    }
    // Beside the side tabs the list does not start in the corner, so its picture would be out of place.
    if (backdrop != null && LocalDockInset.current > 0.dp) {
        val scene = remember(page, backdrop) { DockScene(page, backdrop, page) }
        GlassPlate(scene, Dimens.touchTarget / 2, Modifier.size(Dimens.touchTarget), rim, button)
    } else Surface(shape = CircleShape, color = palette.surface, border = BorderStroke(1.dp, palette.trackRim), content = button)
}

/** The page behind a piece of the dock, bent along the edge of the glass. */
@RequiresApi(33)
@Composable
private fun BoxScope.BentFill(scene: DockScene, place: PagePlace, edges: (Size, density: Float) -> GlassOutline) {
    val palette = LocalPalette.current
    val blur = with(LocalDensity.current) { DockGlassBlur.dp.toPx() }
    val glass = remember(palette.surface, blur) { BentGlass(palette.surface, blur) }
    Spacer(Modifier.matchParentSize().graphicsLayer {
        clip = true
        renderEffect = if (size.minDimension > 0f) glass.effect(size.width, size.height, density, edges(size, density)) else null
    }.drawBehind {
        drawRect(palette.canvas)
        with(place) {
            onPage {
                drawLayer(scene.backdrop)
                drawLayer(scene.page)
            }
        }
    })
}

/** Frosted page behind a piece of the dock. */
@Composable
private fun BoxScope.GlassFill(scene: GraphicsLayer, place: PagePlace) {
    val palette = LocalPalette.current
    val blurEnabled = LocalBackdropSettings.current.enabled
    val blurred = blurEnabled && Build.VERSION.SDK_INT >= 31
    if (blurred) {
        Box(Modifier.matchParentSize().background(palette.canvas).blur(12.dp).drawBehind {
            with(place) { onPage { drawLayer(scene) } }
        })
    }
    val opacity = when {
        blurred -> .51f
        blurEnabled -> .91f
        else -> 1f
    }
    Box(Modifier.matchParentSize().background(palette.surface.copy(alpha = opacity))
        .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = .08f), Color.Transparent))))
}

/** For [DockTabs]: every tab is drawn as chosen. */
private const val ALL_TABS = -1

@Composable
private fun DockTabs(
    profile: AccountViewModel,
    state: DockState,
    accented: () -> Int?,
    modifier: Modifier,
    selected: DockItem? = null,
    choose: ((Int) -> Unit)? = null,
) {
    val highlighted = accented()
    Box(modifier.selectableGroup(), contentAlignment = AbsoluteAlignment.TopLeft) {
        DockItem.entries.forEach { item ->
            val name = stringResource(item.label)
            // The folded half is out of reach for the keyboard and TalkBack, only its circle stays.
            val reachable = item.ordinal % DockHalf == 0 || item.ofAccount == selected?.ofAccount
            DockTab(item, name, profile, state, highlighted == ALL_TABS || highlighted == item.ordinal, when {
                choose == null -> Modifier
                !reachable -> Modifier.clearAndSetSemantics {}
                else -> Modifier.selectable(selected == item, interactionSource = null, indication = null, role = Role.Tab,
                    onClick = { choose(item.ordinal) }).semantics { contentDescription = name }
            })
        }
    }
}

/** An icon with its name. In a folded half the first item loses the name and becomes the round button. */
@Composable
private fun DockTab(item: DockItem, name: String, profile: AccountViewModel, state: DockState, active: Boolean, modifier: Modifier) {
    val palette = LocalPalette.current
    val iconsOnly = LocalDockIconsOnly.current
    val iconSize = if (iconsOnly) DockLargeIcon else DockIcon
    val color = if (active) palette.accent else palette.text
    val accountRing = palette.accent.copy(alpha = .72f)
    fun round() = when (item) {
        DockItem.Home -> state.spread
        DockItem.Account -> 1f - state.spread
        else -> 0f
    }
    Column(Modifier.layout { measurable, constraints ->
        val width = state.places.slot.dp.roundToPx().coerceAtLeast(0)
        val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width, minHeight = constraints.maxHeight))
        layout(width, placeable.height) { placeable.place(0, 0) }
    }.graphicsLayer {
        val slot = state.slots[item.ordinal]
        // The items move and stretch with their piece of the glass.
        val plate = if (item.ofAccount) state.second else state.first
        translationX = plate.map(slot.x).dp.toPx() - size.width / 2
        translationY = plate.y.dp.toPx() - size.height / 2
        scaleX = plate.scaleX
        scaleY = plate.scaleY
        alpha = slot.shown
    }.then(modifier), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        val content = Modifier.size(iconSize).graphicsLayer {
            val round = round()
            if (!iconsOnly) translationY = round * (DockLabelGap.toPx() + DockLabelHeight.toPx()) / 2
            val scale = if (item == DockItem.Account) lerp((if (iconsOnly) DockLargeAvatar else DockSmallAvatar) / DockAvatar, 1f, round)
                else lerp(1f, DockLargeIcon / iconSize, round)
            scaleX = scale
            scaleY = scale
        }
        if (item == DockItem.Account) Box(content.drawBehind {
            // The ring is scaled together with the avatar.
            if (active) drawCircle(accountRing, DockAvatar.toPx() / 2 + lerp(5f, 2f, round()).dp.toPx(),
                style = Stroke(lerp(2.4f, 1f, round()).dp.toPx()))
        }) { Box(Modifier.requiredSize(DockAvatar)) { ProfileAvatar(profile, DockAvatar) } }
        else Icon(painterResource(item.icon), null, content, tint = color)
        if (!iconsOnly) Text(name, Modifier.padding(top = DockLabelGap).graphicsLayer { alpha = 1f - MenuMotion.smooth(0f, .3f, round()) }
            .clearAndSetSemantics {}, style = Type.cap.copy(fontSize = 11.sp, lineHeight = DockLabelHeight),
            fontWeight = FontWeight.SemiBold, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
