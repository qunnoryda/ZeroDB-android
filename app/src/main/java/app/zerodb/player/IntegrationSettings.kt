package app.zerodb.player

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import app.zerodb.player.ui.theme.Type
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

@Composable
internal fun ListenBrainzSettings() {
    val app = LocalContext.current.applicationContext as ZeroApplication
    val client = app.listenBrainz
    val scope = rememberCoroutineScope()
    var username by remember { mutableStateOf<String?>(null) }
    val key = remember { TextFieldState() }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(client) { username = client.username() }
    SettingsContent {
        SettingsRow(stringResource(R.string.listenbrainz_title), stringResource(R.string.listenbrainz_help)) {
            if (username == null) {
                AppSecureField(key, Modifier.fillMaxWidth(), enabled = !busy,
                    label = { Text(stringResource(R.string.listenbrainz_token)) })
            } else Text(stringResource(R.string.listenbrainz_user, username.orEmpty()))
            SecondaryButton(onClick = {
                busy = true
                error = false
                scope.launch {
                    try {
                        if (username == null) {
                            username = client.connect(key.text.toString().trim())
                            key.clearText()
                        } else {
                            client.disconnect()
                            username = null
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) { error = true }
                    finally { busy = false }
                }
            }, enabled = !busy && (username != null || key.text.isNotBlank())) {
                Text(stringResource(if (username == null) R.string.connect else R.string.listenbrainz_unlink))
            }
            if (error) Text(
                stringResource(R.string.listenbrainz_error),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
internal fun AndroidUpdateSettings(version: String, openLink: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableIntStateOf(0) }
    var update by remember { mutableStateOf<AndroidRelease?>(null) }
    SecondaryButton(onClick = {
        busy = true
        message = 0
        update = null
        scope.launch {
            try {
                update = runInterruptible(Dispatchers.IO) { checkAndroidUpdate(version) }
                if (update == null) message = R.string.android_update_current
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { message = R.string.android_update_error }
            finally { busy = false }
        }
    }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
        Icon(painterResource(R.drawable.refresh_artwork), null, Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(stringResource(R.string.android_update_check))
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (message != 0) Text(
        stringResource(message),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = Type.cap,
        color = if (message == R.string.android_update_error) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    update?.let { available ->
        SecondaryButton(onClick = { openLink(available.url) }, modifier = Modifier.fillMaxWidth().semantics {
            liveRegion = LiveRegionMode.Polite
        }) {
            Icon(painterResource(R.drawable.download), null, Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.android_update_download, available.version))
        }
    }
}
