package app.zerodb.player

import androidx.compose.animation.*
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.unit.Dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Motion
import kotlinx.coroutines.launch

/** Items above the screen after which the way back to the top is offered. */
private const val FarFromTop = 4

/** Room under the last row, so that [BackToTopButton] does not cover its end. */
internal val BackToTopRoom = Dimens.touchTarget + Dimens.spaceSm

@Composable
internal fun rememberFarFromTop(list: LazyListState): MutableTransitionState<Boolean> {
    val far by remember(list) { derivedStateOf { list.firstVisibleItemIndex >= FarFromTop } }
    return remember { MutableTransitionState(false) }.also { it.targetState = far }
}

/** Returns to the beginning of [list]. Its glass shows [page], recorded from the corner of the window; [bottom] is covered by the dock. */
@Composable
internal fun BoxScope.BackToTopButton(list: LazyListState, page: GraphicsLayer, bottom: Dp,
                                      visibility: MutableTransitionState<Boolean> = rememberFarFromTop(list)) {
    val reduced = LocalReduceMotion.current
    val scope = rememberCoroutineScope()
    AnimatedVisibility(visibility,
        Modifier.align(Alignment.BottomEnd).padding(end = Dimens.screenInset, bottom = bottom + Dimens.spaceXs),
        enter = if (reduced) EnterTransition.None else fadeIn(tween(Motion.pop)) + scaleIn(tween(Motion.pop), .8f),
        exit = if (reduced) ExitTransition.None else fadeOut(tween(Motion.pop)) + scaleOut(tween(Motion.pop), .8f)) {
        GlassRoundButton(page, R.drawable.arrow_up, R.string.back_to_top) {
            scope.launch { if (reduced) list.scrollToItem(0) else list.animateScrollToItem(0) }
        }
    }
}
