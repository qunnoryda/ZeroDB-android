package app.zerodb.player

import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type
import kotlin.math.abs
import kotlin.math.roundToInt

/** Travel of the pill between the options: it runs a little past the slot and springs back. */
internal val SelectorSpring = spring<Float>(dampingRatio = .68f, stiffness = 420f, visibilityThreshold = .001f)

@Composable
internal fun PillSelector(
    labels: List<Int>,
    selected: Int,
    position: State<Float>,
    onDrag: (Float?) -> Unit,
    modifier: Modifier = Modifier,
    select: (Int) -> Unit,
) {
    val palette = LocalPalette.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val count = labels.size
    val selectItem by rememberUpdatedState(select)
    val haptics = LocalHapticFeedback.current
    val restingSlot by rememberUpdatedState(selected)
    val updateDrag by rememberUpdatedState(onDrag)
    var dragging by remember { mutableStateOf(false) }
    val pulse = rememberTapPulse()
    val moving by remember(position) { derivedStateOf { abs(position.value - restingSlot) > .015f } }
    val lift = lensLift(moving || dragging || pulse.active)
    val lens = rememberRefractingLens()
    Row(
        modifier.fillMaxWidth()
            .clip(CircleShape).background(palette.track).border(1.dp, palette.trackRim, CircleShape)
            .padding(3.dp).selectableGroup()
            .pointerInput(rtl, count) {
                var index = 0f
                var slot = 0
                fun move(x: Float) {
                    val fraction = x / size.width.coerceAtLeast(1)
                    index = ((if (rtl) 1f - fraction else fraction) * count - .5f).coerceIn(0f, count - 1f)
                    updateDrag(index)
                    if (index.roundToInt() != slot) {
                        slot = index.roundToInt()
                        haptics.performHapticFeedback(SlotTick)
                    }
                }
                detectHorizontalDragGestures(
                    onDragStart = { dragging = true; slot = restingSlot; move(it.x) },
                    onDragCancel = { dragging = false; updateDrag(null) },
                    onDragEnd = { dragging = false; selectItem(index.roundToInt()); updateDrag(null) },
                ) { change, _ ->
                    change.consume()
                    move(change.position.x)
                }
            }
            .drawWithContent {
                val slot = size.width / count
                val raised = lift.value.coerceIn(0f, 1f)
                val index = position.value.coerceIn(0f, count - 1f)
                // Past the first or last option the pill squeezes against the wall instead.
                val squeeze = (2.5f * abs(position.value - index)).coerceAtMost(.3f)
                val grow = 5.dp.toPx() * raised
                val width = slot * (1 - squeeze) + grow
                val height = size.height + grow
                val center = slot * (index + .5f) + slot * squeeze / 2 * if (index == 0f) -1 else 1
                val x = if (rtl) size.width - center else center
                val bounds = Rect(Offset(x - width / 2, (size.height - height) / 2), Size(width, height))
                val corners = CornerRadius(height / 2)
                drawRoundRect(lerp(palette.pill, palette.pill.copy(alpha = .55f), raised),
                    bounds.topLeft, bounds.size, corners)
                lens.draw(this, RoundRect(bounds, corners), raised, room = 6.dp) { drawContent() }
            },
    ) {
        labels.forEachIndexed { index, label ->
            Box(Modifier.weight(1f).heightIn(min = 40.dp)
                .selectable(selected == index, interactionSource = null, indication = null,
                    role = Role.Tab, onClick = tap {
                        if (selected == index) pulse.fire()
                        select(index)
                    })
                .padding(horizontal = 4.dp, vertical = Dimens.spaceXs),
                contentAlignment = Alignment.Center) {
                Text(stringResource(label), color = if (selected == index) palette.text else palette.secondary,
                    style = Type.cap, fontWeight = if (selected == index) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = TextAlign.Center)
            }
        }
    }
}
