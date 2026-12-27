package app.zerodb.player

import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

private const val PROJECT = "https://ycqrkheponoxuyypmxau.supabase.co"
// Public client identifier from ZeroDB desktop. Authorization is enforced by RLS.
private const val PUBLIC_KEY = "sb_publishable_kaRelZ18zru8AghLMEKTWg_PGiAG96z"
private const val CALLBACK = "zerodb://auth-callback"

enum class Provider(val id: String) { Google("google"), GitHub("github") }

object Pkce {
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    fun verifier(): String = encoder.encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })

    fun challenge(verifier: String): String =
        encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))

    fun authorize(provider: Provider, verifier: String) = "$PROJECT/auth/v1/authorize".toHttpUrl()
        .newBuilder().addQueryParameter("provider", provider.id)
        .addQueryParameter("redirect_to", CALLBACK)
        .addQueryParameter("code_challenge", challenge(verifier))
        .addQueryParameter("code_challenge_method", "s256").build().toString()

    fun code(raw: String): String? = runCatching {
        val uri = URI(raw)
        if (uri.scheme != "zerodb" || uri.rawAuthority != "auth-callback" ||
            uri.rawPath !in listOf("", "/") || !uri.rawFragment.isNullOrEmpty()) return null
        val params = uri.rawQuery?.split('&') ?: return null
        if (params.any { it.startsWith("error") }) return null
        val encoded = params.singleOrNull { it.startsWith("code=") }?.substringAfter('=') ?: return null
        URLDecoder.decode(encoded, "UTF-8").takeIf { it.matches(Regex("[a-zA-Z0-9._~-]{1,2048}")) }
    }.getOrNull()
}

class Session(val access: String, val refresh: String, val expiry: Long,
              val userId: String, val email: String, val fallbackName: String,
              val signInProvider: String? = null)

data class Profile(val name: String, val avatarPath: String?)

class HttpFailure(val status: Int, val code: String?) : IOException()

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)
    ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

fun parseSession(body: String, now: Long, signInProvider: String? = null): Session {
    val data = Json.parseToJsonElement(body).jsonObject
    val user = data.getValue("user").jsonObject
    val meta = user["user_metadata"] as? JsonObject
    val appMeta = user["app_metadata"] as? JsonObject
    val email = user.text("email").orEmpty()
    val name = listOf("full_name", "name", "user_name", "preferred_username")
        .firstNotNullOfOrNull { meta?.text(it)?.trim() } ?: email.substringBefore('@')
    val expiry = data["expires_at"]?.jsonPrimitive?.longOrNull
        ?: (now + (data["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600))
    return Session(requireNotNull(data.text("access_token")), requireNotNull(data.text("refresh_token")),
        expiry, requireNotNull(user.text("id")), email, name, signInProvider ?: appMeta?.text("provider"))
}

fun parseProfile(body: String, session: Session): Profile {
    val rows = Json.parseToJsonElement(body).jsonArray
    require(rows.size <= 1)
    val profile = rows.firstOrNull()?.jsonObject
    val path = profile?.text("avatar_path")?.takeIf {
        it.substringBefore('/') == session.userId &&
            it.substringAfter('/', "").matches(Regex("[A-Za-z0-9_-]+[.](png|jpg|jpeg)", RegexOption.IGNORE_CASE))
    }
    return Profile(profile?.text("display_name")?.trim() ?: session.fallbackName, path)
}

class Supabase(private val client: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(8, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS)
    .followRedirects(false).retryOnConnectionFailure(false).build(),
    private val sockets: WebSocket.Factory = client) {

    internal fun request(path: String, access: String? = null, body: JsonObject? = null,
                         prefer: String? = null): ByteArray =
        send(path, access, body?.toString()?.toRequestBody("application/json".toMediaType()), prefer)

    private fun send(path: String, access: String?, body: RequestBody? = null, prefer: String? = null,
                     change: Request.Builder.() -> Unit = {}): ByteArray {
        val request = Request.Builder().url("$PROJECT/$path").header("apikey", PUBLIC_KEY)
        if (access != null) request.header("Authorization", "Bearer $access")
        if (prefer != null) request.header("Prefer", prefer)
        if (body != null) request.post(body)
        request.change()
        client.newCall(request.build()).execute().use { response ->
            val source = response.body.source()
            val limit = if (path.startsWith("rest/v1/sync_rows?")) 32L else 2L
            if (source.request(limit * 1024 * 1024 + 1)) throw IOException()
            val bytes = source.readByteArray()
            if (!response.isSuccessful) {
                val code = runCatching {
                    val json = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
                    json.text("error_code") ?: json.text("code")?.let {
                        if (it == "23514" && json.text("message")?.contains("kind") == true) "old_schema" else it
                    }
                }.getOrNull()
                throw HttpFailure(response.code, code)
            }
            return bytes
        }
    }

    private fun token(grant: String, fields: JsonObject, signInProvider: String?): Session {
        val bytes = request("auth/v1/token?grant_type=$grant", body = fields)
        return parseSession(bytes.decodeToString(), System.currentTimeMillis() / 1000, signInProvider)
    }

    fun password(email: String, password: String) = token("password", buildJsonObject {
        put("email", email.trim())
        put("password", password)
    }, "email")

    fun exchange(code: String, verifier: String, signInProvider: String?) = token("pkce", buildJsonObject {
        put("auth_code", code)
        put("code_verifier", verifier)
    }, signInProvider)

    fun refresh(refresh: String, signInProvider: String?) = token("refresh_token", buildJsonObject {
        put("refresh_token", refresh)
    }, signInProvider)

    fun profile(session: Session): Profile = parseProfile(
        request("rest/v1/profiles?select=display_name,avatar_path", session.access).decodeToString(), session)

    fun avatar(session: Session, profile: Profile) = profile.avatarPath?.let {
        request("storage/v1/object/authenticated/avatars/$it", session.access)
    }

    /** Writes one field of the own profile; the server takes the user from the token and keeps the other fields. */
    private fun saveProfile(session: Session, field: String, value: String?) {
        request("rest/v1/profiles?on_conflict=user_id", session.access, buildJsonObject { put(field, value) },
            prefer = "resolution=merge-duplicates,return=minimal")
    }

    /** An empty name brings back the one from the way of signing in. */
    internal fun saveName(session: Session, name: String) = saveProfile(session, "display_name", name)

    internal fun saveAvatarPath(session: Session, path: String?) = saveProfile(session, "avatar_path", path)

    internal fun uploadAvatar(session: Session, path: String, png: ByteArray) {
        send("storage/v1/object/avatars/$path", session.access, png.toRequestBody("image/png".toMediaType())) {
            header("x-upsert", "true")
        }
    }

    internal fun deleteAvatar(session: Session, path: String) {
        send("storage/v1/object/avatars/$path", session.access) { delete() }
    }

    internal fun realtime(listener: WebSocketListener): WebSocket = sockets.newWebSocket(
        Request.Builder().url("$PROJECT/realtime/v1/websocket?apikey=$PUBLIC_KEY&vsn=1.0.0").build(), listener)

    /** The server sets the time of the last visit itself. */
    internal fun registerDevice(session: Session, device: Device) {
        request("rest/v1/devices?on_conflict=user_id,id", session.access, buildJsonObject {
            put("id", device.id)
            put("name", device.name)
            put("platform", device.platform)
        }, prefer = "resolution=merge-duplicates,return=minimal")
    }

    fun logout(session: Session) {
        request("auth/v1/logout?scope=local", session.access, buildJsonObject {})
    }
}
