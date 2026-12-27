package app.zerodb.player

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import app.zerodb.player.ui.theme.CoverShadow
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Motion
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Type
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.launch

@Composable
internal fun NowPlaying(
    deck: Deck,
    expansion: State<Float>,
    close: () -> Unit,
    onMiniWindow: (() -> Unit)?,
    openDevices: () -> Unit,
    openArtist: (String) -> Unit,
) {
    // The queue, the sound and the errors are known only for the player of this phone.
    val playback = deck as? Playback
    val remote = deck as? RemoteDeck
    val p = playback?.player
    val reduced by rememberUpdatedState(LocalReduceMotion.current)
    val track = deck.track
    val colors = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    val playerTitle = stringResource(R.string.now_playing)
    val metadataHeight = with(LocalDensity.current) {
        Type.h2.lineHeight.toDp() * 2 + Type.body.lineHeight.toDp() + Dimens.spaceXs
    }
    var queueOpen by rememberSaveable { mutableStateOf(false) }
    var lyricsOpen by rememberSaveable { mutableStateOf(false) }
    var lyricsMenu by remember { mutableStateOf(false) }
    val lyrics = if (lyricsOpen) rememberLyrics(track) else null
    BackHandler(enabled = lyricsOpen) { lyricsOpen = false }
    var audioOpen by rememberSaveable { mutableStateOf(false) }
    val app = LocalContext.current.applicationContext as ZeroApplication
    val audio = app.audio
    val wave = app.wave
    val audioActive = abs(audio.speed - 1.0f) >= 0.01f || audio.sleepTimer !is SleepTimerState.Off || audio.eqEnabled
    var direction by remember(deck) { mutableIntStateOf(-1) }
    var previousRequested by remember(deck) { mutableStateOf(false) }
    val dismiss by rememberUpdatedState(close)
    val haptics = LocalHapticFeedback.current
    var pull by remember { mutableFloatStateOf(0f) }
    var pulling by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    val pullOffset by animateFloatAsState(
        pull,
        if (reduced || pulling || closing) snap() else spring(dampingRatio = .78f, stiffness = 420f),
        label = "Player pull",
    )
    val pullThreshold = with(LocalDensity.current) { 82.dp.toPx() }
    val pullState = rememberDraggableState { delta -> pull = (pull + delta).coerceAtLeast(0f) }
    val coverScale by animateFloatAsState(
        if (reduced || lyricsOpen || deck.playing) 1f else .93f,
        if (reduced) snap() else spring(dampingRatio = .76f, stiffness = 260f),
        label = "Artwork playback scale",
    )

    // Another device tells only the new track, not the way it got there.
    if (remote != null) LaunchedEffect(remote.key) { direction = -1 }
    DisposableEffect(p) {
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val backwards = previousRequested && reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                direction = if (backwards) 1 else -1
                previousRequested = false
            }

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (oldPosition.mediaItemIndex == newPosition.mediaItemIndex) previousRequested = false
            }
        }
        p?.addListener(listener)
        onDispose { p?.removeListener(listener) }
    }

    val next = {
        previousRequested = false
        deck.next()
    }
    val switchBySwipe by rememberUpdatedState<(Int) -> Unit> { swipe ->
        if (swipe < 0 && deck.hasNext) {
            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
            next()
        } else if (swipe > 0 && deck.hasPrevious) {
            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
            previousRequested = true
            if (p != null) p.seekToPreviousMediaItem() else {
                direction = 1
                deck.previous()
            }
        }
    }

    Column(Modifier.fillMaxSize()
        .graphicsLayer {
            translationY = if (reduced) 0f else pullOffset * .72f
            scaleX = .79f + .21f * Motion.easeOutQuad.transform(expansion.value)
            scaleY = scaleX
        }
        .windowInsetsPadding(WindowInsets.safeDrawing)
        .semantics { paneTitle = playerTitle }) {
        Box(
            Modifier.fillMaxWidth().playerPart(expansion, .19f)
                .draggable(
                    state = pullState,
                    orientation = Orientation.Vertical,
                    enabled = !closing,
                    onDragStarted = {
                        pull = pullOffset
                        pulling = true
                    },
                    onDragStopped = { velocity ->
                        pulling = false
                        if (pull >= pullThreshold || (pull > pullThreshold / 3 && pull + velocity * .12f >= pullThreshold)) {
                            closing = true
                            haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
                            dismiss()
                        } else pull = 0f
                    },
                ),
        ) {
            ScreenHeader(
                title = null,
                leading = { HeaderButton(R.drawable.chevron_down, R.string.close_player, close) },
                trailing = {
                    HeaderPlate {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AppIconButton(onClick = openDevices) {
                                Icon(painterResource(R.drawable.devices), stringResource(R.string.devices),
                                    Modifier.size(Dimens.icon))
                            }
                            if (onMiniWindow != null) AppIconButton(onClick = onMiniWindow) {
                                Icon(painterResource(R.drawable.picture_in_picture), stringResource(R.string.mini_window),
                                    Modifier.size(Dimens.icon))
                            }
                            TrackActions(track = track, record = remote?.record, showLikedHeart = false, allowQueue = false)
                        }
                    }
                },
            )
        }

        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
            // Another device needs room for its name and volume.
            val coverLimit = (maxHeight * if (remote == null) .56f else .36f).coerceIn(156.dp, 460.dp)
            val lyricsWidth = minOf(maxWidth, 508.dp)
            val inset = if (maxWidth < 304.dp) Dimens.spaceSm else Dimens.spaceLg
            Column(
                Modifier.widthIn(max = 508.dp).fillMaxWidth().verticalScroll(scroll).heightIn(min = maxHeight)
                    .padding(start = inset, end = inset, bottom = Dimens.spaceMd),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                val artwork = Modifier.widthIn(max = coverLimit).fillMaxWidth().aspectRatio(1f)
                val coverShape = CoverStyle.Player.shape
                val gestures = Modifier.pointerInput(Unit) {
                    awaitEachGesture {
                        val start = awaitFirstDown(requireUnconsumed = false)
                        val touch = awaitTouchSlopOrCancellation(start.id) { change, _ ->
                            val movement = change.position - start.position
                            if (abs(movement.x) > abs(movement.y) || (movement.y > 0 && scroll.value == 0)) {
                                change.consume()
                            }
                        } ?: return@awaitEachGesture
                        var movement = touch.position - start.position
                        val horizontal = abs(movement.x) > abs(movement.y)
                        val complete = drag(touch.id) { change ->
                            movement = change.position - start.position
                            change.consume()
                        }
                        if (complete) {
                            if (horizontal && abs(movement.x) >= 44.dp.toPx()) {
                                switchBySwipe(if (movement.x < 0) -1 else 1)
                            } else if (!horizontal && movement.y >= 54.dp.toPx()) {
                                haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                dismiss()
                            }
                        }
                    }
                }
                if (lyrics != null) LyricsPanel(lyrics, deck,
                    artwork.overflowing(lyricsWidth, top = Dimens.spaceXs, bottom = Dimens.spaceSm)
                        .playerPart(expansion, .04f))
                else Box(
                    artwork.playerPart(expansion, .04f).graphicsLayer { scaleX = coverScale; scaleY = coverScale }
                        .shadow(18.dp, coverShape, clip = true, ambientColor = CoverShadow, spotColor = CoverShadow)
                        .clipToBounds().then(gestures),
                ) {
                    AnimatedContent(track to deck.covers, transitionSpec = { trackSlide(direction, reduced) },
                        contentKey = { it.first.uri }, label = "Playback artwork") { (shown, covers) ->
                        Cover(shown.uri, Modifier.fillMaxSize(), CoverStyle.Player, covers)
                    }
                }
                Spacer(Modifier.height(Dimens.spaceLg))
                Row(Modifier.fillMaxWidth().playerPart(expansion, .12f), verticalAlignment = Alignment.CenterVertically) {
                    AnimatedContent(track, modifier = Modifier.weight(1f).clipToBounds(),
                        transitionSpec = { trackSlide(direction, reduced) }, contentKey = { it.uri },
                        label = "Track metadata") { shown ->
                        val silent = remote?.silent == true
                        val artist = shown.artist.takeIf(String::isNotBlank)
                        Column(Modifier.heightIn(min = metadataHeight), verticalArrangement = Arrangement.Center) {
                            Text(shown.title.ifBlank { stringResource(R.string.unknown_track) }, style = Type.h2,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(if (silent) stringResource(R.string.devices_silent, remote.device.title())
                                else artist ?: stringResource(R.string.unknown_artist),
                                Modifier.clickable(enabled = artist != null && remote == null, onClick = tap { artist?.let(openArtist) })
                                    .padding(top = 4.dp, bottom = 4.dp),
                                style = Type.body, color = if (silent) colors.error else colors.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (playback != null && wave.owns(track.uri)) AppIconButton(onClick = wave::dislikeCurrent) {
                        Icon(painterResource(R.drawable.dislike), stringResource(R.string.wave_dislike))
                    }
                    TrackActions(track = track, record = remote?.record, showHeart = true, showMenu = false)
                }
                if (remote != null) PlayingOn(remote.device, Modifier.fillMaxWidth().heightIn(min = 40.dp),
                    openDevices)
                PlaybackFeedback(deck)
                Column(Modifier.fillMaxWidth().playerPart(expansion, .23f)) { PlayerPosition(deck) }
                Spacer(Modifier.height(Dimens.spaceMd))
                PlayerControls(deck,
                    previous = {
                        previousRequested = deck.hasPrevious
                        if (remote != null) direction = 1
                        deck.previous()
                    },
                    next = next)
                if (remote != null) RemoteVolume(remote, Modifier.fillMaxWidth().padding(top = Dimens.spaceSm))
                Spacer(Modifier.height(Dimens.spaceSm))
                FlowRow(
                    Modifier.fillMaxWidth().playerPart(expansion, .32f),
                    horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs, Alignment.CenterHorizontally),
                ) {
                    if (playback != null) PlayerTool(R.drawable.equalizer, R.string.sound_controls, audioActive) { audioOpen = true }
                    PlayerTool(R.drawable.lyrics, R.string.lyrics, active = lyricsOpen,
                        menuOpen = lyricsMenu, onHoldLabel = R.string.lyrics_options,
                        // The choices are about the text on screen, so holding the button opens it as well.
                        onHold = {
                            lyricsOpen = true
                            lyricsMenu = true
                        },
                        menu = { face -> if (lyrics != null) LyricsMenu(lyrics, lyricsMenu, face) { lyricsMenu = false } },
                    ) { lyricsOpen = !lyricsOpen }
                    if (playback != null) PlayerTool(R.drawable.queue, R.string.queue) { queueOpen = true }
                }
            }
        }
    }
    if (playback == null) SideEffect {
        audioOpen = false
        queueOpen = false
    } else {
        if (audioOpen) AudioSheet(playback) { audioOpen = false }
        if (queueOpen) QueueSheet(playback) { queueOpen = false }
    }
}

/** Keeps the place of the cover in the layout but draws wider and a little taller, over the side margins of the page. */
private fun Modifier.overflowing(width: Dp, top: Dp, bottom: Dp) = layout { measurable, constraints ->
    val placeable = measurable.measure(Constraints.fixed(maxOf(width.roundToPx(), constraints.maxWidth),
        constraints.maxHeight + top.roundToPx() + bottom.roundToPx()))
    layout(constraints.maxWidth, constraints.maxHeight) {
        placeable.place((constraints.maxWidth - placeable.width) / 2, -top.roundToPx())
    }
}

@Composable
private fun PlaybackFeedback(deck: Deck) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val playback = deck as? Playback
    val mediaId = deck.track.uri
    when {
        playback?.failed == true -> Column(
            Modifier.fillMaxWidth()
                .background(colors.errorContainer, RoundedCornerShape(Dimens.radiusMedium))
                .padding(horizontal = Dimens.spaceSm),
        ) {
            Text(
                stringResource(playbackErrorMessage(mediaId, playback.errorCode)),
                Modifier.padding(top = Dimens.spaceSm)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                style = Type.cap,
                color = colors.onErrorContainer,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                QuietButton(onClick = playback::toggle, color = colors.onErrorContainer) {
                    Text(stringResource(R.string.retry))
                }
                youtubeWatchPage(mediaId)?.let { page ->
                    QuietButton(onClick = {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, page.toUri()))
                        } catch (_: ActivityNotFoundException) {
                            Toast.makeText(context, R.string.browser_error, Toast.LENGTH_SHORT).show()
                        }
                    }, color = colors.onErrorContainer) {
                        Text(stringResource(R.string.open_in_youtube))
                    }
                }
            }
        }
        deck.buffering -> Row(
            Modifier.padding(vertical = Dimens.spaceXs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
        ) {
            if (!LocalReduceMotion.current) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(
                stringResource(R.string.player_buffering),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = Type.cap,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PlayerTool(
    icon: Int,
    label: Int,
    active: Boolean = false,
    menuOpen: Boolean = false,
    onHoldLabel: Int? = null,
    onHold: (() -> Unit)? = null,
    menu: @Composable (face: Brush) -> Unit = {},
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val interactions = remember { MutableInteractionSource() }
    val face = SolidColor(if (active) palette.glassSelected else palette.track)
    val content = if (active) palette.accent else palette.text
    val handoff by menuAnchorAlpha(menuOpen)
    Box(Modifier.minimumInteractiveComponentSize()) {
        // The menu takes the bounds of this box for the shape it grows out of.
        Box {
            Row(
                Modifier.graphicsLayer { alpha = handoff }.glassReaction(interactions, 28.dp)
                    .clip(CircleShape).background(face)
                    .combinedClickable(
                        interactionSource = interactions, indication = ripple(), role = Role.Button,
                        onLongClickLabel = onHoldLabel?.let { stringResource(it) }, onLongClick = onHold,
                        onClick = tap(onClick),
                    )
                    .semantics { selected = active }
                    .defaultMinSize(ButtonDefaults.MinWidth, ButtonDefaults.MinHeight)
                    .padding(horizontal = Dimens.spaceSm),
                horizontalArrangement = Arrangement.spacedBy(ButtonDefaults.IconSpacing, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(icon), null, Modifier.size(ButtonDefaults.IconSize), tint = content)
                Text(stringResource(label), color = content, style = MaterialTheme.typography.labelLarge)
            }
            menu(face)
        }
    }
}

internal fun trackSlide(direction: Int, reduced: Boolean): ContentTransform =
    if (reduced) EnterTransition.None togetherWith ExitTransition.None
    else (slideInHorizontally(spring(dampingRatio = .88f, stiffness = 410f)) { -direction * it / 3 } +
        fadeIn(tween(Motion.enter, easing = Motion.easeOutQuad))) togetherWith
        (slideOutHorizontally(tween(Motion.enter, easing = Motion.easeOutQuint)) { direction * it / 3 } +
            fadeOut(tween(Motion.pop, easing = Motion.easeOutQuad)))

@Composable
private fun PlayerControls(deck: Deck, previous: () -> Unit, next: () -> Unit) {
    val playback = deck as? Playback
    val mode = playback?.repeatMode ?: Player.REPEAT_MODE_OFF
    val failed = playback?.failed == true
    val repeatLabel = when (mode) {
        Player.REPEAT_MODE_ONE -> R.string.repeat_one
        Player.REPEAT_MODE_ALL -> R.string.repeat_all
        else -> R.string.repeat_off
    }
    val interactions = remember { MutableInteractionSource() }
    val reduced = LocalReduceMotion.current
    val toggleLabel = stringResource(when {
        failed -> R.string.retry
        deck.playing -> R.string.pause
        else -> R.string.play
    })
    val toggleIcon = when {
        failed -> R.drawable.refresh_artwork
        deck.playing -> R.drawable.pause
        else -> R.drawable.play
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        Control(R.drawable.shuffle, R.string.shuffle, active = playback?.shuffle == true, enabled = playback != null) {
            playback?.player?.run { shuffleModeEnabled = !shuffleModeEnabled }
        }
        Control(R.drawable.previous, R.string.previous,
            enabled = deck.hasPrevious || deck.canSeek, click = previous)
        FilledIconButton(
            onClick = tap(deck::toggle), interactionSource = interactions,
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color.Transparent, contentColor = MaterialTheme.colorScheme.onPrimary),
            modifier = Modifier.size(64.dp).playerGlass(MaterialTheme.colorScheme.primary, Color.White, interactions)
                .semantics { contentDescription = toggleLabel },
        ) {
            AnimatedContent(toggleIcon, transitionSpec = {
                if (reduced) EnterTransition.None togetherWith ExitTransition.None
                else (fadeIn(tween(110)) + scaleIn(spring(.56f, 550f), initialScale = .58f))
                    .togetherWith(fadeOut(tween(85)) + scaleOut(tween(100), targetScale = .65f))
            }, label = "Playback button") { icon ->
                Icon(painterResource(icon), null, Modifier.size(28.dp))
            }
        }
        Control(R.drawable.next, R.string.next, enabled = deck.hasNext, click = next)
        Control(if (mode == Player.REPEAT_MODE_ONE) R.drawable.repeat_one else R.drawable.repeat,
            repeatLabel, active = mode != Player.REPEAT_MODE_OFF, enabled = playback != null) {
            playback?.player?.repeatMode = when (mode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
        }
    }
}

@Composable
private fun Control(icon: Int, label: Int, active: Boolean = false, enabled: Boolean = true, click: () -> Unit) {
    val palette = LocalPalette.current
    val interactions = remember { MutableInteractionSource() }
    AppIconButton(onClick = click, enabled = enabled,
        modifier = Modifier.size(Dimens.touchTarget).glassReaction(interactions, 28.dp).semantics { selected = active },
        interactionSource = interactions,
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = if (active) palette.glassSelected else palette.track,
            contentColor = if (active) palette.accent else palette.text,
        )) {
        Icon(painterResource(icon), stringResource(label), Modifier.size(24.dp))
    }
}

@Composable
private fun PlayerPosition(p: Deck) {
    val position by rememberPosition(p)
    var preview by remember(p.key) { mutableStateOf<Float?>(null) }
    val colors = MaterialTheme.colorScheme
    val duration = p.duration
    val progress = preview ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val enabled = duration > 0 && p.canSeek && (p as? Playback)?.failed != true
    val label = stringResource(R.string.seek)
    val elapsed = preview?.let { (duration * it.toDouble()).roundToLong() } ?: position
    val elapsedText = clockText(elapsed)
    val durationText = clockText(duration)
    val positionLabel = stringResource(R.string.player_seek_position, elapsedText, durationText)
    key(p.key) {
        GlassSlider(
            value = progress,
            onValueChange = { preview = it },
            onValueChangeFinished = {
                preview?.let {
                    p.seek((duration * it.toDouble()).roundToLong())
                }
                preview = null
            },
            enabled = enabled,
            modifier = Modifier.semantics {
                contentDescription = label
                if (duration > 0) stateDescription = positionLabel
            },
        )
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(elapsedText, style = Type.cap, color = colors.onSurfaceVariant)
        Text(durationText, style = Type.cap, color = colors.onSurfaceVariant)
    }
}

/** A key for every row: the same track may stand in the queue more than once. */
internal fun queueKeys(ids: List<String>): List<String> {
    val seen = HashMap<String, Int>()
    return ids.map { id -> "${seen.merge(id, 1, Int::plus)}:$id" }
}

@Composable
private fun QueueSheet(p: Playback, dismiss: () -> Unit) {
    val state = rememberLazyListState(
        initialFirstVisibleItemIndex = p.index.coerceIn(0, p.queue.lastIndex.coerceAtLeast(0)),
    )
    val scope = rememberCoroutineScope()
    val reduceMotion = LocalReduceMotion.current
    val queue = p.queue
    val timeline = p.queueTimeline
    val palette = LocalPalette.current
    val keys = remember(queue) { queueKeys(queue.map { it.mediaId }) }
    // What has been played and what is playing keep their places.
    val movable = if (p.shuffle) queue.size else (p.index + 1).coerceIn(0, queue.size)
    val reorder = rememberRowReorder(state, p, remember(keys, movable) { keys.drop(movable) }) { from, to ->
        p.moveQueuedItem(movable + from, movable + to, timeline)
    }
    val order = remember(keys, reorder.preview) {
        val shown = reorder.preview?.toSet() ?: return@remember keys.indices.toList()
        val places = keys.withIndex().associate { (index, key) -> key to index }
        keys.indices.filter { keys[it] !in shown } + reorder.preview.orEmpty().mapNotNull(places::get)
    }
    var pendingClear by remember(p) { mutableStateOf<Timeline?>(null) }
    val currentVisible by remember(p, state) {
        derivedStateOf { state.layoutInfo.visibleItemsInfo.any { it.index == p.index } }
    }
    GlassSheet(
        stringResource(R.string.queue), dismiss, R.drawable.queue,
        subtitle = stringResource(R.string.track_count, queue.size),
        actions = {
            if (p.index in queue.indices && !currentVisible) {
                AppIconButton(onClick = {
                    scope.launch {
                        val index = p.index
                        if (index in p.queue.indices) {
                            if (reduceMotion) state.scrollToItem(index) else state.animateScrollToItem(index)
                        }
                    }
                }) {
                    Icon(painterResource(R.drawable.equalizer), stringResource(R.string.player_show_current),
                        Modifier.size(Dimens.icon), tint = MaterialTheme.colorScheme.primary)
                }
            }
            if (queue.isNotEmpty()) {
                AppIconButton(onClick = { pendingClear = timeline }) {
                    Icon(painterResource(R.drawable.delete), stringResource(R.string.queue_clear),
                        Modifier.size(Dimens.icon), tint = MaterialTheme.colorScheme.error)
                }
            }
        },
    ) {
        LazyColumn(Modifier.fillMaxHeight(.60f), state = state, contentPadding = PaddingValues(bottom = Dimens.spaceXs)) {
            items(order, key = { keys[it] }) { index ->
                val item = queue[index]
                val active = index == p.index
                val duration = if (active) p.duration else item.mediaId.onlineInfo()?.queryParameter("ms")?.toLongOrNull() ?: 0L
                val remove: (() -> Unit)? = if (!active && (p.shuffle || index > p.index)) ({ p.removeQueuedItem(index, timeline) })
                    else null
                var menu by remember { mutableStateOf(false) }
                Row(
                    reorder.lift(keys[index]).fillMaxWidth().padding(horizontal = Dimens.spaceXs)
                        .background(if (active) palette.glassSelected else Color.Transparent, RoundedCornerShape(Dimens.radiusMedium))
                        .semantics { selected = active },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // With shuffle on, the rows are not in the order of playing: there is nothing to rearrange.
                    if (!p.shuffle) {
                        if (index >= movable) ReorderHandle(reorder, keys[index],
                            moveUp = if (index > movable) ({ p.moveQueuedItem(index, index - 1, timeline) }) else null,
                            moveDown = if (index < queue.lastIndex) ({ p.moveQueuedItem(index, index + 1, timeline) }) else null)
                        else Spacer(Modifier.width(ReorderHandleWidth))
                    }
                    Box(Modifier.weight(1f)) {
                        TrackRow(item.localTrack(duration), active = active, allowActions = false, hasDragHandle = !p.shuffle,
                            hold = remove?.let { { menu = true } }) {
                            if (p.queueTimeline === timeline) p.jump(index)
                        }
                        Box(Modifier.align(Alignment.CenterEnd).size(Dimens.touchTarget)) {
                            MoreMenu(menu, onDismissRequest = { menu = false }) {
                                ActionMenuItem(stringResource(R.string.queue_remove_track), R.drawable.remove_item, destructive = true) {
                                    menu = false
                                    remove?.invoke()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    val expectedTimeline = pendingClear
    if (expectedTimeline != null && expectedTimeline == timeline && queue.isNotEmpty()) {
        GlassDialog(
            onDismissRequest = { pendingClear = null },
            title = { Text(stringResource(R.string.queue_clear)) },
            text = { Text(stringResource(R.string.queue_clear_confirmation)) },
            confirmButton = { confirm ->
                DialogAction(stringResource(R.string.queue_clear), destructive = true) {
                    confirm {
                        if (p.clearQueue(expectedTimeline)) dismiss()
                    }
                }
            },
        )
    }
    LaunchedEffect(timeline) {
        if (pendingClear != timeline) pendingClear = null
    }
}
