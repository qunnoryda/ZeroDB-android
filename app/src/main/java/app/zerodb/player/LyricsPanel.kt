package app.zerodb.player

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.Type
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

internal sealed interface LyricsUiState {
    data object Loading : LyricsUiState
    data class Ready(val lyrics: TrackLyrics) : LyricsUiState
    data object Empty : LyricsUiState
    data object Error : LyricsUiState
}

/** Lyrics of the current track with the choices made for it; shared by the panel and its menu. */
@Stable
internal class LyricsState(
    private val context: Context,
    val track: Track,
    private val trackKey: String,
    private val choiceKey: String,
    editor: MutableState<Boolean>,
    follow: MutableState<Boolean>,
) {
    val key: Any get() = choiceKey to source
    var editorOpen by editor
    var following by follow
    var source by mutableStateOf(LyricsStore.source(context, choiceKey))
        private set
    var custom by mutableStateOf(LyricsStore.custom(context, choiceKey))
        private set
    var offsetMs by mutableLongStateOf(LyricsStore.readOffset(context, trackKey))
        private set
    var content by mutableStateOf<LyricsUiState>(LyricsUiState.Loading)
        private set
    var reloads by mutableIntStateOf(0)
        private set

    fun select(option: LyricsSource) {
        LyricsStore.select(context, choiceKey, option)
        reloads = 0
        content = LyricsUiState.Loading
        source = option
    }

    fun saveCustom(value: String?) {
        LyricsStore.saveCustom(context, choiceKey, value)
        reloads = 0
        custom = value.orEmpty()
        content = LyricsUiState.Loading
        source = if (value == null) LyricsSource.Auto else LyricsSource.Custom
    }

    fun shift(byMs: Long) {
        offsetMs = LyricsStore.writeOffset(context, trackKey, offsetMs + byMs)
    }

    fun reload() {
        reloads++
    }

    suspend fun load() {
        content = LyricsUiState.Loading
        val selected = source
        val refresh = reloads > 0
        if (selected == LyricsSource.Custom) {
            val pasted = lyricsFromText(custom, CUSTOM_LYRICS_SOURCE)
            content = if (pasted != null) LyricsUiState.Ready(pasted) else LyricsUiState.Empty
            return
        }
        val cacheKey = if (selected == LyricsSource.Auto) trackKey else "$trackKey-${selected.name}"
        val saved = withContext(Dispatchers.IO) { LyricsStore.readCache(context, cacheKey) }
        if (saved != null && !refresh) {
            content = LyricsUiState.Ready(saved.lyrics)
            if (saved.current) return
        }
        content = try {
            val found = fetchLyrics(selected, track)
            val best = keepBetterLyrics(saved?.lyrics, found)
            if (best != null) withContext(Dispatchers.IO) {
                LyricsStore.writeCache(context, cacheKey, best, current = found.complete || saved?.current == true)
            }
            if (best != null) LyricsUiState.Ready(best) else LyricsUiState.Empty
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // No answer is no reason to hide the text that is already here.
            if (saved != null) LyricsUiState.Ready(saved.lyrics) else LyricsUiState.Error
        }
    }
}

@Composable
internal fun rememberLyrics(track: Track): LyricsState {
    val context = LocalContext.current
    val trackKey = remember(track.title, track.artist, track.duration) {
        lyricsTrackKey(track.title, track.artist, track.duration)
    }
    val choiceKey = remember(track.uri) { audioKey(track.uri) }
    val editor = rememberSaveable(choiceKey) { mutableStateOf(false) }
    val follow = rememberSaveable(choiceKey) { mutableStateOf(true) }
    val state = remember(context, choiceKey, trackKey, editor, follow) {
        LyricsState(context, track, trackKey, choiceKey, editor, follow)
    }
    LaunchedEffect(state, state.source, state.custom, state.reloads) { state.load() }
    return state
}

@Composable
internal fun LyricsPanel(state: LyricsState, deck: Deck, modifier: Modifier = Modifier) {
    val uriHandler = LocalUriHandler.current
    val colors = MaterialTheme.colorScheme
    val openGenius: (() -> Unit)? = if (state.source == LyricsSource.Genius) ({
        uriHandler.openUri(geniusSearchPage(state.track))
    }) else null

    // The blurred cover behind the player shows through, so the plate reads as frosted glass without hard edges.
    val plate = colors.surface.copy(alpha = .5f)
    Box(modifier.drawWithCache {
        val edge = (LyricsEdge.toPx() / size.height).coerceAtMost(.5f)
        val brush = Brush.verticalGradient(0f to plate.copy(alpha = 0f), edge to plate, 1f - edge to plate, 1f to plate.copy(alpha = 0f))
        onDrawBehind { drawRect(brush) }
    }) {
        when (val current = state.content) {
            LyricsUiState.Loading -> {
                Column(
                    Modifier.align(Alignment.Center).padding(Dimens.spaceLg),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
                ) {
                    CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp)
                    Text(stringResource(R.string.lyrics_loading), style = Type.body, color = colors.onSurfaceVariant)
                }
            }
            LyricsUiState.Empty -> {
                LyricsMessage(
                    text = stringResource(R.string.lyrics_not_found),
                    onRetry = state::reload,
                    modifier = Modifier.align(Alignment.Center),
                    onOpenGenius = openGenius,
                    onEdit = { state.editorOpen = true },
                )
            }
            LyricsUiState.Error -> {
                LyricsMessage(
                    text = stringResource(R.string.lyrics_error),
                    onRetry = state::reload,
                    modifier = Modifier.align(Alignment.Center),
                    onOpenGenius = openGenius,
                    onEdit = { state.editorOpen = true },
                )
            }
            is LyricsUiState.Ready -> {
                val lyrics = current.lyrics
                key(state.key) {
                    when {
                        lyrics.hasSynced -> {
                            SyncedLyrics(lyrics.synced, deck, state.offsetMs, state.following, Modifier.fillMaxSize().softEdges())
                        }
                        lyrics.hasPlain -> {
                            Column(
                                Modifier.fillMaxSize().softEdges()
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = Dimens.spaceLg, vertical = LyricsEdge),
                            ) {
                                Text(
                                    lyrics.plain.orEmpty(),
                                    style = Type.body,
                                    color = colors.onSurface,
                                )
                            }
                        }
                        lyrics.instrumental -> {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(
                                    stringResource(R.string.lyrics_instrumental),
                                    style = Type.body,
                                    color = colors.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    if (state.editorOpen) {
        CustomLyricsEditor(state.custom, close = { state.editorOpen = false }, save = { value ->
            state.saveCustom(value)
            state.editorOpen = false
        })
    }
}

private val LyricsEdge = 32.dp

/** Text that reaches the top or the bottom goes out of focus and dissolves. */
@Composable
private fun Modifier.softEdges(): Modifier {
    val blurred = LocalBackdropSettings.current.enabled && Build.VERSION.SDK_INT >= 31
    val sharp = rememberGraphicsLayer()
    val above = rememberGraphicsLayer()
    val below = rememberGraphicsLayer()
    return graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
        val edge = LyricsEdge.toPx()
        // The blurred copy takes over where the sharp text is already fading.
        val strip = IntSize(size.width.roundToInt(), (edge * 1.5f).roundToInt())
        val full = (edge * 1.4f / size.height).coerceAtMost(.5f)
        val gone = if (blurred) full * .3f else 0f
        val mask = Brush.verticalGradient(gone to Color.Transparent, full to Color.Black,
            1f - full to Color.Black, 1f - gone to Color.Transparent)
        val stripMask = Brush.verticalGradient(0f to Color.Transparent, .4f to Color.Black, 1f to Color.Transparent,
            endY = strip.height.toFloat())
        val stripMaskBelow = Brush.verticalGradient(0f to Color.Transparent, .6f to Color.Black, 1f to Color.Transparent,
            endY = strip.height.toFloat())
        if (blurred) BlurEffect(5.dp.toPx(), 5.dp.toPx(), TileMode.Decal).let {
            above.renderEffect = it
            below.renderEffect = it
        }
        onDrawWithContent {
            if (!blurred) {
                drawContent()
                drawRect(mask, blendMode = BlendMode.DstIn)
                return@onDrawWithContent
            }
            sharp.record { this@onDrawWithContent.drawContent() }
            drawLayer(sharp)
            drawRect(mask, blendMode = BlendMode.DstIn)
            val bottom = size.height - strip.height
            above.record(strip) {
                drawLayer(sharp)
                drawRect(stripMask, blendMode = BlendMode.DstIn)
            }
            below.record(strip) {
                translate(top = -bottom) { drawLayer(sharp) }
                drawRect(stripMaskBelow, blendMode = BlendMode.DstIn)
            }
            drawLayer(above)
            translate(top = bottom) { drawLayer(below) }
        }
    }
}

/** Source, own text, following and timing; grows upwards out of the button drawn with [face]. */
@Composable
internal fun LyricsMenu(state: LyricsState, expanded: Boolean, face: Brush, close: () -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    MoreMenu(expanded, close, anchorFace = face, above = true) {
        LyricsSource.entries.filter { it != LyricsSource.Custom || state.custom.isNotEmpty() }.forEach { option ->
            ChoiceMenuItem(
                label = stringResource(option.label),
                checked = option == state.source,
                onClick = {
                    close()
                    state.select(option)
                },
            )
        }
        MenuDivider()
        ActionMenuItem(stringResource(R.string.lyrics_edit_custom), R.drawable.edit) {
            close()
            state.editorOpen = true
        }
        if (state.source != LyricsSource.Custom) {
            ActionMenuItem(stringResource(R.string.refresh), R.drawable.refresh_artwork) {
                close()
                state.reload()
            }
        }
        if ((state.content as? LyricsUiState.Ready)?.lyrics?.hasSynced == true) {
            MenuDivider()
            ChoiceMenuItem(stringResource(R.string.lyrics_follow), state.following) {
                state.following = !state.following
                close()
            }
            Text(stringResource(R.string.lyrics_timing, formatOffsetSeconds(state.offsetMs, locale)),
                style = Type.cap,
                modifier = Modifier.padding(horizontal = Dimens.spaceMd, vertical = Dimens.spaceXs))
            ActionMenuItem(stringResource(R.string.lyrics_timing_earlier), R.drawable.arrow_up) {
                state.shift(LYRICS_OFFSET_STEP_MS)
            }
            ActionMenuItem(stringResource(R.string.lyrics_timing_later), R.drawable.arrow_down) {
                state.shift(-LYRICS_OFFSET_STEP_MS)
            }
            if (state.offsetMs != 0L) ActionMenuItem(stringResource(R.string.reset), R.drawable.refresh_artwork) {
                state.shift(-state.offsetMs)
            }
        }
    }
}

@Composable
private fun CustomLyricsEditor(existing: String, close: () -> Unit, save: (String?) -> Unit) {
    var draft by rememberSaveable(existing) { mutableStateOf(existing) }
    GlassDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.lyrics_edit_custom)) },
        text = {
            Column {
                AppTextField(draft, { draft = it.take(CUSTOM_LYRICS_LIMIT) }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.lyrics_custom_input)) }, minLines = 4, maxLines = 8)
                if (existing.isNotEmpty()) QuietButton(onClick = { save(null) }) {
                    Text(stringResource(R.string.lyrics_clear_custom))
                }
            }
        },
        confirmButton = { confirm ->
            DialogAction(stringResource(R.string.save), enabled = draft.isNotBlank()) {
                confirm { save(draft.trim()) }
            }
        },
    )
}

@Composable
private fun LyricsMessage(
    text: String,
    onRetry: () -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenGenius: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(Dimens.spaceLg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
    ) {
        Text(text, style = Type.body, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
        QuietButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
        QuietButton(onClick = onEdit) { Text(stringResource(R.string.lyrics_edit_custom)) }
        if (onOpenGenius != null) QuietButton(onClick = onOpenGenius) {
            Text(stringResource(R.string.lyrics_open_genius))
        }
    }
}

internal fun formatOffsetSeconds(offsetMs: Long, locale: Locale): String {
    val seconds = offsetMs / 1000.0
    val sign = if (offsetMs > 0) "+" else ""
    return "$sign${String.format(locale, "%.1f", seconds)} s".let { formatted ->
        if (locale.language == "ru") formatted.replace(" s", " с") else formatted
    }
}
