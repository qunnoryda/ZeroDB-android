package app.zerodb.player

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

internal fun qualifiesForListenBrainz(duration: Long, listened: Long) =
    duration >= 30_000 && listened >= minOf(duration / 2, 240_000)

internal fun listenBrainzPayload(track: Track, start: Long) = buildJsonObject {
    put("listened_at", start / 1000)
    putJsonObject("track_metadata") {
        put("track_name", track.title)
        put("artist_name", track.artist)
        if (track.album.isNotBlank()) put("release_name", track.album)
        putJsonObject("additional_info") {
            put("media_player", "ZeroDB")
            put("submission_client", "ZeroDB Android")
            if (track.duration > 0) put("duration_ms", track.duration)
            if (track.isrc.isNotBlank()) put("isrc", track.isrc)
        }
    }
}

internal class ListenBrainz(context: Context) {
    private val token = AccountVault(context, "listenbrainz")
    private val prefs = context.getSharedPreferences("listenbrainz_queue", Context.MODE_PRIVATE)
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var sendJob: Job? = null
    private val endpoint = "https://api.listenbrainz.org/1/".toHttpUrl()

    init { scope.launch { schedule() } }

    suspend fun username(): String? = withContext(dispatcher) { prefs.getString("username", null) }

    suspend fun connect(key: String): String = withContext(dispatcher) {
        require(key.matches(Regex("[A-Za-z0-9-]{12,128}")))
        val response = request("validate-token", key)
        val user = response.str("user_name")
        check(response.str("valid") == "true" && user.isNotBlank())
        sendJob?.cancel()
        if (prefs.getString("username", null) != user) prefs.edit().remove("queue").apply()
        token.write(key)
        prefs.edit().putString("username", user).apply()
        sendJob = null
        schedule()
        user
    }

    suspend fun disconnect() = withContext(dispatcher) {
        sendJob?.cancel()
        sendJob = null
        token.clear()
        prefs.edit().clear().apply()
    }

    fun record(track: Track, start: Long, listened: Long) {
        if (track.title.isBlank() || track.artist.isBlank() || !qualifiesForListenBrainz(track.duration, listened)) return
        scope.launch {
            if (prefs.getString("username", null) == null) return@launch
            save((queue() + listenBrainzPayload(track, start)).takeLast(500))
            schedule()
        }
    }

    private fun queue() = runCatching { Json.parseToJsonElement(prefs.getString("queue", "[]") ?: "[]").jsonArray }
        .getOrDefault(JsonArray(emptyList()))

    private fun save(items: List<JsonElement>) { prefs.edit().putString("queue", JsonArray(items).toString()).apply() }

    private fun schedule() {
        if (sendJob?.isActive == true || queue().isEmpty()) return
        sendJob = scope.launch {
            while (isActive) {
                val batch = queue().take(50)
                if (batch.isEmpty()) break
                val key = runCatching { token.read() }.getOrNull() ?: break
                try {
                    request("submit-listens", key, buildJsonObject {
                        put("listen_type", if (batch.size == 1) "single" else "import")
                        put("payload", JsonArray(batch))
                    })
                    save(queue().drop(batch.size))
                } catch (_: IOException) {
                    delay(60_000)
                } catch (_: IllegalArgumentException) {
                    delay(60_000)
                }
            }
        }
    }

    private fun request(path: String, key: String, json: JsonObject? = null): JsonObject {
        val request = Request.Builder().url(endpoint.newBuilder().addPathSegment(path).build())
            .header("Authorization", "Token $key")
        if (json != null) request.post(json.toString().toRequestBody("application/json".toMediaType()))
        return Json.parseToJsonElement(checkNotNull(fetchPublicBody(request.build()))).jsonObject
    }
}
