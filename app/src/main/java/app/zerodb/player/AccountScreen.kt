package app.zerodb.player

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Type
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.entering
import androidx.core.net.toUri

@Composable
internal fun AccountScreen(account: AccountViewModel, playback: Playback?, rootRequest: Int) {
    val context = LocalContext.current
    LaunchedEffect(account) {
        account.open()
        account.launches.collect { url ->
            try {
                CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, url.toUri())
            } catch (_: ActivityNotFoundException) {
                account.browserUnavailable()
            }
        }
    }
    val status: @Composable () -> Unit = {
        if (account.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (account.message != 0) {
            Text(stringResource(account.message), Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
        }
    }
    if (account.signedIn) {
        ProfileScreen(account, playback, rootRequest, status)
        return
    }
    val bottomInset = maxOf(LocalDockInset.current, WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding())
    Box(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState())
        .padding(start = Dimens.screenInset, end = Dimens.screenInset, top = Dimens.spaceXs + LocalHeaderInset.current,
            bottom = Dimens.screenInset + bottomInset),
        contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 440.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceMd)) {
            status()
            LoginForm(account)
            if (account.message == R.string.connection_failed) {
                QuietButton(onClick = account::refresh, enabled = !account.busy) {
                    Text(stringResource(R.string.retry))
                }
            }
        }
    }
}

/** Signs out of the account from the header of the profile, after a question. */
@Composable
internal fun LogoutButton(account: AccountViewModel) {
    var confirmLogout by rememberSaveable { mutableStateOf(false) }
    HeaderButton(R.drawable.logout, R.string.logout) { if (!account.busy) confirmLogout = true }
    if (confirmLogout) GlassDialog(
        onDismissRequest = { confirmLogout = false },
        title = { Text(stringResource(R.string.confirm_logout)) },
        confirmButton = { confirm ->
            DialogAction(stringResource(R.string.logout_confirm), destructive = true) { confirm(account::logout) }
        },
    )
}

@Composable
internal fun ProfileAvatar(account: AccountViewModel, size: Dp) {
    val palette = LocalPalette.current
    Box(Modifier.size(size).clip(CircleShape).background(palette.glassSelected)
        .border(1.dp, palette.hairline, CircleShape), contentAlignment = Alignment.Center) {
        val photo = account.avatar
        val initial = account.name.trim().ifEmpty { account.email }.take(1).uppercase()
        when {
            photo != null -> Image(photo.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            initial.isNotEmpty() -> Text(initial, Modifier.clearAndSetSemantics {}, style = if (size < 48.dp) Type.h3 else Type.h1,
                color = palette.accent)
            else -> Icon(painterResource(R.drawable.artist), null, Modifier.size(size * .41f), tint = palette.accent)
        }
    }
}

/** The avatar of the profile page: a tap picks another picture, or opens the choices when there is one already. */
@Composable
internal fun EditableAvatar(account: AccountViewModel, size: Dp) {
    val palette = LocalPalette.current
    var choosing by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { picture ->
        if (picture != null) account.setAvatar(picture)
    }
    val pick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
    val label = stringResource(R.string.avatar_change)
    Box {
        Box(Modifier.clip(CircleShape).clickable(enabled = !account.busy, role = Role.Button,
            onClick = tap { if (account.avatar == null) pick() else choosing = true })
            .semantics { contentDescription = label }) { ProfileAvatar(account, size) }
        Box(Modifier.align(Alignment.BottomEnd).size(Dimens.spaceXl).clip(CircleShape).background(palette.accent),
            contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.edit), null, Modifier.size(16.dp), tint = palette.canvas)
        }
        MoreMenu(choosing, { choosing = false }) {
            ActionMenuItem(stringResource(R.string.avatar_pick), R.drawable.edit) {
                choosing = false
                pick()
            }
            ActionMenuItem(stringResource(R.string.avatar_remove), R.drawable.delete, destructive = true) {
                choosing = false
                account.removeAvatar()
            }
        }
    }
}

/** The database takes no longer names. */
private const val NAME_LIMIT = 64

@Composable
private fun NicknameDialog(account: AccountViewModel, dismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf(account.name.take(NAME_LIMIT)) }
    GlassDialog(onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.profile_rename)) },
        text = {
            AppTextField(name, { if (it.length <= NAME_LIMIT) name = it }, singleLine = true,
                label = { Text(stringResource(R.string.profile_name)) },
                supportingText = { Text(stringResource(R.string.profile_name_hint)) })
        },
        confirmButton = { confirm ->
            DialogAction(stringResource(R.string.save)) { confirm { account.rename(name) } }
        })
}

@Composable
internal fun ProfileIdentity(account: AccountViewModel) {
    Column( horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        var renaming by rememberSaveable { mutableStateOf(false) }
        Row(Modifier.clip(RoundedCornerShape(Dimens.radiusMedium))
            .clickable(enabled = !account.busy, onClickLabel = stringResource(R.string.profile_rename), role = Role.Button,
                onClick = tap { renaming = true })
            .heightIn(min = Dimens.touchTarget).padding(horizontal = Dimens.spaceSm),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
            // As wide as the icon, so the name itself stays in the middle.
            Spacer(Modifier.width(Dimens.icon))
            Text(account.name.ifBlank { stringResource(R.string.signed_in) },
                Modifier.weight(1f, fill = false).semantics { heading() }, style = Type.h1, textAlign = TextAlign.Center)
            Icon(painterResource(R.drawable.edit), null, Modifier.size(Dimens.icon), tint = LocalPalette.current.secondary)
        }
        if (renaming) NicknameDialog(account) { renaming = false }
        val (label, icon) = when (account.signInProvider) {
            Provider.Google.id -> R.string.signed_in_google to R.drawable.brand_google
            Provider.GitHub.id -> R.string.signed_in_github to R.drawable.brand_github
            "email" -> R.string.signed_in_email to R.drawable.mail
            else -> R.string.sign_in_method_unknown to R.drawable.artist
        }
        val tint = LocalPalette.current.secondary
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
            Icon(painterResource(icon), null, Modifier.size(18.dp), tint = tint)
            Text(stringResource(label), style = Type.body, color = tint)
        }
    }
}

@Composable
private fun LoginForm(account: AccountViewModel) {
    var email by remember { mutableStateOf("") }
    val password = remember { TextFieldState() }
    val focus = LocalFocusManager.current
    val enabled = !account.busy && email.isNotBlank() && password.text.isNotEmpty()
    fun submit() {
        if (!enabled) return
        focus.clearFocus()
        account.login(email, password.text.toString())
        password.clearText()
    }
    val palette = LocalPalette.current
    Column(Modifier.fillMaxWidth().entering(large = true).padding(top = Dimens.spaceMd),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
        Box(Modifier.size(64.dp).clip(RoundedCornerShape(Dimens.radiusLarge)).background(palette.surface)
            .border(1.dp, palette.hairline, RoundedCornerShape(Dimens.radiusLarge)),
            contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.zerodb), null, Modifier.size(40.dp), tint = androidx.compose.ui.graphics.Color.Unspecified)
        }
        Text(stringResource(R.string.login), style = Type.h1, color = palette.text)
        Text(stringResource(R.string.login_hint), style = Type.body, color = palette.secondary, textAlign = TextAlign.Center)
    }
    Box(Modifier.fillMaxWidth().entering(index = 1).panel()) {
        Column(Modifier.padding(Dimens.spaceMd), verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
            AppTextField(email, { email = it }, Modifier.fillMaxWidth(), singleLine = true,
                enabled = !account.busy, label = { Text(stringResource(R.string.email)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next))
            AppSecureField(password, Modifier.fillMaxWidth(),
                enabled = !account.busy, label = { Text(stringResource(R.string.password)) },
                imeAction = ImeAction.Done, onKeyboardAction = { submit() })
            PrimaryButton(onClick = { submit() }, enabled = enabled,
                modifier = Modifier.fillMaxWidth().heightIn(min = Dimens.touchTarget)) {
                Text(stringResource(R.string.login))
            }
            HorizontalDivider(Modifier.padding(vertical = Dimens.spaceXs), color = palette.hairline)
            val fontScale = LocalDensity.current.fontScale
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
                    verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
                    maxItemsInEachRow = if (maxWidth >= 260.dp * fontScale) 2 else 1,
                ) {
                    Provider.entries.forEach { provider ->
                        val google = provider == Provider.Google
                        val action = stringResource(if (google) R.string.google else R.string.github)
                        SecondaryButton(onClick = {
                            password.clearText()
                            focus.clearFocus()
                            account.authorize(provider)
                        }, enabled = !account.busy, modifier = Modifier.weight(1f).heightIn(min = Dimens.touchTarget)
                            .semantics { contentDescription = action }) {
                            Icon(painterResource(if (google) R.drawable.brand_google else R.drawable.brand_github),
                                null, Modifier.size(16.dp))
                            Spacer(Modifier.width(Dimens.spaceXs))
                            Text(stringResource(if (google) R.string.google_name else R.string.github_name))
                        }
                    }
                }
            }
        }
    }
}
