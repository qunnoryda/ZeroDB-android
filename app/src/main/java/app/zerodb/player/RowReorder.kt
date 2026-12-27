package app.zerodb.player

import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.zerodb.player.ui.theme.Dimens

/** Width of the handle; rows that cannot be moved leave this place empty. */
internal val ReorderHandleWidth = 40.dp

/** Dragging of rows by a handle in a list whose items have string keys: playlists, favorites and the queue. */
internal class RowReorder(private val list: LazyListState, private val haptics: HapticFeedback) {
    /** The keys that can change places, in their real order. */
    internal var keys = emptyList<String>()
    internal var drop: (from: Int, to: Int) -> Unit = { _, _ -> }
    private var original = emptyList<String>()
    private var center by mutableFloatStateOf(0f)
    var dragged by mutableStateOf<String?>(null)
        private set
    /** The order to show while a row is being dragged. */
    var preview by mutableStateOf<List<String>?>(null)
        private set

    internal fun start(key: String) {
        val item = list.layoutInfo.visibleItemsInfo.find { it.key == key } ?: return
        original = keys
        preview = keys
        center = item.offset + item.size / 2f
        dragged = key
        haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
    }

    internal fun drag(key: String, amount: Float) {
        if (dragged == key) center += amount
    }

    internal fun finish(key: String) {
        val from = original.indexOf(key)
        val to = preview?.indexOf(key) ?: -1
        // A list that has changed under the finger keeps its order.
        if (dragged == key && from >= 0 && to >= 0 && from != to && keys == original) drop(from, to)
        cancel()
    }

    internal fun cancel() {
        dragged = null
        preview = null
        original = emptyList()
    }

    /** Moves the row over its neighbours and scrolls the list at its edges, until the finger is lifted. */
    internal suspend fun follow(key: String, edge: Float, scrollStep: Float) {
        while (dragged == key) {
            withFrameNanos { }
            val info = list.layoutInfo
            val ids = preview ?: continue
            val current = info.visibleItemsInfo.find { it.key == key } ?: continue
            val before = center < current.offset + current.size / 2f
            val toward = if (before) info.visibleItemsInfo else info.visibleItemsInfo.asReversed()
            val target = toward.firstOrNull { item ->
                val middle = item.offset + item.size / 2f
                item.key in ids && if (before) item.index < current.index && center <= middle
                    else item.index > current.index && center >= middle
            }
            if (target != null) {
                val from = ids.indexOf(key)
                val to = ids.indexOf(target.key)
                haptics.performHapticFeedback(SlotTick)
                // The list holds on to its first row by the key and would scroll away together with it.
                if (minOf(current.index, target.index) <= list.firstVisibleItemIndex) {
                    list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
                }
                preview = ids.toMutableList().apply { add(to, removeAt(from)) }
                // Scrolling now would measure the old order and use up the request above.
                continue
            }
            val step = when {
                center < info.viewportStartOffset + info.beforeContentPadding + edge -> -scrollStep
                center > info.viewportEndOffset - edge -> scrollStep
                else -> 0f
            }
            if (step != 0f) list.scrollBy(step)
        }
    }

    /** Keeps the dragged row under the finger and above the others. */
    fun lift(key: String): Modifier = if (dragged != key) Modifier else Modifier.zIndex(1f).graphicsLayer {
        val current = list.layoutInfo.visibleItemsInfo.find { it.key == key }
        translationY = if (current == null) 0f else center - (current.offset + current.size / 2f)
    }
}

/** [drop] gets the places in [keys]. Another [scope] is another list: a drag does not pass over to it. */
@Composable
internal fun rememberRowReorder(list: LazyListState, scope: Any?, keys: List<String>, drop: (from: Int, to: Int) -> Unit): RowReorder {
    val haptics = LocalHapticFeedback.current
    val reorder = remember(list, scope, haptics) { RowReorder(list, haptics) }
    SideEffect {
        reorder.keys = keys
        reorder.drop = drop
    }
    val density = LocalDensity.current
    LaunchedEffect(reorder, reorder.dragged, density) {
        val key = reorder.dragged ?: return@LaunchedEffect
        with(density) { reorder.follow(key, 40.dp.toPx(), 8.dp.toPx()) }
    }
    return reorder
}

@Composable
internal fun ReorderHandle(reorder: RowReorder, key: String, moveUp: (() -> Unit)?, moveDown: (() -> Unit)?) {
    val moveUpLabel = stringResource(R.string.move_track_up)
    val moveDownLabel = stringResource(R.string.move_track_down)
    Icon(painterResource(R.drawable.reorder), stringResource(R.string.reorder_track),
        Modifier.size(width = ReorderHandleWidth, height = Dimens.touchTarget).semantics {
            customActions = buildList {
                moveUp?.let { add(CustomAccessibilityAction(moveUpLabel) { it(); true }) }
                moveDown?.let { add(CustomAccessibilityAction(moveDownLabel) { it(); true }) }
            }
        }.pointerInput(reorder, key) {
            detectVerticalDragGestures(
                onDragStart = { reorder.start(key) },
                onDragEnd = { reorder.finish(key) },
                onDragCancel = reorder::cancel,
            ) { _, amount -> reorder.drag(key, amount) }
        }.padding(horizontal = 10.dp, vertical = 12.dp))
}
