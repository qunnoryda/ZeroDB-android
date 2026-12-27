package app.zerodb.player

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type

@Composable
internal fun ActionMenuItem(
    label: String,
    @DrawableRes icon: Int,
    padding: PaddingValues = PaddingValues(horizontal = Dimens.spaceMd),
    enabled: Boolean = true,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val labelColor = if (destructive) palette.error else palette.text
    val background = if (destructive) palette.error.copy(alpha = .12f) else palette.glassSelected
    DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = {
            IconBadge(icon, Dimens.spaceXl, LocalContentColor.current, background)
        },
        onClick = tap(onClick),
        enabled = enabled,
        contentPadding = padding,
        colors = MenuDefaults.itemColors(
            textColor = labelColor,
            leadingIconColor = if (destructive) labelColor else palette.accent,
        ),
    )
}

@Composable
internal fun MenuDivider(padding: PaddingValues = PaddingValues(horizontal = Dimens.spaceMd)) {
    HorizontalDivider(Modifier.padding(padding), color = LocalPalette.current.hairline)
}

@Composable
internal fun ChoiceMenuItem(label: String, checked: Boolean, onClick: () -> Unit) {
    val palette = LocalPalette.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceXs)
            .clip(RoundedCornerShape(Dimens.radiusMedium))
            .background(if (checked) palette.glassSelected else Color.Transparent)
            .selectable(checked, role = Role.RadioButton, onClick = tap(onClick))
            .heightIn(min = Dimens.touchTarget).padding(horizontal = Dimens.spaceSm, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), color = palette.text,
            style = if (checked) MaterialTheme.typography.titleMedium else Type.body)
        Box(Modifier.size(Dimens.icon)) {
            if (checked) Icon(painterResource(R.drawable.check), null, tint = palette.accent)
        }
    }
}
