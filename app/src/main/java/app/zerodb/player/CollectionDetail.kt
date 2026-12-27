package app.zerodb.player

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.CoverShadow
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.ItemEntrance
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type
import app.zerodb.player.ui.theme.entering

internal enum class DetailHeaderMode { Standard, Inset, EdgeToEdge }

internal val LocalDetailHeader = staticCompositionLocalOf<(DetailHeaderMode) -> Unit> { {} }

@Composable
internal fun UseDetailHeader(mode: DetailHeaderMode = DetailHeaderMode.Inset) {
    val showDetailHeader = LocalDetailHeader.current
    DisposableEffect(showDetailHeader, mode) {
        showDetailHeader(mode)
        onDispose { showDetailHeader(DetailHeaderMode.Standard) }
    }
}

@Composable
internal fun CollectionDetail(
    title: String,
    subtitle: String,
    coverUri: String?,
    coverStyle: CoverStyle,
    playback: Playback?,
    tracks: List<Track>,
    close: () -> Unit,
    coverUris: List<String> = listOfNotNull(coverUri),
    listState: LazyListState = rememberLazyListState(),
    headerActions: (@Composable RowScope.() -> Unit)? = null,
    playlistMenu: (@Composable () -> Unit)? = null,
    /** Stands in place of the cover. */
    sign: (@Composable (Modifier) -> Unit)? = null,
    playLabel: Int = R.string.play_collection,
    /** Height of a bar the page shows over the dock: the button back to the top stands above it. */
    bottomBar: Dp = 0.dp,
    content: LazyListScope.() -> Unit,
) {
    UseDetailHeader(DetailHeaderMode.EdgeToEdge)
    val palette = LocalPalette.current
    val canPlay = playback != null && tracks.isNotEmpty()
    val bottomInset = maxOf(WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding(), LocalDockInset.current)
    // A short list never gets far enough for the button.
    val room = if (tracks.size > 8) BackToTopRoom else Dimens.spaceMd
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val inset = if (maxWidth >= 580.dp) Dimens.spaceLg else Dimens.screenInset
        val scene = rememberGraphicsLayer()
        val page = rememberGraphicsLayer()
        val blur = LocalBackdropSettings.current.enabled
        val topInset = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding()
        Box(Modifier.matchParentSize().recordScene(scene, blur)) {
            Box(Modifier.matchParentSize().recordScene(page, blur)) {
                PlaybackBackdrop(coverUri, palette.canvas, fadeInitial = false)
                Box(Modifier.matchParentSize().background(palette.canvas.copy(alpha = .64f)))
            }
            ItemEntrance {
                LazyColumn(Modifier.fillMaxSize(), state = listState,
                    contentPadding = PaddingValues(top = topInset + Dimens.touchTarget + Dimens.spaceXs * 2 + HeaderGap,
                        bottom = room + bottomInset)) {
                    item("detail-header") {
                        DetailHeader(title, subtitle, coverUri, coverStyle, coverUris, canPlay, headerActions, sign, playLabel) { shuffled ->
                            playback?.startCollection(tracks, shuffled)
                        }
                    }
                    content()
                }
            }
        }
        BackToTopButton(listState, scene, bottomInset + bottomBar)
        HeaderGlass(scene, page, Color.Transparent) {
            Row(
                Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                    .padding(horizontal = inset, vertical = Dimens.spaceXs),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(close = close)
                HeaderPlate {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CollectionQueueButton(canPlay && LocalPlayback.current != null, playback != null && !playback.shuffle && playback.current != null,
                            enqueue = { next -> playback?.enqueue(tracks, next) == true })
                        playlistMenu?.invoke()
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailHeader(
    title: String,
    subtitle: String,
    coverUri: String?,
    coverStyle: CoverStyle,
    coverUris: List<String>,
    canPlay: Boolean,
    headerActions: (@Composable RowScope.() -> Unit)?,
    sign: (@Composable (Modifier) -> Unit)?,
    playLabel: Int,
    play: (Boolean) -> Unit,
) {
    val palette = LocalPalette.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 580.dp
        val coverSize = if (wide) 200.dp else (maxWidth * .64f).coerceIn(120.dp, 248.dp)
        val inset = if (wide) Dimens.spaceLg else Dimens.screenInset
        val artwork: @Composable () -> Unit = {
            if (sign != null) sign(Modifier.entering(large = true, item = true).size(coverSize * 1.17f, coverSize))
            else Cover(coverUri, Modifier.entering(large = true, item = true).size(coverSize)
                .shadow(12.dp, coverStyle.shape, clip = false, ambientColor = CoverShadow, spotColor = CoverShadow),
                coverStyle, coverUris)
        }
        val info: @Composable () -> Unit = {
            Text(title, Modifier.entering(heading = true, item = true),
                style = Type.h1, color = palette.text)
            if (subtitle.isNotBlank()) {
                Spacer(Modifier.height(Dimens.spaceSm))
                Text(subtitle, style = Type.cap, color = palette.secondary)
            }
            Spacer(Modifier.height(Dimens.spaceSm))
            Column(Modifier.entering(index = 1, panel = true, item = true)) {
                CollectionButtons(canPlay, playLabel, play, headerActions)
            }
        }
        val padding = Modifier.fillMaxWidth().padding(
            start = inset, end = inset,
            bottom = Dimens.spaceMd,
        )
        if (wide) {
            Row(padding, horizontalArrangement = Arrangement.spacedBy(Dimens.spaceLg),
                verticalAlignment = Alignment.CenterVertically) {
                artwork()
                Column(Modifier.weight(1f)) { info() }
            }
        } else {
            Column(padding) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { artwork() }
                Spacer(Modifier.height(Dimens.spaceLg))
                info()
            }
        }
    }
}

@Composable
private fun CollectionButtons(
    enabled: Boolean,
    playLabel: Int,
    play: (Boolean) -> Unit,
    headerActions: (@Composable RowScope.() -> Unit)?,
) {
    val insets = PaddingValues(horizontal = if (headerActions == null) Dimens.spaceMd else Dimens.spaceSm)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
        itemVerticalAlignment = Alignment.CenterVertically,
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        PrimaryButton(onClick = { play(false) }, enabled = enabled, contentPadding = insets) {
            Icon(painterResource(R.drawable.play), null, Modifier.size(Dimens.icon))
            Spacer(Modifier.width(Dimens.spaceXs))
            Text(stringResource(playLabel))
        }
        SecondaryButton(onClick = { play(true) }, enabled = enabled, contentPadding = insets) {
            Icon(painterResource(R.drawable.shuffle), null, Modifier.size(Dimens.icon))
            Spacer(Modifier.width(Dimens.spaceXs))
            Text(stringResource(R.string.shuffle))
        }
        headerActions?.invoke(this)
    }
}

@Composable
private fun CollectionQueueButton(
    enabled: Boolean,
    canQueueNext: Boolean,
    enqueue: (Boolean) -> Boolean,
) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }

    fun submit(next: Boolean) {
        expanded = false
        val result = when {
            !enqueue(next) -> R.string.queue_add_failed
            next -> R.string.queue_added_next
            else -> R.string.queue_added_end
        }
        Toast.makeText(context, result, Toast.LENGTH_SHORT).show()
    }

    Box {
        AppIconButton(onClick = { expanded = true }, enabled = enabled) {
            Icon(painterResource(R.drawable.queue), stringResource(R.string.queue_add_collection),
                Modifier.size(Dimens.icon))
        }
        MoreMenu(expanded && enabled, onDismissRequest = { expanded = false }) {
            if (canQueueNext) {
                ActionMenuItem(stringResource(R.string.queue_play_next), R.drawable.next) { submit(next = true) }
            }
            ActionMenuItem(stringResource(R.string.queue_add_end), R.drawable.queue) { submit(next = false) }
        }
    }
}
