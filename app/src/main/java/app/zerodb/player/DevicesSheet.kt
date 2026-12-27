package app.zerodb.player

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type

/** Devices of the account that are online now. */
@Composable
internal fun DevicesSheet(openAccount: () -> Unit, dismiss: () -> Unit) {
    val link = (LocalContext.current.applicationContext as ZeroApplication).devices
    val devices = link.devices
    DisposableEffect(link) {
        link.listOpen = true
        onDispose {
            link.listOpen = false
            link.forgetFailure()
        }
    }
    val note = when (link.state) {
        LinkState.SignedOut -> R.string.devices_sign_in
        LinkState.NotSetUp -> R.string.devices_not_set_up
        LinkState.Connecting -> R.string.devices_connecting
        LinkState.Online -> when (devices.size) {
            0 -> R.string.devices_connecting
            1 -> R.string.devices_alone
            else -> null
        }
    }
    GlassSheet(stringResource(R.string.devices), dismiss, R.drawable.devices) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceSm),
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
            devices.forEach { device ->
                key(device.id) { DeviceRow(link, device) }
            }
            if (note != null) Text(stringResource(note), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = Type.body, color = LocalPalette.current.secondary)
            when (link.state) {
                LinkState.SignedOut -> PrimaryButton(onClick = {
                    dismiss()
                    openAccount()
                }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.login)) }
                LinkState.NotSetUp -> SecondaryButton(onClick = link::retry, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.retry))
                }
                else -> {}
            }
        }
    }
}

/** Tells that the music could not be moved while the list of devices is closed. */
@Composable
internal fun TransferNotice() {
    val context = LocalContext.current
    val link = (context.applicationContext as ZeroApplication).devices
    val failure = link.failure?.takeUnless { it.told || link.listOpen } ?: return
    val text = failure.text()
    LifecycleStartEffect(failure) {
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        link.failureTold()
        onStopOrDispose {}
    }
}

@Composable
private fun TransferFailure.text() =
    if (here) stringResource(R.string.devices_unavailable) else stringResource(R.string.devices_silent, device.title())

/** What to call this device on screen. */
@Composable
internal fun Device.title() = name.ifEmpty { stringResource(R.string.devices_unnamed) }

internal val Device.icon get() = when (platform) {
    "windows" -> R.drawable.monitor
    "android" -> R.drawable.smartphone
    else -> R.drawable.devices
}

@Composable
private fun DeviceRow(link: DeviceLink, device: Device) {
    val palette = LocalPalette.current
    val own = device.id == link.me?.id
    val active = device.id == link.active
    val transfer = link.transfer
    val failure = link.failure?.takeIf { it.device.id == device.id }
    val kind = stringResource(if (own) R.string.devices_this else R.string.devices_online)
    val note = when {
        transfer?.device == device.id -> stringResource(R.string.devices_moving)
        failure != null -> failure.text()
        link.active == null || active -> kind
        own -> "$kind · ${stringResource(R.string.devices_continue)}"
        else -> stringResource(R.string.devices_continue)
    }
    // The active device takes back what is on its way here.
    val enabled = if (active) transfer?.device == link.me?.id && transfer != null
        else link.active != null && transfer?.device != device.id
    val press = if (enabled) Modifier.clip(RoundedCornerShape(Dimens.radiusMedium))
        .clickable(role = Role.Button, onClick = tap { link.moveTo(device.id) }) else Modifier
    Row(Modifier.fillMaxWidth().then(press).heightIn(min = 48.dp)
        .semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
        IconBadge(device.icon, tint = if (active) palette.accent else palette.text)
        Column(Modifier.weight(1f)) {
            Text(device.title(), style = Type.body, fontWeight = FontWeight.SemiBold,
                color = if (active) palette.accent else palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(note, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = Type.cap, color = palette.secondary)
        }
        if (active) Icon(painterResource(R.drawable.equalizer), stringResource(R.string.devices_active),
            Modifier.size(Dimens.icon), tint = palette.accent)
    }
}

/** "Playing on: ..." under the track of another device. A tap opens the devices. */
@Composable
internal fun PlayingOn(device: Device, modifier: Modifier = Modifier, open: () -> Unit) {
    val accent = LocalPalette.current.accent
    Row(Modifier.clickable(role = Role.Button, onClickLabel = stringResource(R.string.devices), onClick = tap(open)).then(modifier),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
        Icon(painterResource(device.icon), null, Modifier.size(16.dp), tint = accent)
        Text(stringResource(R.string.devices_playing_on, device.title()), style = Type.cap, color = accent,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun RemoteVolume(deck: RemoteDeck, modifier: Modifier = Modifier) {
    val label = stringResource(R.string.devices_volume)
    var preview by remember(deck) { mutableStateOf<Float?>(null) }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
        Icon(painterResource(R.drawable.speaker), null, Modifier.size(Dimens.icon), tint = LocalPalette.current.secondary)
        GlassSlider(
            value = preview ?: deck.volume,
            onValueChange = {
                preview = it
                deck.setVolume(it)
            },
            onValueChangeFinished = { preview = null },
            modifier = Modifier.weight(1f).semantics { contentDescription = label },
        )
    }
}
