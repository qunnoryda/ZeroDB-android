package app.zerodb.player

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private data class RuleDraft(val key: Int, val rule: SmartRule)

@Composable
internal fun SmartPlaylistEditorSheet(
    initial: SmartPlaylistDef?,
    cloud: CollectionSnapshot,
    dismiss: () -> Unit,
    save: (SmartPlaylistDef) -> Unit,
) {
    val palette = LocalPalette.current
    val initialTitle = initial?.let { smartPlaylistTitle(it) }.orEmpty()
    var name by remember(initial?.uid) { mutableStateOf(initialTitle) }
    var matchAll by remember(initial?.uid) { mutableStateOf(initial?.matchAll ?: true) }
    val rules = remember(initial?.uid) {
        (initial?.rules?.takeIf { it.isNotEmpty() } ?: listOf(SmartRule.Genre()))
            .mapIndexed(::RuleDraft).toMutableStateList()
    }
    var nextRuleKey by remember(initial?.uid) { mutableIntStateOf(rules.size) }
    var sort by remember(initial?.uid) { mutableStateOf(initial?.sort ?: SmartSort.Artist) }
    var limitText by remember(initial?.uid) { mutableStateOf(initial?.limit?.toString().orEmpty()) }
    var sortMenu by remember { mutableStateOf(false) }

    val sheetTitle = stringResource(if (initial == null) R.string.smart_editor_new else R.string.smart_editor_edit)
    val canSave = name.isNotBlank()
    val conditions = remember(rules.toList()) { rules.map(RuleDraft::rule) }
    val limit = limitText.toIntOrNull()?.takeIf { it > 0 }
    val preview = remember(conditions, matchAll, limit) {
        SmartPlaylistDef(uid = "", name = "", rules = conditions, matchAll = matchAll, limit = limit)
    }
    val trackCount by key(preview, cloud) {
        produceState<Int?>(null) {
            delay(220L)
            value = withContext(Dispatchers.Default) {
                countSmartPlaylistTracks(preview, cloud)
            }
        }
    }

    GlassSheet(sheetTitle, dismiss, R.drawable.edit) {
        Column(Modifier.fillMaxWidth().imePadding().heightIn(max = 560.dp)) {
            Column(
                Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceSm),
                verticalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
            ) {
                AppTextField(
                    value = name,
                    onValueChange = { if (it.length <= 120) name = it },
                    label = { Text(stringResource(R.string.playlist_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                    EditorHeading(R.string.smart_rules_label)
                    if (rules.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                        GlassFilterChip(
                            selected = matchAll,
                            onClick = { matchAll = true },
                            label = { Text(stringResource(R.string.smart_match_all)) },
                        )
                        GlassFilterChip(
                            selected = !matchAll,
                            onClick = { matchAll = false },
                            label = { Text(stringResource(R.string.smart_match_any)) },
                        )
                    }
                    rules.forEachIndexed { index, draft ->
                        key(draft.key) {
                            RuleEditorRow(
                                rule = draft.rule,
                                canRemove = rules.size > 1,
                                onChange = { updated -> rules[index] = draft.copy(rule = updated) },
                                onRemove = { if (rules.size > 1) rules.removeAt(index) },
                            )
                        }
                    }
                    SecondaryButton(onClick = { rules.add(RuleDraft(nextRuleKey++, SmartRule.Genre())) }) {
                        Icon(painterResource(R.drawable.add), null, Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(stringResource(R.string.smart_add_rule))
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                    EditorHeading(R.string.smart_sort_label)
                    Box {
                        SecondaryButton(onClick = { sortMenu = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(sort.labelRes), Modifier.weight(1f))
                            Icon(painterResource(R.drawable.chevron_down), null, Modifier.size(18.dp))
                        }
                        MoreMenu(sortMenu, { sortMenu = false }) {
                            SmartSort.entries.forEach { option ->
                                ChoiceMenuItem(
                                    label = stringResource(option.labelRes),
                                    checked = option == sort,
                                    onClick = {
                                        sort = option
                                        sortMenu = false
                                    },
                                )
                            }
                        }
                    }
                }

                AppTextField(
                    value = limitText,
                    onValueChange = { next -> limitText = next.filter(Char::isDigit).take(4) },
                    label = { Text(stringResource(R.string.smart_limit_label)) },
                    placeholder = { Text(stringResource(R.string.smart_limit_none)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )

            }
            HorizontalDivider(Modifier.padding(horizontal = Dimens.spaceLg), color = palette.hairline)
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceSm),
                horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    trackCount?.let { stringResource(R.string.smart_preview_tracks, it) }
                        ?: stringResource(R.string.smart_preview_pending),
                    modifier = Modifier.padding(end = Dimens.spaceSm).semantics { liveRegion = LiveRegionMode.Polite },
                    style = Type.cap,
                    color = palette.secondary,
                )
                PrimaryButton(
                    enabled = canSave,
                    onClick = {
                        save(
                            preview.copy(uid = initial?.uid.orEmpty(), name = name.trim(), sort = sort),
                        )
                    },
                ) {
                    Text(stringResource(R.string.save))
                }
            }
        }
    }
}

@Composable
private fun EditorHeading(label: Int) {
    Text(stringResource(label), Modifier.semantics { heading() }, style = Type.body, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun RuleEditorRow(
    rule: SmartRule,
    canRemove: Boolean,
    onChange: (SmartRule) -> Unit,
    onRemove: () -> Unit,
) {
    val palette = LocalPalette.current
    var kindMenu by remember { mutableStateOf(false) }

    Box(Modifier.panel()) {
        Column(
            Modifier.fillMaxWidth().padding(Dimens.spaceSm),
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    SecondaryButton(onClick = { kindMenu = true }) {
                        Text(stringResource(rule.kind.labelRes), Modifier.weight(1f, fill = false))
                        Spacer(Modifier.width(4.dp))
                        Icon(painterResource(R.drawable.chevron_down), null, Modifier.size(16.dp))
                    }
                    MoreMenu(kindMenu, { kindMenu = false }) {
                        SmartRuleKind.entries.forEach { kind ->
                            ChoiceMenuItem(
                                label = stringResource(kind.labelRes),
                                checked = kind == rule.kind,
                                onClick = {
                                    if (kind != rule.kind) onChange(SmartRule.defaultFor(kind))
                                    kindMenu = false
                                },
                            )
                        }
                    }
                }
                if (canRemove) {
                    AppIconButton(onClick = onRemove) {
                        Icon(painterResource(R.drawable.remove_item), stringResource(R.string.smart_remove_rule),
                            Modifier.size(Dimens.icon), tint = palette.secondary)
                    }
                }
            }

            when (rule) {
                is SmartRule.Genre -> {
                    AppTextField(
                        value = rule.contains,
                        onValueChange = { onChange(rule.copy(contains = it.take(80))) },
                        placeholder = { Text(stringResource(R.string.smart_genre_placeholder)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                is SmartRule.Artist -> {
                    AppTextField(
                        value = rule.contains,
                        onValueChange = { onChange(rule.copy(contains = it.take(80))) },
                        placeholder = { Text(stringResource(R.string.smart_artist_placeholder)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                is SmartRule.YearRange -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                        AppTextField(
                            value = rule.from?.toString().orEmpty(),
                            onValueChange = { text ->
                                onChange(rule.copy(from = text.filter(Char::isDigit).take(4).toIntOrNull()))
                            },
                            label = { Text(stringResource(R.string.smart_year_from)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        AppTextField(
                            value = rule.to?.toString().orEmpty(),
                            onValueChange = { text ->
                                onChange(rule.copy(to = text.filter(Char::isDigit).take(4).toIntOrNull()))
                            },
                            label = { Text(stringResource(R.string.smart_year_to)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                is SmartRule.MinRating -> {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (stars in 1..5) {
                            GlassFilterChip(
                                selected = rule.stars == stars,
                                onClick = { onChange(SmartRule.MinRating(stars)) },
                                label = { Text(stringResource(R.string.smart_rating_option, stars)) },
                            )
                        }
                    }
                }
                is SmartRule.NotPlayedForDays -> {
                    AppTextField(
                        value = rule.days.toString(),
                        onValueChange = { text ->
                            onChange(SmartRule.NotPlayedForDays(text.filter(Char::isDigit).take(4).toIntOrNull() ?: 0))
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                is SmartRule.PlayedAtLeast -> {
                    AppTextField(
                        value = rule.count.toString(),
                        onValueChange = { text ->
                            onChange(SmartRule.PlayedAtLeast(text.filter(Char::isDigit).take(4).toIntOrNull() ?: 0))
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                is SmartRule.AddedWithinDays -> {
                    AppTextField(
                        value = rule.days.toString(),
                        onValueChange = { text ->
                            onChange(SmartRule.AddedWithinDays(text.filter(Char::isDigit).take(4).toIntOrNull() ?: 0))
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
