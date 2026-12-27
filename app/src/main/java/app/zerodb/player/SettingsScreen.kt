package app.zerodb.player

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Motion
import app.zerodb.player.ui.theme.Palette
import app.zerodb.player.ui.theme.Type
import app.zerodb.player.ui.theme.pressMotion
import java.text.NumberFormat

internal enum class SettingsPage(val route: String, val title: Int, val icon: Int, val description: Int?) {
    Appearance("appearance", R.string.appearance, R.drawable.palette, null),
    Sources("sources", R.string.sources, R.drawable.source_network, R.string.source_settings_title),
    Playlists("playlist_settings", R.string.playlists, R.drawable.playlists, R.string.playlist_insert_title),
    Storage("storage", R.string.storage, R.drawable.storage, R.string.settings_storage_hint),
    ListenBrainz("listenbrainz", R.string.listenbrainz_title, R.drawable.note, R.string.settings_listenbrainz_hint),
    About("about", R.string.about_title, R.drawable.info, null),
}

@Composable
internal fun SettingsOverview(dark: Boolean, language: AppLanguage, open: (SettingsPage) -> Unit) {
    val downloadCount = musicStorage().selected.size
    val themeLabel = stringResource(if (dark) R.string.dark else R.string.light)
    val languageLabel = stringResource(if (language == AppLanguage.System) R.string.settings_system_language else language.labelRes)
    val groups = listOf(
        R.string.settings_music to listOf(SettingsPage.Sources, SettingsPage.Playlists, SettingsPage.Storage, SettingsPage.ListenBrainz),
        R.string.settings_app to listOf(SettingsPage.Appearance, SettingsPage.About),
    )
    SettingsContent {
        groups.forEach { (title, pages) -> SettingsSection(title) {
            SettingsGroup {
                pages.forEachIndexed { index, page ->
                    if (index > 0) SettingsDivider()
                    val description = when {
                        page == SettingsPage.Appearance ->
                            "$themeLabel · $languageLabel"
                        page == SettingsPage.Storage && downloadCount > 0 ->
                            stringResource(R.string.offline_selected_count, downloadCount)
                        else -> page.description?.let { stringResource(it) }
                    }
                    SettingsRow(
                        title = stringResource(page.title),
                        description = description,
                        leadingIcon = page.icon,
                        onClick = { open(page) },
                        grouped = true,
                    )
                }
            }
        } }
    }
}

@Composable
internal fun PlaylistSettings(select: (PlaylistInsertPosition) -> Unit) {
    val selected = LocalPlaylistInsertPosition.current
    SettingsContent {
        SettingsRow(stringResource(R.string.playlist_insert_title)) {
            FlowRow(
                Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
            ) {
                PlaylistInsertPosition.entries.forEach { option ->
                    val label = when (option) {
                        PlaylistInsertPosition.End -> R.string.playlist_insert_end
                        PlaylistInsertPosition.Start -> R.string.playlist_insert_start
                    }
                    GlassFilterChip(option == selected, { select(option) }, { Text(stringResource(label)) })
                }
            }
        }
    }
}

@Composable
internal fun SettingsContent(
    spacing: Dp = Dimens.spaceLg,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 600.dp).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(top = LocalHeaderInset.current).padding(start = Dimens.screenInset, end = Dimens.screenInset,
                top = Dimens.spaceXs, bottom = Dimens.screenInset + LocalDockInset.current),
            verticalArrangement = Arrangement.spacedBy(spacing), content = content)
    }
}

@Composable
internal fun Appearance(
    mode: ThemeMode,
    select: (ThemeMode) -> Unit,
    language: AppLanguage,
    selectLanguage: (AppLanguage) -> Unit,
    reduceMotion: Boolean,
    setReduceMotion: (Boolean) -> Unit,
    backdrop: BackdropSettings,
    setBackdrop: (BackdropSettings) -> Unit,
    setDockIconsOnly: (Boolean) -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val fontScale = LocalDensity.current.fontScale
    SettingsContent(spacing = Dimens.spaceSm) {
        SettingsSection(R.string.theme) {
            BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
                if (maxWidth < 250.dp * fontScale) {
                    Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                        ThemeMode.entries.forEach { item ->
                            ThemeCard(item, mode == item, Modifier.fillMaxWidth()) { select(item) }
                        }
                    }
                } else {
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                        ThemeMode.entries.forEach { item ->
                            ThemeCard(item, mode == item, Modifier.weight(1f).fillMaxHeight()) { select(item) }
                        }
                    }
                }
            }
        }
        SettingsRow(stringResource(R.string.language)) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
            ) {
                AppLanguage.entries.forEach { item ->
                    GlassFilterChip(
                        selected = language == item,
                        onClick = { selectLanguage(item) },
                        label = { Text(stringResource(item.labelRes)) },
                    )
                }
            }
        }
        SettingsRow(
            title = stringResource(R.string.dock_icons_title),
            description = stringResource(R.string.dock_icons_hint),
            checked = LocalDockIconsOnly.current,
            onCheckedChange = setDockIconsOnly,
        )
        SettingsRow(
            title = stringResource(R.string.reduce_motion_title),
            description = stringResource(R.string.reduce_motion_hint),
            checked = reduceMotion,
            onCheckedChange = setReduceMotion,
        )
        SettingsRow(
            title = stringResource(R.string.backdrop_blur_title),
            description = stringResource(R.string.backdrop_blur_hint),
            checked = backdrop.enabled,
            onCheckedChange = { setBackdrop(backdrop.copy(enabled = it)) },
        ) {
            AnimatedVisibility(
                visible = backdrop.enabled,
                enter = if (reduced) EnterTransition.None else expandVertically(tween(Motion.expand)) + fadeIn(tween(Motion.pop)),
                exit = if (reduced) ExitTransition.None else shrinkVertically(tween(Motion.pop)) + fadeOut(tween(Motion.popClose)),
            ) {
                Column(Modifier.fillMaxWidth().padding(top = Dimens.spaceXs)) {
                    val locale = LocalConfiguration.current.locales[0]
                    val opacityText = remember(backdrop.opacity, locale) {
                        NumberFormat.getPercentInstance(locale).format(backdrop.opacity)
                    }
                    BackdropSlider(
                        label = stringResource(R.string.backdrop_opacity),
                        displayValue = opacityText,
                        value = backdrop.opacity,
                        enabled = backdrop.enabled,
                        onValueChange = { setBackdrop(backdrop.copy(opacity = it)) },
                    )
                    val toneLabel = when {
                        backdrop.tone < -0.05f -> R.string.backdrop_darker
                        backdrop.tone > 0.05f -> R.string.backdrop_lighter
                        else -> R.string.backdrop_neutral
                    }
                    BackdropSlider(
                        label = stringResource(R.string.backdrop_tone),
                        displayValue = stringResource(toneLabel),
                        value = (backdrop.tone + 0.5f).coerceIn(0f, 1f),
                        enabled = backdrop.enabled,
                        onValueChange = { setBackdrop(backdrop.copy(tone = it - 0.5f)) },
                    )
                    if (!backdrop.isDefault) {
                        SecondaryButton(onClick = { setBackdrop(BackdropSettings()) }, enabled = backdrop.enabled) {
                            Text(stringResource(R.string.reset))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BackdropSlider(
    label: String,
    displayValue: String,
    value: Float,
    enabled: Boolean,
    onValueChange: (Float) -> Unit,
) {
    val palette = LocalPalette.current
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
    ) {
        Text(label, Modifier.weight(1f), style = Type.cap, color = palette.secondary)
        Text(displayValue, style = Type.cap, color = palette.accent)
    }
    GlassSlider(value, onValueChange, Modifier.semantics { contentDescription = label }, enabled)
}

@Composable
internal fun AboutSection() {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val version = remember(context) {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        } catch (_: Exception) {
            ""
        }
    }
    fun openLink(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(context, R.string.browser_error, Toast.LENGTH_SHORT).show()
        }
    }
    SettingsContent {
        Box(Modifier.fillMaxWidth().panel()) {
            Row(
                Modifier.padding(Dimens.spaceMd),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
            ) {
                Box(
                    Modifier.size(62.dp).clip(Dimens.shapes.medium).background(palette.surface),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(painterResource(R.drawable.zerodb), null, Modifier.size(44.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.app_name), Modifier.semantics { heading() }, style = Type.h2)
                    Text(stringResource(R.string.about_subtitle), style = Type.cap, color = palette.secondary)
                    if (version.isNotBlank()) {
                        val shown = version.replace(PreviewSuffix, " " + stringResource(R.string.about_preview))
                        Text(stringResource(R.string.about_version, shown), style = Type.cap, color = palette.accent)
                    }
                }
            }
        }
        SettingsSection(R.string.about_updates) {
            Column(Modifier.fillMaxWidth().panel().padding(Dimens.spaceSm),
                verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                AndroidUpdateSettings(version, ::openLink)
            }
        }
        SettingsSection(R.string.about_project) {
            SettingsGroup {
                SettingsRow(
                    grouped = true,
                    title = stringResource(R.string.about_source_code),
                    description = "github.com/qunnoryda/ZeroDB-android",
                    leadingIcon = R.drawable.brand_github,
                    onClick = { openLink("https://github.com/qunnoryda/ZeroDB-android") },
                )
                SettingsDivider()
                SettingsRow(
                    grouped = true,
                    title = stringResource(R.string.about_report_issue),
                    description = stringResource(R.string.about_report_issue_hint),
                    leadingIcon = R.drawable.edit,
                    onClick = { openLink("https://github.com/qunnoryda/ZeroDB-android/issues") },
                )
                SettingsDivider()
                SettingsRow(
                    grouped = true,
                    title = stringResource(R.string.about_license),
                    description = stringResource(R.string.about_license_hint),
                    leadingIcon = R.drawable.info,
                    onClick = { openLink("https://github.com/qunnoryda/ZeroDB-android/blob/main/LICENSE") },
                )
            }
        }
    }
}

@Composable
private fun SettingsGroup(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().panel(), content = content)
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(Modifier.padding(start = 64.dp, end = Dimens.spaceSm),
        color = LocalPalette.current.hairline)
}

@Composable
internal fun SettingsSection(title: Int, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
        Text(stringResource(title), Modifier.semantics { heading() }, style = Type.h3)
        content()
    }
}

@Composable
internal fun SettingsRow(
    title: String,
    description: String? = null,
    onClick: (() -> Unit)? = null,
    leadingIcon: Int? = null,
    checked: Boolean? = null,
    onCheckedChange: ((Boolean) -> Unit)? = null,
    grouped: Boolean = false,
    content: @Composable (ColumnScope.() -> Unit)? = null,
) {
    val palette = LocalPalette.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val base = Modifier.fillMaxWidth()
        .then(if (grouped) Modifier else Modifier.clip(PanelShape))
        .pressMotion(pressed, if (grouped) Color.Transparent else palette.glassCard, palette.glassPressed)
    val row = if (onClick == null) base else base.clickable(
        onClick = tap(onClick), interactionSource = interaction, indication = null, role = Role.Button,
    )
    val header = if (checked != null && onCheckedChange != null) {
        val toggle = tap { onCheckedChange(!checked) }
        Modifier.fillMaxWidth().heightIn(min = Dimens.touchTarget)
            .toggleable(value = checked, role = Role.Switch, onValueChange = { toggle() },
                interactionSource = interaction, indication = null)
    } else Modifier
    Column(row.heightIn(min = if (grouped) 60.dp else 64.dp)
        .padding(horizontal = Dimens.spaceSm, vertical = if (grouped) Dimens.spaceXs else Dimens.spaceSm),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs, Alignment.CenterVertically)) {
        Row(header, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
            if (leadingIcon != null) {
                IconBadge(leadingIcon)
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = Type.body, fontWeight = FontWeight.SemiBold, color = palette.text)
                if (description != null) Text(description, style = Type.cap, color = palette.secondary)
            }
            if (checked != null) LiquidSwitch(checked, pressed)
            else if (onClick != null) Icon(painterResource(R.drawable.chevron_right), null,
                Modifier.size(Dimens.icon), tint = palette.secondary)
        }
        content?.invoke(this)
    }
}

@Composable
private fun ThemeCard(mode: ThemeMode, selected: Boolean, modifier: Modifier, select: () -> Unit) {
    val palette = LocalPalette.current
    val light = remember { Palette(dark = false) }
    val dark = remember { Palette(dark = true) }
    val preview = if (mode == ThemeMode.Dark) dark else light
    val shape = RoundedCornerShape(Dimens.radiusLarge)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val label = when (mode) {
        ThemeMode.System -> R.string.system
        ThemeMode.Light -> R.string.light
        ThemeMode.Dark -> R.string.dark
    }
    Column(modifier.clip(shape).pressMotion(pressed, palette.glassCard, palette.glassPressed)
        .border(1.dp, if (selected) palette.accent else Color.Transparent, shape)
        .selectable(selected, interactionSource = interaction, indication = null, role = Role.RadioButton, onClick = tap(select))
        .padding(Dimens.spaceXs), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().height(64.dp).clip(RoundedCornerShape(Dimens.radiusSmall))) {
            if (mode == ThemeMode.System) {
                ThemeSample(light, Modifier.weight(1f))
                ThemeSample(dark, Modifier.weight(1f))
            } else ThemeSample(preview, Modifier.fillMaxWidth())
        }
        Spacer(Modifier.height(Dimens.spaceXs))
        Text(stringResource(label), style = Type.cap, fontWeight = FontWeight.SemiBold,
            color = if (selected) palette.accent else palette.text, textAlign = TextAlign.Center)
    }
}

@Composable
private fun ThemeSample(palette: Palette, modifier: Modifier) {
    Box(modifier.fillMaxHeight().background(palette.canvas).padding(5.dp),
        contentAlignment = Alignment.Center) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp)).background(palette.surface).padding(5.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.fillMaxWidth(.8f).height(3.dp).background(palette.secondary, RoundedCornerShape(2.dp)))
            Box(Modifier.fillMaxWidth(.55f).height(3.dp).background(palette.rule, RoundedCornerShape(2.dp)))
            Box(Modifier.fillMaxWidth(.42f).height(5.dp).background(palette.accent, RoundedCornerShape(3.dp)))
        }
    }
}
