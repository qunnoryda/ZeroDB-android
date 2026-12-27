package app.zerodb.player

import android.os.Build
import androidx.compose.animation.core.EaseInOutSine
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Type
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** The active line grows by this much; every line is wrapped with room for it, so growing never moves the words. */
private const val ACTIVE_SCALE = 1.22f
private const val QUICK_LINE_MS = 1_200L
private const val BROWSE_PAUSE_MS = 3_000L

/** A blurred layer cuts off whatever leaves its bounds, so it is larger than the text by this halo on every side. */
private val blurHalo = 10.dp

/** Blur of the lines one, two and more steps away from the active one. */
private val lineBlur = listOf(0.dp, 1.dp, 2.2.dp, 3.8.dp)

// Slint's spring(0) of 240 ms and 160 ms: stiffness = (2π / duration)².
private const val MOVE_STIFFNESS = 685f
private const val QUICK_MOVE_STIFFNESS = 1_540f

private class LineSlot(val layout: TextLayoutResult, val top: Int, val height: Int) {
    val middle get() = top + height / 2

    /** Where the first n letters end, spaces not counted, if the rows of the line stood one after another. */
    private val ends by lazy(LazyThreadSafetyMode.NONE) {
        val text = layout.layoutInput.text.text
        val out = ArrayList<Float>(text.length + 1).apply { add(0f) }
        var before = 0f
        for (row in 0 until layout.lineCount) {
            for (index in layout.getLineStart(row) until layout.getLineEnd(row)) {
                if (text[index].isWhitespace()) continue
                val box = layout.getBoundingBox(index)
                val end = if (layout.isRightToLeft(row)) layout.getLineRight(row) - box.left else box.right - layout.getLineLeft(row)
                out += maxOf(out.last(), before + end)
            }
            before += layout.getLineRight(row) - layout.getLineLeft(row)
        }
        out
    }

    fun place(letters: Int) = ends[letters.coerceIn(0, ends.lastIndex)]
}

private fun TextLayoutResult.isRightToLeft(row: Int) = getParagraphDirection(getLineStart(row)) == ResolvedTextDirection.Rtl

/** How far each line still is from its place while the list catches up with the song. */
private class LineWave(count: Int) {
    val lag = Array(count) { mutableFloatStateOf(0f) }
    val velocity = FloatArray(count)
}

/**
 * Synced lyrics as on the desktop (`ui/lyrics.slint`): the active line is filled as it is sung, the others go out of
 * focus with distance, and on a change the lines follow one another in a short wave.
 */
@Composable
internal fun SyncedLyrics(
    lyrics: List<LrcLine>,
    deck: Deck,
    offsetMs: Long,
    following: Boolean,
    modifier: Modifier = Modifier,
) {
    val reduced = LocalReduceMotion.current
    val duration = deck.duration
    val lines = remember(lyrics, duration) { lyricsTimeline(lyrics, duration) }
    val position = rememberKaraokePosition(deck)
    val active by remember(lines, position, offsetMs) {
        derivedStateOf { activeLyricIndex(lines, lyricsTime(position.value, offsetMs)) }
    }
    val quick = active >= 0 && active < lines.lastIndex && lines[active + 1].startMs - lines[active].startMs < QUICK_LINE_MS
    val blurAllowed = LocalBackdropSettings.current.enabled && Build.VERSION.SDK_INT >= 31
    val canSeek = deck.canSeek && (deck as? Playback)?.failed != true
    val seekLabel = stringResource(R.string.lyrics_seek_line)
    val scroll = remember(lyrics) { ScrollState(0) }
    var browsing by remember(lyrics) { mutableStateOf(false) }

    LaunchedEffect(scroll) {
        scroll.interactionSource.interactions.collect { if (it is DragInteraction.Start) browsing = true }
    }
    LaunchedEffect(browsing, scroll.isScrollInProgress) {
        if (browsing && !scroll.isScrollInProgress) {
            delay(BROWSE_PAUSE_MS)
            browsing = false
        }
    }

    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val viewport = constraints.maxHeight
        val inset = with(density) { Dimens.spaceLg.roundToPx() }
        val slots = remember(lines, constraints.maxWidth, density, measurer) {
            val width = ((constraints.maxWidth - inset * 2) / ACTIVE_SCALE).toInt().coerceAtLeast(1)
            val gap = with(density) { Dimens.spaceMd.roundToPx() }
            val minHeight = with(density) { Dimens.touchTarget.roundToPx() }
            var top = inset
            lines.map { line ->
                val layout = measurer.measure(line.text, Type.h3, constraints = Constraints(maxWidth = width))
                val height = ((layout.size.height * ACTIVE_SCALE).roundToInt() + gap).coerceAtLeast(minHeight)
                LineSlot(layout, top, height).also { top += height }
            }
        }
        val total = slots.last().let { it.top + it.height } + inset
        val wave = remember(slots) { LineWave(slots.size) }
        // One screen above and below stays composed: the lines that a wave brings in are already there.
        val shown by remember(slots, viewport) {
            derivedStateOf {
                val from = scroll.value - viewport
                val to = scroll.value + viewport * 2
                val first = slots.indexOfFirst { it.top + it.height >= from }.coerceAtLeast(0)
                first..slots.indexOfLast { it.top <= to }.coerceAtLeast(first)
            }
        }

        LaunchedEffect(active, slots, viewport, following, browsing, reduced) {
            if (!following || browsing) {
                wave.lag.forEach { it.floatValue = 0f }
                wave.velocity.fill(0f)
                return@LaunchedEffect
            }
            // The active line stays a third of the way down, where the desktop keeps it.
            val target = if (active < 0) 0 else slots[active].middle - viewport / 3
            val before = scroll.value
            val limit = (total - viewport).coerceAtLeast(0)
            // Laying out sets maxValue; the first jump has to wait for it.
            snapshotFlow { scroll.maxValue }.first { it == limit }
            scroll.dispatchRawDelta(target.coerceIn(0, limit) - before.toFloat())
            val moved = (scroll.value - before).coerceIn(-viewport, viewport).toFloat()
            val visible = shown
            val firstPlacement = before == 0 && active > 0 && slots[active].top > viewport
            wave.lag.forEachIndexed { index, lag ->
                if (reduced || firstPlacement || index !in visible) {
                    lag.floatValue = 0f
                    wave.velocity[index] = 0f
                } else lag.floatValue += moved
            }
            for (index in visible) {
                val lag = wave.lag[index]
                if (lag.floatValue == 0f) continue
                launch {
                    delay(min(abs(index - active), 6) * if (quick) 5L else 10L)
                    animate(lag.floatValue, 0f, wave.velocity[index],
                        spring(Spring.DampingRatioNoBouncy, if (quick) QUICK_MOVE_STIFFNESS else MOVE_STIFFNESS)) { value, velocity ->
                        lag.floatValue = value
                        wave.velocity[index] = velocity
                    }
                }
            }
        }

        Box(Modifier.fillMaxSize().verticalScroll(scroll)) {
            Box(Modifier.fillMaxWidth().height(with(density) { total.toDp() })) {
                for (index in shown) key(index) {
                    val slot = slots[index]
                    LyricLine(
                        text = lines[index].text,
                        layout = slot.layout,
                        // Before the first line everything is ahead, so nothing is in focus yet.
                        distance = if (active < 0) 2 else abs(index - active),
                        sung = {
                            when {
                                index == active -> lines[index].smoothFill(lyricsTime(position.value, offsetMs), slot::place)
                                index < active -> Float.MAX_VALUE
                                else -> 0f
                            }
                        },
                        blurred = blurAllowed && following && !browsing,
                        // Scrolled by hand, the text is there to be read.
                        dimmed = following && !browsing,
                        quick = quick,
                        modifier = Modifier.offset { IntOffset(0, slot.top) }
                            .fillMaxWidth()
                            .height(with(density) { slot.height.toDp() })
                            .graphicsLayer { translationY = wave.lag[index].floatValue }
                            .padding(horizontal = Dimens.spaceMd)
                            .clip(RoundedCornerShape(Dimens.radiusSmall))
                            .clickable(enabled = canSeek, onClickLabel = seekLabel, onClick = tap {
                                deck.seek(lyricSeekPosition(lines[index], offsetMs, deck.duration))
                                browsing = false
                            })
                            .padding(horizontal = Dimens.spaceLg - Dimens.spaceMd),
                    )
                }
            }
        }
    }
}

@Composable
private fun LyricLine(
    text: String,
    layout: TextLayoutResult,
    distance: Int,
    sung: () -> Float,
    blurred: Boolean,
    dimmed: Boolean,
    quick: Boolean,
    modifier: Modifier,
) {
    val palette = LocalPalette.current
    val reduced = LocalReduceMotion.current
    val isActive = distance == 0
    val blend = if (reduced) snap<Float>() else tween(if (quick) 180 else 260, easing = EaseInOutSine)
    val focus by animateFloatAsState(if (isActive) 1f else 0f, blend, label = "Lyric focus")
    val bright by animateFloatAsState(when {
        !dimmed || distance <= 1 -> .75f
        distance == 2 -> .6f
        distance <= 4 -> .48f
        else -> .36f
    }, blend, label = "Lyric brightness")
    val blur by animateFloatAsState(if (blurred) lineBlur[distance.coerceAtMost(3)].value else 0f, blend, label = "Lyric blur")
    val scale by animateFloatAsState(
        if (isActive) ACTIVE_SCALE else 1f,
        if (reduced) snap() else spring(Spring.DampingRatioNoBouncy, if (quick) QUICK_MOVE_STIFFNESS else MOVE_STIFFNESS),
        label = "Lyric scale",
    )
    val size = with(LocalDensity.current) {
        DpSize(layout.size.width.toDp() * ACTIVE_SCALE + blurHalo * 2, layout.size.height.toDp() * ACTIVE_SCALE + blurHalo * 2)
    }
    Box(
        modifier.semantics {
            this.text = AnnotatedString(text)
            selected = isActive
        },
        contentAlignment = Alignment.CenterStart,
    ) {
        Spacer(Modifier.wrapContentSize(Alignment.CenterStart, unbounded = true)
            .offset(x = -blurHalo)
            .size(size)
            .graphicsLayer {
                val radius = blur.dp.toPx()
                renderEffect = if (radius >= .5f) BlurEffect(radius, radius, TileMode.Decal) else null
            }
            .drawBehind {
                translate(blurHalo.toPx(), (this.size.height - layout.size.height) / 2) {
                    scale(scale, Offset(0f, layout.size.height / 2f)) {
                        drawText(layout, lerp(palette.secondary.copy(alpha = bright), palette.text.copy(alpha = .5f), focus))
                        if (focus > .01f) drawSung(layout, sung(), palette.text.copy(alpha = focus))
                    }
                }
            })
    }
}

/** Fills [sung] pixels of the line, the rows of a wrapped one after another. */
private fun DrawScope.drawSung(layout: TextLayoutResult, sung: Float, color: Color) {
    var left = sung
    for (row in 0 until layout.lineCount) {
        if (left <= 0f) return
        val start = layout.getLineLeft(row)
        val end = layout.getLineRight(row)
        val width = end - start
        val filled = min(left, width)
        val rightToLeft = layout.isRightToLeft(row)
        clipRect(if (rightToLeft) end - filled else start, layout.getLineTop(row),
            if (rightToLeft) end else start + filled, layout.getLineBottom(row)) {
            drawText(layout, color)
        }
        left -= width
    }
}

/** Playback position for every frame, so that the fill moves evenly; stops with the screen and on pause. */
@Composable
private fun rememberKaraokePosition(deck: Deck): State<Long> {
    val coarse = rememberPosition(deck)
    val position = remember(deck, deck.key) { mutableLongStateOf(deck.positionNow()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val running = deck.playing && !deck.buffering
    LaunchedEffect(position, coarse, running) {
        // Seeking while paused arrives only through the player's events.
        if (!running) snapshotFlow { coarse.value }.collect { position.longValue = deck.positionNow() }
    }
    LaunchedEffect(position, running, lifecycle) {
        if (running) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val clock = LyricsClock(deck.positionNow())
            var last = withFrameNanos { it }
            while (true) {
                val frame = withFrameNanos { it }
                clock.advance((frame - last) / 1e6, (deck as? Playback)?.speed ?: 1f, deck.positionNow())
                last = frame
                position.longValue = clock.now
            }
        }
    }
    return position
}
