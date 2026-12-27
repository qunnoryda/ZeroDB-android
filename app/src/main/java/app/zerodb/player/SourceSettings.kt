package app.zerodb.player

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.Type
import kotlinx.coroutines.*

internal enum class SourcePage(val label: Int) {
    Server(R.string.source_page_server),
    Profiles(R.string.source_page_profiles),
    Online(R.string.source_page_online),
}

private data class SourceMessage(val label: Int, val error: Boolean = false, val detail: String? = null)

private class ServerDraft {
    val address = mutableStateOf("")
    val name = mutableStateOf("")
    val id = mutableStateOf("home")
    val password = TextFieldState()
    var initialized = false
}

@Composable
internal fun SourceSettings(initialPage: SourcePage = SourcePage.Server) {
    val context = LocalContext.current
    val music = (context.applicationContext as ZeroApplication).music
    val focus = LocalFocusManager.current
    var page by rememberSaveable { mutableStateOf(initialPage) }
    var busy by remember { mutableStateOf(false) }
    val serverDraft = remember { ServerDraft() }
    val serverScroll = rememberScrollState()
    val profilesScroll = rememberScrollState()
    val onlineScroll = rememberScrollState()
    val scroll = when (page) {
        SourcePage.Server -> serverScroll
        SourcePage.Profiles -> profilesScroll
        SourcePage.Online -> onlineScroll
    }

    val state = rememberSaveableStateHolder()
    Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 600.dp).fillMaxSize()) {
            HeaderControls {
                PageSelector(SourcePage.entries.map { it.label }, page.ordinal,
                    Modifier.padding(horizontal = Dimens.screenInset, vertical = Dimens.spaceXs), enabled = !busy) {
                    if (page.ordinal != it) {
                        focus.clearFocus()
                        page = SourcePage.entries[it]
                    }
                }
            }
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)
                    .padding(top = LocalHeaderInset.current).padding(start = Dimens.screenInset, end = Dimens.screenInset,
                        top = Dimens.spaceXs, bottom = Dimens.screenInset),
                verticalArrangement = Arrangement.spacedBy(Dimens.spaceLg),
            ) {
                state.SaveableStateProvider(page.name) {
                    when (page) {
                        SourcePage.Server -> ServerSettings(music, serverDraft, busy) { busy = it }
                        SourcePage.Profiles -> SettingsSection(R.string.playlist_profile_settings) {
                            PlaylistProfileSetting(music, PlaylistSource.YouTube, R.string.youtube_profile_help)
                            PlaylistProfileSetting(music, PlaylistSource.SoundCloud, R.string.soundcloud_profile_help)
                        }
                        SourcePage.Online -> OnlineSourceSettings(music, busy) { busy = it }
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerSettings(music: OnlineMusic, draft: ServerDraft, busy: Boolean, setBusy: (Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var address by draft.address
    var name by draft.name
    var id by draft.id
    val password = draft.password
    var connected by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<SourceMessage?>(null) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(music) {
        try {
            val server = withContext(Dispatchers.IO) { music.server() }
            connected = server != null
            if (server != null && !draft.initialized) {
                address = server.address
                name = server.username
                id = server.id
            }
            draft.initialized = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message = SourceMessage(R.string.server_error, error = true)
        } finally {
            loading = false
        }
    }

    fun run(block: suspend () -> SourceMessage) {
        if (busy) return
        setBusy(true)
        message = null
        scope.launch {
            try {
                message = block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = SourceMessage(R.string.server_error, error = true)
            } finally { setBusy(false) }
        }
    }
    fun connect() {
        val server = runCatching {
            MusicServer(address.trim(), name.trim(), password.text.toString(), id.trim())
        }.getOrNull()
        if (server == null) {
            message = SourceMessage(R.string.server_invalid, error = true)
            return
        }
        run {
            withContext(Dispatchers.IO) { music.configure(server) }
            password.clearText()
            connected = true
            SourceMessage(R.string.connected)
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { connect() }
    val editable = !busy && !loading
    SettingsSection(R.string.navidrome) {
        SettingsRow(stringResource(R.string.server_settings_title), stringResource(R.string.server_help)) {
            AppTextField(address, { address = it }, Modifier.fillMaxWidth(), enabled = editable, singleLine = true,
                label = { Text(stringResource(R.string.server_url)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            AppTextField(name, { name = it }, Modifier.fillMaxWidth(), enabled = editable, singleLine = true,
                label = { Text(stringResource(R.string.server_user)) })
            AppSecureField(password, Modifier.fillMaxWidth(), enabled = editable,
                label = { Text(stringResource(R.string.password)) })
            AppTextField(id, { id = it }, Modifier.fillMaxWidth(), enabled = editable, singleLine = true,
                label = { Text(stringResource(R.string.server_id)) })
            SourceFeedback(message ?: if (connected) SourceMessage(R.string.connected) else null, busy || loading)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                PrimaryButton(onClick = {
                    focus.clearFocus()
                    if (Build.VERSION.SDK_INT >= 37 &&
                        context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED)
                        permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                    else connect()
                }, enabled = editable && address.isNotBlank() && name.isNotBlank() && password.text.isNotEmpty()) {
                    Text(stringResource(R.string.connect))
                }
                if (connected) QuietButton(onClick = {
                    run {
                        withContext(Dispatchers.IO) { music.configure(null) }
                        connected = false
                        address = ""
                        name = ""
                        password.clearText()
                        SourceMessage(R.string.disconnected)
                    }
                }, enabled = editable) { Text(stringResource(R.string.disconnect)) }
            }
        }
    }
}

@Composable
private fun OnlineSourceSettings(music: OnlineMusic, busy: Boolean, setBusy: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<SourceMessage?>(null) }
    var savedJamendoId by remember(music) { mutableStateOf(music.jamendoClientId()) }
    var jamendoId by rememberSaveable { mutableStateOf(savedJamendoId) }
    var jamendoMessage by remember { mutableStateOf<SourceMessage?>(null) }
    SettingsSection(R.string.jamendo) {
        SettingsRow(stringResource(R.string.jamendo_client_id), stringResource(R.string.jamendo_help)) {
            AppTextField(jamendoId, {
                jamendoId = it.take(80)
                jamendoMessage = null
            }, Modifier.fillMaxWidth(), isError = jamendoMessage?.error == true,
                singleLine = true, label = { Text(stringResource(R.string.jamendo_client_id)) })
            SourceFeedback(jamendoMessage)
            SecondaryButton(onClick = {
                val candidate = jamendoId.trim()
                if (candidate.isEmpty() || jamendoClientIdPattern.matches(candidate)) {
                    savedJamendoId = candidate
                    jamendoId = candidate
                    music.setJamendoClientId(candidate)
                    jamendoMessage = SourceMessage(R.string.source_changes_saved)
                } else jamendoMessage = SourceMessage(R.string.source_bad_client_id, error = true)
            }, enabled = jamendoId.trim() != savedJamendoId) {
                Text(stringResource(R.string.save))
            }
        }
    }
    SettingsSection(R.string.source_tools) {
        SettingsRow(stringResource(R.string.source_extractor), stringResource(R.string.update_hint)) {
            SourceFeedback(message, busy)
            SecondaryButton(onClick = {
                setBusy(true)
                message = null
                scope.launch {
                    try {
                        val version = withContext(Dispatchers.IO) { music.update() }
                        message = SourceMessage(R.string.updated_extractor, detail = version)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        message = SourceMessage(R.string.update_error, error = true)
                    } finally {
                        setBusy(false)
                    }
                }
            }, enabled = !busy) { Text(stringResource(R.string.update_extractor)) }
        }
        Text(stringResource(R.string.network_notice), style = Type.cap,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PlaylistProfileSetting(music: OnlineMusic, source: PlaylistSource, help: Int) {
    var saved by remember(music, source) { mutableStateOf(music.playlistProfile(source)) }
    var value by rememberSaveable(source) { mutableStateOf(saved) }
    var feedback by remember { mutableStateOf<SourceMessage?>(null) }
    val profile = source.profileUrl(value)
    SettingsRow(source.label, stringResource(help)) {
        AppTextField(value, {
            value = it.take(2048)
            feedback = null
        }, Modifier.fillMaxWidth(), singleLine = true,
            isError = feedback?.error == true,
            label = { Text(stringResource(R.string.playlist_profile_url)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        SourceFeedback(feedback)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
            SecondaryButton(onClick = {
                if (profile != null) {
                    music.setPlaylistProfile(source, profile)
                    saved = profile
                    value = profile
                    feedback = SourceMessage(R.string.source_changes_saved)
                } else {
                    feedback = SourceMessage(R.string.source_bad_profile_url, error = true)
                }
            }, enabled = value.isNotBlank() && (if (profile == null) value.trim() != saved else profile != saved)) {
                Text(stringResource(R.string.save))
            }
            if (saved.isNotEmpty()) QuietButton(onClick = {
                music.setPlaylistProfile(source, "")
                saved = ""
                value = ""
                feedback = SourceMessage(R.string.source_changes_saved)
            }) { Text(stringResource(R.string.playlist_profile_remove)) }
        }
    }
}

@Composable
private fun SourceFeedback(message: SourceMessage?, busy: Boolean = false) {
    if (busy) {
        LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = Dimens.spaceXs))
    } else if (message != null) {
        val colors = MaterialTheme.colorScheme
        Text(
            if (message.detail == null) stringResource(message.label) else stringResource(message.label, message.detail),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = Type.cap,
            color = if (message.error) colors.error else colors.primary,
        )
    }
}
