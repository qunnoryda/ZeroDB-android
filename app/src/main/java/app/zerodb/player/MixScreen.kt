package app.zerodb.player

import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Type
import app.zerodb.player.ui.theme.pressMotion
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private const val BARS = 4

/** Heights of the bars, the same as on the desktop. A pressed sign takes the height of the bar next to each. */
private val shapes = listOf(
    listOf(.72f, 1f, .58f, .86f),
    listOf(1f, .64f, .88f, .54f),
    listOf(.56f, .8f, 1f, .68f),
    listOf(.86f, .56f, .74f, 1f),
    listOf(.64f, 1f, .82f, .6f),
    listOf(.9f, .7f, .54f, 1f),
)

/** Which cover a bar shows: the [part] of [parts] bars this cover is spread over. */
internal data class MixBar(val cover: Int, val part: Int, val parts: Int)

/** One cover takes all four bars, two take a pair each, of three the first takes a pair. Empty without covers. */
internal fun mixBars(covers: Int): List<MixBar> = when (covers) {
    0 -> emptyList()
    1 -> listOf(4)
    2 -> listOf(2, 2)
    3 -> listOf(2, 1, 1)
    else -> listOf(1, 1, 1, 1)
}.flatMapIndexed { cover, parts -> List(parts) { MixBar(cover, it, parts) } }

/** The sign of a mix: four bars of a level meter that open on its covers. */
@Composable
internal fun MixSign(mix: Mix, modifier: Modifier = Modifier, pressed: Boolean = false) {
    val palette = LocalPalette.current
    val covers = rememberCovers(mix.covers, BARS)
    val images = remember(covers) { covers?.map(Bitmap::asImageBitmap) }
    val shape = shapes[Math.floorMod(mix.id.hashCode(), shapes.size)]
    val swing by animateFloatAsState(if (pressed) 1f else 0f,
        if (LocalReduceMotion.current) snap() else spring(.7f, 520f), label = "Mix bars")
    Canvas(modifier) {
        val gap = size.width * .035f
        val barWidth = (size.width - gap * (BARS - 1)) / BARS
        val radius = CornerRadius(minOf(barWidth / 2, Dimens.radiusLarge.toPx()))
        val bars = mixBars(images?.size ?: 0)
        for (place in 0 until BARS) {
            val rest = shape[place]
            val level = (rest + (shape[(place + 1) % BARS] - rest) * swing).coerceIn(0f, 1f)
            val left = place * (barWidth + gap)
            val top = size.height * (1 - level)
            val window = Path().apply {
                addRoundRect(RoundRect(Rect(left, top, left + barWidth, size.height), radius))
            }
            val bar = bars.getOrNull(place)
            if (bar == null) {
                // Without covers the bars are the sign by themselves, and while the covers are on their way a quiet place.
                drawPath(window, if (images == null) palette.glassPressed else palette.accent.copy(alpha = .25f + .5f * rest))
                continue
            }
            val image = images!![bar.cover]
            val width = barWidth * bar.parts + gap * (bar.parts - 1)
            // The picture stands still behind the whole sign, only the window moves.
            val scale = maxOf(width / image.width, size.height / image.height)
            val source = IntSize((width / scale).roundToInt().coerceIn(1, image.width),
                (size.height / scale).roundToInt().coerceIn(1, image.height))
            clipPath(window) {
                drawImage(image, IntOffset((image.width - source.width) / 2, (image.height - source.height) / 2), source,
                    IntOffset((left - bar.part * (barWidth + gap)).roundToInt(), 0),
                    IntSize(width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Medium)
            }
        }
    }
}

@Composable
internal fun MixKind.title(): String = when (this) {
    MixKind.Daily -> stringResource(R.string.mix_daily)
    is MixKind.PartOfDay -> stringResource(when (part) {
        DayPart.Morning -> R.string.mix_morning
        DayPart.Day -> R.string.mix_day
        DayPart.Evening -> R.string.mix_evening
        DayPart.Night -> R.string.mix_night
    })
    is MixKind.Artist -> stringResource(R.string.mix_artist, name)
    is MixKind.Song -> stringResource(R.string.mix_song, title)
    MixKind.Discover -> stringResource(R.string.mix_discover)
    is MixKind.Genre -> name.replaceFirstChar { it.titlecase() }
    MixKind.Rewind -> stringResource(R.string.mix_rewind)
}

/** What the mix is made of. */
@Composable
internal fun MixKind.basis(): String = when (this) {
    MixKind.Daily -> stringResource(R.string.mix_daily_basis)
    is MixKind.PartOfDay -> stringResource(when (part) {
        DayPart.Morning -> R.string.mix_morning_basis
        DayPart.Day -> R.string.mix_day_basis
        DayPart.Evening -> R.string.mix_evening_basis
        DayPart.Night -> R.string.mix_night_basis
    })
    is MixKind.Artist -> stringResource(R.string.mix_artist_basis, name)
    is MixKind.Song -> stringResource(R.string.mix_song_basis, artist)
    MixKind.Discover -> stringResource(R.string.mix_discover_basis)
    is MixKind.Genre -> stringResource(R.string.mix_genre_basis)
    MixKind.Rewind -> stringResource(R.string.mix_rewind_basis)
}

/** Cards of the section, scrolled sideways. */
@Composable
internal fun MixStrip(mixes: List<Mix>, open: (Mix) -> Unit) {
    LazyRow(contentPadding = PaddingValues(horizontal = Dimens.screenInset),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
        items(mixes, key = { it.id }) { mix -> MixCard(mix) { open(mix) } }
    }
}

@Composable
private fun MixCard(mix: Mix, open: () -> Unit) {
    val palette = LocalPalette.current
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val textHeight = with(LocalDensity.current) { Type.body.lineHeight.toDp() * 2 + Type.cap.lineHeight.toDp() * 2 }
    Column(Modifier.width(176.dp).clip(PanelShape).pressMotion(pressed, palette.glassCard, palette.glassPressed)
        .clickable(interactions, indication = null, role = Role.Button, onClick = tap(open)).padding(Dimens.spaceSm)) {
        MixSign(mix, Modifier.fillMaxWidth().height(116.dp), pressed)
        Spacer(Modifier.height(Dimens.spaceSm))
        Column(Modifier.heightIn(min = textHeight)) {
            Text(mix.kind.title(), style = Type.body, fontWeight = FontWeight.SemiBold, color = palette.text,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(mix.artists.joinToString(", ").ifEmpty { mix.kind.basis() }, style = Type.cap, color = palette.secondary,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun MixPage(mix: Mix, playback: Playback?, close: () -> Unit) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val sync = LocalCollection.current
    val title = mix.kind.title()
    val day = LocalDate.ofEpochDay(mix.id.substringAfterLast('@').toLong())
    val name = stringResource(R.string.mix_playlist_name, title, day.format(DateTimeFormatter.ofPattern("d MMM yyyy", locale)))
    val savedText = stringResource(R.string.mix_saved_notice, name)
    val failedText = stringResource(R.string.edit_error)
    var saving by remember(mix.id) { mutableStateOf(false) }
    var saved by rememberSaveable(mix.id) { mutableStateOf(false) }
    CollectionDetail(title, mix.kind.basis() + "\n" + playlistSummary(mix.tracks.size, mix.tracks),
        mix.covers.firstOrNull(), CoverStyle.Playlist, playback, mix.tracks, close,
        sign = { MixSign(mix, it) }, playLabel = R.string.mix_play,
        headerActions = {
            SecondaryButton(enabled = !saving && !saved, onClick = {
                saving = true
                sync.edit(done = { done ->
                    saving = false
                    saved = done
                    Toast.makeText(context, if (done) savedText else failedText, Toast.LENGTH_SHORT).show()
                }) {
                    val playlist = playlist(name)
                    mix.tracks.forEach { add(playlist, recording(it).uid) }
                }
            }, contentPadding = PaddingValues(horizontal = Dimens.spaceSm)) {
                Icon(painterResource(if (saved) R.drawable.check else R.drawable.playlist_add), null, Modifier.size(Dimens.icon))
                Spacer(Modifier.width(Dimens.spaceXs))
                Text(stringResource(if (saved) R.string.mix_saved else R.string.mix_save))
            }
        }) {
        if (playback != null) libraryRows(mix.tracks, playback)
    }
}
