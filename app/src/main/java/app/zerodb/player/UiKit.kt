package app.zerodb.player

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Type
import app.zerodb.player.ui.theme.buttonPress
import app.zerodb.player.ui.theme.pressMotion

// Shared look of every screen, taken from the desktop base.slint. Use it instead of Material defaults.

/** Adds the touch vibration every control shares. Use it for each tappable element that is not built from this file. */
@Composable
internal fun tap(action: () -> Unit): () -> Unit {
    val haptics = LocalHapticFeedback.current
    return {
        haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
        action()
    }
}

@Composable
internal fun AppIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: IconButtonColors = IconButtonDefaults.iconButtonColors(),
    interactionSource: MutableInteractionSource? = null,
    content: @Composable () -> Unit,
) = IconButton(tap(onClick), modifier, enabled, colors, interactionSource, content = content)

internal val PanelShape = RoundedCornerShape(Dimens.radiusLarge)

/** The only card surface: translucent, 18 dp corners, no border. */
@Composable
internal fun Modifier.panel(onClick: (() -> Unit)? = null): Modifier {
    val palette = LocalPalette.current
    val framed = clip(PanelShape)
    if (onClick == null) return framed.background(palette.glassCard)
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    return framed.pressMotion(pressed, palette.glassCard, palette.glassPressed)
        .clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = tap(onClick))
}

/** One header geometry for nested screens and the player: an optional centered title between two buttons. */
@Composable
internal fun ScreenHeader(
    title: String?,
    modifier: Modifier = Modifier,
    leading: @Composable () -> Unit = {},
    trailing: @Composable () -> Unit = {},
) {
    Box(modifier.fillMaxWidth()
        .padding(horizontal = Dimens.screenInset, vertical = Dimens.spaceXs)
        .heightIn(min = Dimens.touchTarget)) {
        Box(Modifier.align(Alignment.CenterStart)) { leading() }
        if (title != null) Text(title, Modifier.align(Alignment.Center).padding(horizontal = Dimens.touchTarget + 2.dp)
            .semantics { heading() }, style = Type.h3, color = LocalPalette.current.text,
            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Box(Modifier.align(Alignment.CenterEnd)) { trailing() }
    }
}

/** Title of a dock tab: larger than [ScreenHeader] but shorter, since it holds no buttons. */
@Composable
internal fun TabHeader(title: String) {
    Box(Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceLg).heightIn(min = 40.dp)) {
        Icon(painterResource(R.drawable.zerodb), null, Modifier.align(Alignment.CenterStart), tint = Color.Unspecified)
        Text(title, Modifier.align(Alignment.Center).padding(horizontal = Dimens.spaceXl).semantics { heading() },
            style = Type.h2, color = LocalPalette.current.text, textAlign = TextAlign.Center,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Glass capsule behind header buttons. */
@Composable
internal fun HeaderPlate(content: @Composable () -> Unit) {
    val palette = LocalPalette.current
    Surface(shape = CircleShape, color = palette.track,
        contentColor = palette.text, border = BorderStroke(1.dp, palette.trackRim), content = content)
}

@Composable
internal fun HeaderButton(@DrawableRes icon: Int, label: Int, onClick: () -> Unit) {
    HeaderPlate {
        AppIconButton(onClick = onClick, modifier = Modifier.size(Dimens.touchTarget)) {
            Icon(painterResource(icon), stringResource(label), Modifier.size(Dimens.icon))
        }
    }
}

@Composable
internal fun BackButton(close: () -> Unit) =
    HeaderButton(R.drawable.back, R.string.back, LocalPageClose.current ?: close)

@Composable
internal fun IconBadge(
    @DrawableRes icon: Int,
    size: Dp = 40.dp,
    tint: Color = LocalPalette.current.accent,
    background: Color = LocalPalette.current.glassSelected,
) {
    val radius = if (size < 40.dp) Dimens.radiusSmall else Dimens.radiusMedium
    Box(Modifier.size(size).background(background, RoundedCornerShape(radius)), contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), null, Modifier.size(Dimens.icon), tint = tint)
    }
}

private val ButtonPadding = PaddingValues(horizontal = Dimens.spaceMd)

/** Accent capsule: the main action of a screen, dialog or panel. */
@Composable
internal fun PrimaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    contentPadding: PaddingValues = ButtonPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val palette = LocalPalette.current
    val interactions = remember { MutableInteractionSource() }
    Button(tap(onClick), modifier.buttonPress(interactions), enabled, shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (destructive) palette.error else palette.accent, contentColor = palette.onAccent,
            disabledContainerColor = palette.disabledBg, disabledContentColor = palette.disabledFg,
        ), contentPadding = contentPadding, interactionSource = interactions, content = content)
}

/** Neutral glass capsule with accent text: every other visible action. */
@Composable
internal fun SecondaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val palette = LocalPalette.current
    val interactions = remember { MutableInteractionSource() }
    OutlinedButton(tap(onClick), modifier.buttonPress(interactions), enabled, shape = CircleShape,
        colors = ButtonDefaults.outlinedButtonColors(containerColor = palette.track, contentColor = palette.accent,
            disabledContainerColor = Color.Transparent, disabledContentColor = palette.disabledFg),
        border = BorderStroke(1.dp, if (enabled) palette.trackRim else palette.disabledBg),
        contentPadding = contentPadding, interactionSource = interactions) {
        ProvideTextStyle(Type.body) { content() }
    }
}

/** Low-priority action without a plate. */
@Composable
internal fun QuietButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color = LocalPalette.current.accent,
    contentPadding: PaddingValues = PaddingValues(horizontal = Dimens.spaceSm),
    content: @Composable RowScope.() -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    TextButton(tap(onClick), modifier.buttonPress(interactions), enabled, shape = CircleShape,
        colors = ButtonDefaults.textButtonColors(contentColor = color,
            disabledContentColor = LocalPalette.current.disabledFg),
        contentPadding = contentPadding, interactionSource = interactions) {
        ProvideTextStyle(Type.body) { content() }
    }
}

/** Card of a playlist-like list: cover, two lines of text and an optional trailing control. */
@Composable
internal fun MediaRow(
    title: String,
    caption: String,
    cover: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
    badge: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    open: () -> Unit,
) {
    val palette = LocalPalette.current
    Row(modifier.fillMaxWidth().panel(open), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).padding(Dimens.spaceXs), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
            cover(Modifier.size(56.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                    Text(title, Modifier.weight(1f, fill = false), style = Type.body, fontWeight = FontWeight.SemiBold,
                        color = palette.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    badge?.invoke()
                }
                if (caption.isNotBlank()) Text(caption, style = Type.cap, color = palette.secondary, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
            }
        }
        if (trailing != null) trailing()
        else Icon(painterResource(R.drawable.chevron_right), null,
            Modifier.padding(end = Dimens.spaceMd).size(Dimens.icon), tint = palette.secondary)
    }
}

@Composable
private fun fieldColors(): TextFieldColors {
    val palette = LocalPalette.current
    return TextFieldDefaults.colors(
        focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
        disabledContainerColor = Color.Transparent, errorContainerColor = Color.Transparent,
        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
        disabledIndicatorColor = Color.Transparent, errorIndicatorColor = Color.Transparent,
        cursorColor = palette.accent,
        focusedLabelColor = palette.accent, unfocusedLabelColor = palette.secondary,
        focusedPlaceholderColor = palette.secondary, unfocusedPlaceholderColor = palette.secondary,
    )
}

/** Glass capsule under a field. The label stays inside it, so nothing cuts through the rim. */
@Composable
private fun Modifier.fieldPlate(interactions: MutableInteractionSource, tall: Boolean, error: Boolean): Modifier {
    val palette = LocalPalette.current
    val focused by interactions.collectIsFocusedAsState()
    val shape = if (tall) PanelShape else CircleShape
    val rim = if (error) palette.error else if (focused) palette.accent else palette.trackRim
    return clip(shape).background(palette.track).border(1.dp, rim, shape)
}

@Composable
internal fun AppTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
    isError: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    singleLine: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
) {
    val interactions = remember { MutableInteractionSource() }
    Column(modifier) {
        TextField(value, onValueChange, Modifier.fillMaxWidth().fieldPlate(interactions, !singleLine, isError),
            enabled = enabled, textStyle = Type.body, label = label?.let { { it() } }, placeholder = placeholder,
            isError = isError, keyboardOptions = keyboardOptions, singleLine = singleLine, minLines = minLines,
            maxLines = maxLines, interactionSource = interactions, colors = fieldColors())
        if (supportingText != null) Box(Modifier.padding(horizontal = Dimens.spaceMd, vertical = 4.dp)) {
            CompositionLocalProvider(LocalContentColor provides
                if (isError) LocalPalette.current.error else LocalPalette.current.secondary) {
                ProvideTextStyle(Type.cap) { supportingText() }
            }
        }
    }
}

@Composable
internal fun AppSecureField(
    state: TextFieldState,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: @Composable () -> Unit,
    imeAction: ImeAction = ImeAction.Default,
    onKeyboardAction: KeyboardActionHandler? = null,
) {
    val interactions = remember { MutableInteractionSource() }
    SecureTextField(state, modifier.fieldPlate(interactions, tall = false, error = false), enabled = enabled,
        textStyle = Type.body, label = { label() },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password,
            imeAction = imeAction),
        onKeyboardAction = onKeyboardAction, interactionSource = interactions, colors = fieldColors())
}

/** Search and filter field. The close button stays visible when [alwaysClosable] is set. */
@Composable
internal fun SearchField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    clearLabel: Int,
    modifier: Modifier = Modifier,
    alwaysClosable: Boolean = false,
    imeAction: ImeAction = ImeAction.Search,
    clear: () -> Unit,
    submit: () -> Unit,
) {
    val palette = LocalPalette.current
    val interactions = remember { MutableInteractionSource() }
    TextField(
        value, onValueChange,
        modifier.fieldPlate(interactions, tall = false, error = false).semantics { contentDescription = label },
        textStyle = Type.body, singleLine = true, interactionSource = interactions, colors = fieldColors(),
        keyboardOptions = KeyboardOptions(imeAction = imeAction),
        keyboardActions = KeyboardActions(onAny = { submit() }),
        placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = {
            AppIconButton(onClick = submit, enabled = value.isNotBlank(),
                colors = IconButtonDefaults.iconButtonColors(contentColor = palette.accent,
                    disabledContentColor = palette.secondary)) {
                Icon(painterResource(R.drawable.search), label, Modifier.size(Dimens.icon))
            }
        },
        trailingIcon = if (alwaysClosable || value.isNotEmpty()) ({
            AppIconButton(onClick = clear) {
                Icon(painterResource(R.drawable.close), stringResource(clearLabel), Modifier.size(Dimens.icon))
            }
        }) else null,
    )
}

/** Switches the pages of one screen or sheet. Options inside a page use [GlassFilterChip]. */
@Composable
internal fun PageSelector(
    labels: List<Int>,
    selected: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    select: (Int) -> Unit,
) {
    var drag by remember { mutableStateOf<Float?>(null) }
    val position = animateFloatAsState(drag ?: selected.toFloat(),
        if (LocalReduceMotion.current) snap() else SelectorSpring, label = "Page selector travel")
    PillSelector(labels, selected, position, { drag = it.takeIf { enabled } }, modifier) { if (enabled) select(it) }
}

/** Glass track with a white pill that swells into a lens under the finger. */
@Composable
internal fun GlassSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val palette = LocalPalette.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val dragged by interaction.collectIsDraggedAsState()
    val lens by animateFloatAsState(
        if (enabled && (pressed || dragged)) 1f else 0f,
        if (LocalReduceMotion.current) snap() else spring(dampingRatio = .6f, stiffness = 256f),
        label = "Slider lens",
    )
    val refraction = rememberRefractingLens()
    val haptics = LocalHapticFeedback.current
    val slider = remember { SliderState(value = value) }
    SideEffect { slider.value = value }
    Slider(
        state = slider,
        onValueChange = onValueChange,
        onValueChangeFinished = {
            haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
            onValueChangeFinished?.invoke()
        },
        enabled = enabled,
        interactionSource = interaction,
        modifier = modifier.fillMaxWidth(),
        thumb = { Spacer(Modifier.size(1.dp, 14.dp)) },
        track = { state ->
            Canvas(Modifier.fillMaxWidth().height(28.dp)) {
                val thickness = 6.dp.toPx()
                val top = center.y - thickness / 2
                val radius = CornerRadius(thickness / 2)
                val width = state.value.coerceIn(0f, 1f) * size.width
                val rtl = layoutDirection == LayoutDirection.Rtl
                val thumbX = if (rtl) size.width - width else width
                val hairline = Stroke(1.dp.toPx())
                val swell = lens.coerceIn(0f, 1f)
                val pill = Size(26.dp.toPx() * (1 + .86f * lens), 14.dp.toPx() * (1 + .76f * lens))
                val origin = Offset((thumbX - pill.width / 2).coerceIn(0f, (size.width - pill.width).coerceAtLeast(0f)), center.y - pill.height / 2)
                val round = CornerRadius(pill.height / 2)
                refraction.draw(this, RoundRect(Rect(origin, pill), round), swell, room = 4.dp) {
                    drawRoundRect(palette.track, Offset(0f, top), Size(size.width, thickness), radius)
                    drawRoundRect(palette.trackRim, Offset(0f, top), Size(size.width, thickness), radius, style = hairline)
                    if (width > 0f) drawRoundRect(if (enabled) palette.accent else palette.disabledFg,
                        Offset(if (rtl) thumbX else 0f, top), Size(width, thickness), radius)
                }
                drawRoundRect(if (enabled) Color.White.copy(alpha = 1f - (1f - palette.lensAlpha * .6f) * swell)
                    else palette.disabledFg, origin, pill, round)
                drawRoundRect(palette.lensRim.copy(alpha = .12f + palette.lensRimAlpha * swell), origin, pill, round,
                    style = hairline)
            }
        },
    )
}
