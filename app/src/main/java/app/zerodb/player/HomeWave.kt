package app.zerodb.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Type
import app.zerodb.player.ui.theme.buttonPress
import app.zerodb.player.ui.theme.entering
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal enum class DayPart(val greeting: Int) {
    Morning(R.string.home_good_morning),
    Day(R.string.home_good_day),
    Evening(R.string.home_good_evening),
    Night(R.string.home_good_night),
}

internal fun dayPart(hour: Int) = when (hour) {
    in 5..11 -> DayPart.Morning
    in 12..17 -> DayPart.Day
    in 18..22 -> DayPart.Evening
    else -> DayPart.Night
}

/** Part of the day on the clock of the phone. Checked every hour and each time the screen comes back. */
@Composable
internal fun currentDayPart(): DayPart {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState(dayPart(LocalTime.now().hour), lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val now = ZonedDateTime.now()
                value = dayPart(now.hour)
                delay(Duration.between(now, now.truncatedTo(ChronoUnit.HOURS).plusHours(1)).toMillis() + 1)
            }
        }
    }.value
}

@Composable
internal fun HomeGreeting(name: String?) {
    val palette = LocalPalette.current
    val greeting = stringResource(currentDayPart().greeting)
    Column(Modifier.entering(heading = true).fillMaxWidth()
        .padding(horizontal = Dimens.screenInset, vertical = Dimens.spaceXs)
        .semantics(mergeDescendants = true) { heading() }) {
        if (name.isNullOrBlank()) Text(greeting, style = Type.h1, color = palette.text)
        else {
            Text("$greeting,", style = Type.tagline, color = palette.secondary)
            Text(name, style = Type.h1, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private const val WaveCrests = 5
private const val WaveAmplitude = .05f
private const val WavePlayingAmplitude = .075f
private val WaveRings = listOf(.5f, .66f, .83f, 1f)

private class WaveSeat(val ring: Int, val degrees: Float, val size: Dp)

// Uneven on purpose: the covers ride different lines instead of standing in a circle.
private val WaveSeats = listOf(
    WaveSeat(3, -142f, 64.dp),
    WaveSeat(3, -28f, 56.dp),
    WaveSeat(3, 158f, 52.dp),
    WaveSeat(3, 34f, 64.dp),
    WaveSeat(2, -84f, 48.dp),
    WaveSeat(2, 98f, 52.dp),
)

private const val FullTurn = (2 * PI).toFloat()

/** Seconds the crests take to pass one place and the covers to go all the way round: at rest and while the stream plays. */
private const val RestSwell = 14f
private const val PlayingSwell = 5f
private const val RestOrbit = 150f
private const val PlayingOrbit = 70f
/** 60 frames a second are enough for this slow motion and spare the battery on faster screens. */
private const val WaveFrameNanos = 15_000_000L

/** Where the wave is now. Read only while drawing, so that a frame composes nothing. */
private class WaveMotion {
    var swell by mutableFloatStateOf(0f)
    var orbit by mutableFloatStateOf(0f)
    /** From 0 at rest to 1 while the stream plays. */
    var strength by mutableFloatStateOf(0f)

    fun advance(seconds: Float, playing: Boolean) {
        // Speed and height change gradually, without a jerk at play and pause.
        strength += ((if (playing) 1f else 0f) - strength) * (seconds * 1.6f).coerceAtMost(1f)
        fun speed(rest: Float, active: Float) = FullTurn / rest + (FullTurn / active - FullTurn / rest) * strength
        swell = (swell + seconds * speed(RestSwell, PlayingSwell)) % FullTurn
        orbit = (orbit + seconds * speed(RestOrbit, PlayingOrbit)) % FullTurn
    }
}

@Composable
private fun rememberWaveMotion(playing: Boolean, visible: Boolean): WaveMotion {
    val motion = remember { WaveMotion() }
    val active by rememberUpdatedState(playing)
    val reduced = LocalReduceMotion.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (visible && !reduced) LaunchedEffect(motion, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var last = withFrameNanos { it }
            while (true) withFrameNanos { now ->
                if (now - last < WaveFrameNanos) return@withFrameNanos
                motion.advance(((now - last) / 1e9f).coerceAtMost(.1f), active)
                last = now
            }
        }
    }
    return motion
}

/** Point of a wavy line, in parts of the half width and half height of the outer ring. */
private fun WaveMotion.point(ring: Int, angle: Float): Offset {
    val amplitude = WaveAmplitude + (WavePlayingAmplitude - WaveAmplitude) * strength
    // Neighbouring lines run towards each other, or the whole figure would simply turn.
    val run = if (ring % 2 == 0) swell else -swell
    val radius = WaveRings[ring] * (1 + amplitude * sin(WaveCrests * angle + ring * .8f + run))
    return Offset(radius * cos(angle), radius * sin(angle))
}

/**
 * Place for "My wave". The central button starts the stream or pauses it, and the tune button
 * opens the choices of the stream.
 */
@Composable
internal fun HomeWave(wave: Wave, playback: Playback?, artists: List<HomeArtist>, covered: Boolean,
                      openArtist: (HomeArtist) -> Unit) {
    val palette = LocalPalette.current
    var tuning by rememberSaveable { mutableStateOf(false) }
    val playing = wave.active && playback?.playing == true
    var onScreen by remember { mutableStateOf(true) }
    val motion = rememberWaveMotion(playing, onScreen && !covered)
    val settings = wave.settings
    val chosen = listOfNotNull(settings.activity?.label, settings.familiarity?.label, settings.mood?.label)
    val failure = wave.failure
    Column(Modifier.entering(1).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        BoxWithConstraints(Modifier.widthIn(max = 440.dp).fillMaxWidth().height(304.dp)
            .onGloballyPositioned { onScreen = !it.boundsInWindow().isEmpty },
            contentAlignment = Alignment.Center) {
            val radiusX = maxWidth / 2 - 48.dp
            val radiusY = 112.dp
            val lines = remember { List(WaveRings.size) { Path() } }
            Canvas(Modifier.fillMaxSize()) {
                lines.forEachIndexed { ring, line ->
                    line.rewind()
                    for (step in 0 until 120) {
                        val point = motion.point(ring, step * FullTurn / 120)
                        val x = center.x + point.x * radiusX.toPx()
                        val y = center.y + point.y * radiusY.toPx()
                        if (step == 0) line.moveTo(x, y) else line.lineTo(x, y)
                    }
                    line.close()
                    drawPath(line, palette.accent.copy(alpha = .5f - ring * .12f), style = Stroke(1.5.dp.toPx()))
                }
            }
            artists.zip(WaveSeats).forEach { (artist, seat) ->
                val interactions = remember { MutableInteractionSource() }
                Box(Modifier
                    .graphicsLayer {
                        val point = motion.point(seat.ring, seat.degrees * FullTurn / 360 + motion.orbit)
                        translationX = radiusX.toPx() * point.x
                        translationY = radiusY.toPx() * point.y
                    }
                    .buttonPress(interactions).size(seat.size).clip(CircleShape)
                    .clickable(interactions, indication = null, role = Role.Button, onClick = tap { openArtist(artist) })
                    .semantics { contentDescription = artist.name }) {
                    // Zoomed: video thumbnails have black bars, and they stand out in a small circle.
                    Cover(artist.tracks.firstOrNull()?.uri, Modifier.fillMaxSize().scale(1.35f), CoverStyle.Artist)
                }
            }
            val interactions = remember { MutableInteractionSource() }
            val label = stringResource(if (playing) R.string.pause else R.string.home_wave_play)
            val onCentre = tap {
                when {
                    !wave.active -> wave.start()
                    else -> playback?.toggle()
                }
            }
            Box(Modifier.buttonPress(interactions).size(84.dp).clip(CircleShape).background(palette.accent)
                .clickable(interactions, indication = null, role = Role.Button,
                    enabled = playback != null && !wave.loading, onClick = onCentre)
                .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                if (wave.loading) CircularProgressIndicator(Modifier.size(36.dp), color = palette.onAccent,
                    strokeWidth = 3.dp)
                else Icon(painterResource(if (playing) R.drawable.pause else R.drawable.play), null,
                    Modifier.size(36.dp), tint = palette.onAccent)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.screenInset, vertical = Dimens.spaceXs),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.home_wave), Modifier.semantics { heading() }, style = Type.h2,
                    color = palette.text)
                val caption = when {
                    failure != null -> stringResource(failure)
                    chosen.isNotEmpty() -> chosen.map { stringResource(it) }.joinToString(" · ")
                    else -> stringResource(R.string.home_wave_hint)
                }
                Text(caption, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = Type.cap,
                    color = if (failure != null) palette.error else palette.secondary)
            }
            HeaderButton(R.drawable.settings, R.string.home_wave_tune) { tuning = true }
        }
    }
    if (tuning) WaveSheet(wave, canStart = playback != null, dismiss = { tuning = false })
}
