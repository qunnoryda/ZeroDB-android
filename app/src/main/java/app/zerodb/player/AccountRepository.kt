package app.zerodb.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException

class InvalidCallback : Exception()
class SessionExpired : Exception()

internal data class LocalAccount(val userId: String, val signInProvider: String?)

class AccountRepository(
    private val api: Supabase,
    private val refreshToken: Secrets,
    private val pending: Secrets,
    private val offlineOwner: Secrets? = null,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private var current: Session? = null
    private val signInCount = MutableStateFlow(0)
    /** Changes on every sign-in and sign-out, but not when a token is renewed. */
    val signIns: StateFlow<Int> = signInCount.asStateFlow()

    fun authorize(provider: Provider): String {
        val verifier = Pkce.verifier()
        pending.write("${now()}:$verifier:${provider.id}")
        return Pkce.authorize(provider, verifier)
    }

    @Synchronized fun callback(raw: String): Session {
        val code = Pkce.code(raw) ?: throw InvalidCallback()
        val attempt = pending.read() ?: throw InvalidCallback()
        pending.clear()
        val started = attempt.substringBefore(':').toLongOrNull() ?: throw InvalidCallback()
        if (now() - started !in 0..900) throw InvalidCallback()
        val details = attempt.substringAfter(':')
        return save(api.exchange(code, details.substringBefore(':'), details.substringAfter(':', "").ifEmpty { null }))
            .also { signInCount.update { it + 1 } }
    }

    @Synchronized fun login(email: String, password: String): Session {
        pending.clear()
        return save(api.password(email, password)).also { signInCount.update { it + 1 } }
    }

    private fun save(session: Session): Session {
        refreshToken.write(session.refresh)
        current = session
        // A failed auxiliary write must never lose a rotated refresh token.
        try {
            offlineOwner?.write("${binding(session.refresh)}:${session.userId}:${session.signInProvider.orEmpty()}")
        } catch (_: Exception) {
            // Without a matching binding, the next cold start will require the network.
        }
        return session
    }

    private fun binding(token: String) =
        java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).hex()

    @Synchronized internal fun localAccount(): LocalAccount? {
        val token = refreshToken.read() ?: return null
        return localAccount(token)
    }

    private fun localAccount(token: String): LocalAccount? {
        val entry = offlineOwner?.read() ?: return null
        val details = entry.substringAfter(':', "")
        val userId = details.substringBefore(':')
        if (userId.isBlank() || entry.substringBefore(':') != binding(token)) return null
        return LocalAccount(userId, details.substringAfter(':', "").ifEmpty { null })
    }

    @Synchronized fun invalidate(user: String) {
        if (current?.userId == user) current = null
    }

    @Synchronized fun restore(): Session? {
        current?.takeIf { it.expiry > now() + 30 }?.let { return it }
        val refresh = try {
            refreshToken.read()
        } catch (_: javax.crypto.AEADBadTagException) {
            refreshToken.clear()
            signInCount.update { it + 1 }
            throw SessionExpired()
        } ?: return null
        return try {
            val provider = runCatching { localAccount(refresh)?.signInProvider }.getOrNull()
            save(api.refresh(refresh, provider))
        } catch (e: HttpFailure) {
            if (e.code in setOf("refresh_token_not_found", "refresh_token_already_used", "session_not_found",
                    "session_expired", "user_not_found") || e.status == 400 && e.code == null) {
                refreshToken.clear()
                current = null
                signInCount.update { it + 1 }
                throw SessionExpired()
            }
            throw e
        }
    }

    fun profile(session: Session) = api.profile(session)
    fun avatar(session: Session, profile: Profile) = api.avatar(session, profile)

    /** Returns the name to show. */
    internal fun rename(session: Session, name: String): String {
        val trimmed = name.trim()
        api.saveName(session, trimmed)
        return trimmed.ifEmpty { session.fallbackName }
    }

    /** Puts a new picture into the profile, or none. The old file goes last: until then the profile still points at it. */
    internal fun changeAvatar(session: Session, png: ByteArray?) {
        // Another device may have changed the picture since this one loaded it.
        val old = api.profile(session).avatarPath
        val path = png?.let { "${session.userId}/avatar-${now()}.png" }
        if (path != null) api.uploadAvatar(session, path, png)
        api.saveAvatarPath(session, path)
        if (old != null && old != path) try {
            api.deleteAvatar(session, old)
        } catch (_: IOException) {
            // The profile is already right, only an unused file stays in the storage.
        }
    }

    @Synchronized fun logout(): Boolean {
        val session = runCatching { restore() }.getOrNull()
        current = null
        refreshToken.clear()
        offlineOwner?.clear()
        pending.clear()
        signInCount.update { it + 1 }
        return session != null && runCatching { api.logout(session) }.isSuccess
    }
}
