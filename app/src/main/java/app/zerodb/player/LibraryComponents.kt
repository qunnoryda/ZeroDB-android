package app.zerodb.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.ItemEntrance
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type
import app.zerodb.player.ui.theme.entering
import app.zerodb.player.ui.theme.pressMotion

@Composable
internal fun TrackRow(
    track: Track?,
    active: Boolean = false,
    status: String? = null,
    record: SyncRow? = null,
    link: SyncRow? = null,
    allowActions: Boolean = true,
    entranceIndex: Int? = null,
    moveUp: (() -> Unit)? = null,
    moveDown: (() -> Unit)? = null,
    hasDragHandle: Boolean = false,
    statusError: Boolean = false,
    downloaded: Boolean = false,
    hold: (() -> Unit)? = null,
    /** Takes the place of the menu button. The actions still open by holding the row. */
    trailing: (@Composable () -> Unit)? = null,
    play: (() -> Unit)? = null,
) {
    val palette = LocalPalette.current
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val menu = remember(track?.uri, record?.uid, link?.uid) { mutableStateOf(false) }
    val sync = LocalCollection.current
    val coverUri = (track ?: record?.onlineTrack())?.uri
    val canQueue = track != null && LocalPlayback.current != null
    val editable = allowActions && (
        (sync.owner != null && (track != null || record != null || link != null)) ||
            (coverUri != null && sync.snapshot.onlineMetadata) || canQueue
        )
    val openMenu = if (editable) ({ menu.value = true }) else null
    val click = play ?: openMenu
    val shape = RoundedCornerShape(Dimens.radiusMedium)
    val background = if (active) palette.glassSelected else Color.Transparent
    val entrance = if (entranceIndex == null) Modifier else Modifier.entering(entranceIndex, item = true)
    val actionLabel = if (editable || hold != null) stringResource(R.string.track_actions) else null
    val interactionModifier = if (click == null) Modifier else Modifier.combinedClickable(
        interactionSource = interactions, indication = null, role = Role.Button, onClick = tap(click),
        onLongClick = hold ?: if (play != null) openMenu else null, onLongClickLabel = actionLabel,
    )
    val title = track?.title ?: record?.text("title")?.takeIf(String::isNotBlank)
        ?: stringResource(R.string.unknown_track)
    val artist = track?.artist ?: record?.text("artist").orEmpty()
    val duration = (track?.duration ?: record?.number("duration_ms") ?: 0L).takeIf { it > 0 }
    val ratingUid = record?.uid ?: track?.let(sync.snapshot::localRecord)?.uid ?: link?.text("recording")
    val rating = sync.snapshot.ratingOf(ratingUid)

    val startInset = if (hasDragHandle) 0.dp else Dimens.spaceXs
    Row(entrance.fillMaxWidth().padding(horizontal = startInset).clip(shape)
        .pressMotion(pressed, if (hasDragHandle) Color.Transparent else background, palette.glassPressed)
        .then(interactionModifier).heightIn(min = Dimens.trackRow)
        .padding(start = startInset, end = if (editable && trailing == null) 0.dp else Dimens.spaceXs),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(Dimens.trackCover)) {
            Cover(coverUri, Modifier.fillMaxSize())
            if (active) {
                Box(Modifier.align(Alignment.BottomEnd).size(18.dp).background(palette.canvas, CircleShape),
                    contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.equalizer), null, Modifier.size(12.dp), tint = palette.accent)
                }
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = Dimens.spaceSm, vertical = 4.dp)) {
            Text(title, style = if (active) MaterialTheme.typography.titleMedium else Type.body,
                maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (active) palette.accent else palette.text)
            if (artist.isNotBlank()) Text(artist, style = Type.cap, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = palette.secondary)
        }
        Column(Modifier.widthIn(max = 102.dp).padding(vertical = 4.dp), horizontalAlignment = Alignment.End) {
            if (rating > 0) Text("★".repeat(rating), style = Type.fine, color = palette.accent, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (downloaded) DownloadedIcon()
                if (duration != null) Text(clockText(duration), style = Type.duration, color = palette.secondary, maxLines = 1)
            }
            if (status != null) Text(status, style = Type.fine, textAlign = TextAlign.End,
                color = if (statusError) MaterialTheme.colorScheme.error else palette.secondary,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        trailing?.invoke()
        if (editable) TrackActions(track = track, record = record, link = link, showLikedHeart = false,
            rowMenu = menu, moveUp = moveUp, moveDown = moveDown, allowQueue = canQueue,
            menuButton = trailing == null)
    }
}

internal val TilePadding = 4.dp

@Composable
internal fun LibraryGrid(state: LazyGridState = rememberLazyGridState(), animateItems: Boolean = true,
                         content: LazyGridScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        ItemEntrance(enabled = animateItems) { LazyVerticalGrid(
            columns = GridCells.Fixed((maxWidth / 176.dp).toInt().coerceAtLeast(2)),
            state = state,
            contentPadding = PaddingValues(start = Dimens.screenInset - TilePadding, end = Dimens.screenInset - TilePadding,
                top = Dimens.spaceXs + LocalHeaderInset.current, bottom = Dimens.spaceXs + LocalDockInset.current),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
            content = content,
        ) }
    }
}

@Composable
internal fun LibraryTile(uri: String?, title: String, caption: String, modifier: Modifier = Modifier,
                         artist: Boolean = false, entranceIndex: Int = 0,
                         coverStyle: CoverStyle = if (artist) CoverStyle.Artist else CoverStyle.Album,
                         coverUris: List<String> = listOfNotNull(uri), reserveTextSpace: Boolean = false,
                         open: () -> Unit) {
    val palette = LocalPalette.current
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val textBlock = if (reserveTextSpace) {
        val captionLines = if ('\n' in caption) 2 else 1
        val height = with(LocalDensity.current) {
            Type.body.lineHeight.toDp() * 2 + Type.cap.lineHeight.toDp() * captionLines
        }
        Modifier.heightIn(min = height)
    } else Modifier
    Column(modifier.entering(entranceIndex, item = true).fillMaxWidth().clip(RoundedCornerShape(Dimens.radiusLarge))
        .pressMotion(pressed, Color.Transparent, palette.glassPressed)
        .clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = tap(open))
        .padding(TilePadding)) {
        Cover(uri, Modifier.fillMaxWidth().aspectRatio(1f), coverStyle, coverUris)
        Spacer(Modifier.height(Dimens.spaceXs))
        Column(textBlock) {
            Text(title, style = Type.body, fontWeight = FontWeight.SemiBold, maxLines = 2,
                overflow = TextOverflow.Ellipsis, color = palette.text)
            if (caption.isNotBlank()) Text(caption, style = Type.cap, maxLines = 2,
                overflow = TextOverflow.Ellipsis, color = palette.secondary)
        }
    }
}
