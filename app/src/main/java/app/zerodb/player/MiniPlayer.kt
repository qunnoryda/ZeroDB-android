package app.zerodb.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Type
import kotlin.math.abs
import kotlinx.coroutines.delay

@Composable
internal fun MiniPlayer(p: Deck, modifier: Modifier, openDevices: () -> Unit, open: () -> Unit) {
    val track = p.track
    val remote = p as? RemoteDeck
    val failure = (p as? Playback)?.takeIf { it.failed }
    val alarming = failure != null || remote?.silent == true
    val anchor = LocalPlayerAnchor.current
    val colors = MaterialTheme.colorScheme
    val cornerRadius = Dimens.radiusLarge
    val openWithTap = tap(open)
    val openPlayer by rememberUpdatedState(openWithTap)
    val position by rememberPosition(p)
    val playPress = remember { MutableInteractionSource() }
    val reduced = LocalReduceMotion.current
    val (playIcon, playAction) = when {
        failure != null -> R.drawable.refresh_artwork to R.string.retry
        p.playing -> R.drawable.pause to R.string.pause
        else -> R.drawable.play to R.string.play
    }
    val playLabel = stringResource(playAction)
    val title = track.title.ifBlank { stringResource(R.string.unknown_track) }
    val supportingText = when {
        failure != null -> stringResource(playbackErrorMessage(track.uri, failure.errorCode))
        remote?.silent == true -> stringResource(R.string.devices_silent, remote.device.title())
        p.buffering -> stringResource(R.string.player_buffering)
        else -> track.artist.ifBlank { stringResource(R.string.unknown_artist) }
    }
    val haptics = LocalHapticFeedback.current
    var direction by remember(p) { mutableIntStateOf(-1) }
    // "Previous" may only restart the track, then the next change is an ordinary move forward.
    LaunchedEffect(direction) {
        if (direction == 1) {
            delay(3_000)
            direction = -1
        }
    }
    var drag by remember { mutableStateOf<Float?>(null) }
    val shift by animateFloatAsState(if (reduced) 0f else drag ?: 0f,
        if (reduced || drag != null) snap() else spring(dampingRatio = .85f, stiffness = 420f),
        label = "Mini-player swipe")
    val goNext = {
        direction = -1
        p.next()
    }
    val goPrevious = {
        direction = 1
        if (p is Playback) p.player.seekToPreviousMediaItem() else p.previous()
    }
    val canSwitch by rememberUpdatedState<(Float) -> Boolean> { if (it < 0f) p.hasNext else p.hasPrevious }
    val switchBySwipe by rememberUpdatedState<(Float) -> Unit> {
        haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
        if (it < 0f) goNext() else goPrevious()
    }
    val nextLabel = stringResource(R.string.next)
    val previousLabel = stringResource(R.string.previous)

    Surface(
        modifier = modifier.fillMaxWidth().onGloballyPositioned { anchor.value = it.boundsInRoot() },
        shape = RoundedCornerShape(cornerRadius),
        color = Color.Transparent,
        contentColor = colors.onSurface,
    ) {
        Column(
            Modifier.glassSweep(track.uri)
                .background(Brush.verticalGradient(listOf(
                    colors.onSurface.copy(alpha = .09f),
                    colors.onSurface.copy(alpha = 0f),
                )))
                .pointerInput(Unit) {
                    val threshold = 24.dp.toPx()
                    var displacement = 0f
                    detectVerticalDragGestures(
                        onDragStart = { displacement = 0f },
                        onDragEnd = { if (displacement < -threshold) openPlayer() },
                    ) { _, delta -> displacement += delta }
                }
                .pointerInput(Unit) {
                    val threshold = 44.dp.toPx()
                    var distance = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { distance = 0f },
                        onDragCancel = { drag = null },
                        onDragEnd = {
                            if (abs(distance) >= threshold && canSwitch(distance)) switchBySwipe(distance)
                            drag = null
                        },
                    ) { change, delta ->
                        change.consume()
                        distance += delta
                        drag = if (canSwitch(distance)) distance else distance * .2f
                    }
                }
                .semantics {
                    customActions = buildList {
                        if (p.hasNext) add(CustomAccessibilityAction(nextLabel) { goNext(); true })
                        if (p.hasPrevious) add(CustomAccessibilityAction(previousLabel) { goPrevious(); true })
                    }
                }
                .clickable(onClickLabel = stringResource(R.string.now_playing), onClick = openWithTap)
                .drawBehind {
                    val duration = p.duration
                    if (duration > 0 && failure == null) {
                        val fraction = (position.toFloat() / duration).coerceIn(0f, 1f)
                        val thickness = 2.dp.toPx()
                        val inset = cornerRadius.toPx()
                        val railWidth = (size.width - 2 * inset).coerceAtLeast(0f)
                        val progressWidth = railWidth * fraction
                        val top = size.height - 2.dp.toPx() - thickness
                        val radius = CornerRadius(thickness / 2)
                        drawRoundRect(colors.outlineVariant, Offset(inset, top), Size(railWidth, thickness), radius)
                        if (progressWidth > 0f) {
                            val start = if (layoutDirection == LayoutDirection.Rtl) {
                                inset + railWidth - progressWidth
                            } else inset
                            drawRoundRect(colors.primary, Offset(start, top), Size(progressWidth, thickness), radius)
                        }
                    }
                },
        ) {
            Row(Modifier.heightIn(min = 58.dp).padding(end = 2.dp, top = 4.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.weight(1f).clipToBounds()) {
                    AnimatedContent(
                        MiniTrack(track.uri, p.covers, title, supportingText, alarming),
                        Modifier.fillMaxWidth().graphicsLayer { translationX = shift },
                        transitionSpec = { trackSlide(direction, reduced) },
                        contentKey = { it.uri },
                        label = "Mini-player track",
                    ) { shown ->
                        Row(Modifier.fillMaxWidth().padding(start = Dimens.spaceXs), verticalAlignment = Alignment.CenterVertically) {
                            Cover(shown.uri, Modifier.size(42.dp), coverUris = shown.covers)
                            Column(Modifier.weight(1f).padding(horizontal = Dimens.spaceSm)) {
                                Text(shown.title, style = Type.body, fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(shown.note, style = Type.cap,
                                    color = if (shown.alarming) colors.error else colors.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                AppIconButton(onClick = openDevices, modifier = Modifier.size(Dimens.touchTarget)) {
                    Icon(painterResource(remote?.device?.icon ?: R.drawable.devices),
                        if (remote == null) stringResource(R.string.devices)
                        else stringResource(R.string.devices_playing_on, remote.device.title()),
                        Modifier.size(Dimens.icon), tint = if (remote == null) colors.onSurface else colors.primary)
                }
                AppIconButton(
                    onClick = p::toggle,
                    modifier = Modifier.size(Dimens.touchTarget).semantics { contentDescription = playLabel },
                    interactionSource = playPress,
                ) {
                    Box(Modifier.size(34.dp).playerGlass(colors.primaryContainer, colors.onPrimaryContainer, playPress),
                        contentAlignment = Alignment.Center) {
                        AnimatedContent(
                            targetState = playIcon,
                            transitionSpec = {
                                if (reduced) EnterTransition.None togetherWith ExitTransition.None
                                else (fadeIn(tween(160)) + slideInVertically(
                                    spring(dampingRatio = .84f, stiffness = 650f),
                                ) { it / 3 }) togetherWith fadeOut(tween(90))
                            },
                            label = "Mini-player playback icon",
                        ) { icon ->
                            Icon(painterResource(icon), null, Modifier.size(Dimens.icon), tint = colors.onPrimaryContainer)
                        }
                    }
                }
            }
        }
    }
}

private data class MiniTrack(
    val uri: String,
    val covers: List<String>,
    val title: String,
    val note: String,
    val alarming: Boolean,
)
