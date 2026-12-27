package app.zerodb.player

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.*
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import java.io.IOException
import java.security.GeneralSecurityException

class AccountViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = (application as ZeroApplication).account
    val collection = (application as ZeroApplication).collection

    var busy by mutableStateOf(false)
        private set
    var message by mutableIntStateOf(0)
        private set
    var signedIn by mutableStateOf(false)
        private set
    var email by mutableStateOf("")
        private set
    var signInProvider by mutableStateOf<String?>(null)
        private set
    var name by mutableStateOf("")
        private set
    private val nicknames = application.getSharedPreferences("nickname", Context.MODE_PRIVATE)
    /** Profile name for the greeting. Remembered, so it is there at once and without a network. */
    var nickname by mutableStateOf(nicknames.getString("name", null))
        private set
    var avatar by mutableStateOf<Bitmap?>(null)
        private set
    /** The last built profile and what it was built from: the page is there at once when it opens again. */
    internal var profile: Pair<List<Any?>, ProfileData>? = null
    private var loaded = false
    private val browser = Channel<String>(Channel.CONFLATED)
    val launches = browser.receiveAsFlow()

    fun open() {
        if (!loaded) refresh()
    }

    fun browserUnavailable() { message = R.string.browser_error }

    fun authorize(provider: Provider) = runAction {
        val url = withContext(Dispatchers.IO) { repository.authorize(provider) }
        browser.send(url)
    }

    fun callback(raw: String) = runAction {
        loaded = true
        show(withContext(Dispatchers.IO) { repository.callback(raw) })
    }

    fun login(address: String, password: String) = runAction {
        show(withContext(Dispatchers.IO) { repository.login(address, password) })
    }

    fun refresh() = runAction {
        val session = try {
            withContext(Dispatchers.IO) { repository.restore() }
        } catch (failure: IOException) {
            if (failure is HttpFailure && failure.status < 500) throw failure
            val local = withContext(Dispatchers.IO) { repository.localAccount() } ?: throw failure
            collection.attach(local.userId)
            signInProvider = local.signInProvider
            signedIn = true
            if (name.isBlank()) name = getApplication<Application>().getString(R.string.local_account)
            message = R.string.local_account
            return@runAction
        }
        loaded = true
        if (session != null) show(session) else reset()
    }

    fun logout() = runAction {
        collection.attach(null)
        val revoked = withContext(Dispatchers.IO) { repository.logout() }
        reset()
        if (!revoked) message = R.string.local_only
    }

    fun rename(value: String) = change { session ->
        val shown = withContext(Dispatchers.IO) { repository.rename(session, value) }
        name = shown
        rememberNickname(session.userId, shown)
    }

    fun setAvatar(picture: Uri) {
        viewModelScope.launch {
            // The picker may have outlived the app: then the account is still being restored.
            snapshotFlow { busy }.first { !it }
            change { session ->
                val png = withContext(Dispatchers.IO) { avatarPng(getApplication<Application>().contentResolver, picture) }
                if (png == null) {
                    message = R.string.avatar_unreadable
                    return@change
                }
                avatar = withContext(Dispatchers.IO) {
                    repository.changeAvatar(session, png)
                    decodeSampledBitmap(png, AVATAR_SIDE)
                }
            }
        }
    }

    fun removeAvatar() = change { session ->
        withContext(Dispatchers.IO) { repository.changeAvatar(session, null) }
        avatar = null
    }

    /** A change of the profile. The screen shows it only after the server has it. */
    private fun change(block: suspend (Session) -> Unit) = runAction {
        val session = withContext(Dispatchers.IO) { repository.restore() } ?: return@runAction reset()
        try {
            block(session)
        } catch (_: HttpFailure) {
            message = R.string.profile_not_saved
        }
    }

    private fun reset() {
        collection.attach(null)
        signedIn = false
        avatar = null
        name = ""
        rememberNickname(null, null)
        email = ""
        signInProvider = null
    }

    private fun rememberNickname(user: String?, value: String?) {
        nickname = value
        nicknames.edit { putString("user", user).putString("name", value) }
    }

    private suspend fun show(session: Session) {
        collection.attach(session.userId)
        signedIn = true
        loaded = true
        email = session.email
        signInProvider = session.signInProvider
        name = session.fallbackName
        if (nicknames.getString("user", null) != session.userId) nickname = null
        avatar = null
        val profile = try {
            withContext(Dispatchers.IO) { repository.profile(session) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message = R.string.profile_failed
            if (nickname == null) nickname = session.fallbackName
            return
        }
        name = profile.name
        rememberNickname(session.userId, profile.name)
        if (profile.avatarPath == null) return
        try {
            avatar = withContext(Dispatchers.IO) {
                val data = checkNotNull(repository.avatar(session, profile))
                checkNotNull(decodeSampledBitmap(data, 512))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message = R.string.avatar_failed
        }
    }

    // Only one operation may rotate a refresh token at a time.
    private fun runAction(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = 0
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = when (e) {
                    is InvalidCallback -> R.string.callback_error
                    is SessionExpired -> { reset(); R.string.session_expired }
                    is HttpFailure -> when {
                        e.status == 429 -> R.string.too_many
                        e.code == "email_not_confirmed" -> R.string.email_unconfirmed
                        e.code == "invalid_credentials" -> R.string.login_invalid
                        else -> R.string.login_failed
                    }
                    is GeneralSecurityException -> R.string.vault_error
                    is IOException -> R.string.connection_failed
                    else -> R.string.login_failed
                }
            } finally {
                busy = false
            }
        }
    }
}
