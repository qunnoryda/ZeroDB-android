package app.zerodb.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type
import app.zerodb.player.ui.theme.entering

@Composable
internal fun EmptyState(icon: Int, title: Int, detail: Int? = null, modifier: Modifier = Modifier,
                        centered: Boolean = true, action: @Composable (() -> Unit)? = null) {
    val palette = LocalPalette.current
    val layout = if (centered) {
        // The parent already handles the keyboard. Leave scroll space only for the exposed dock.
        val density = LocalDensity.current
        val keyboard = with(density) { WindowInsets.ime.getBottom(density).toDp() }
        val inset = (LocalDockInset.current - keyboard).coerceAtLeast(0.dp)
        modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(top = LocalHeaderInset.current, bottom = inset)
    } else modifier.fillMaxWidth()
    Column(layout.entering(large = true).padding(Dimens.spaceLg),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Box(Modifier.size(80.dp).background(palette.glassCard, CircleShape)
            .border(1.dp, palette.rule, CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), null, Modifier.size(32.dp), tint = palette.secondary)
        }
        Spacer(Modifier.height(Dimens.spaceMd))
        Text(stringResource(title), style = Type.h3, color = palette.text, textAlign = TextAlign.Center)
        if (detail != null) {
            Spacer(Modifier.height(Dimens.spaceXs))
            Text(stringResource(detail), style = Type.body, color = palette.secondary,
                textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 320.dp))
        }
        if (action != null) {
            Spacer(Modifier.height(Dimens.spaceSm))
            action()
        }
    }
}
