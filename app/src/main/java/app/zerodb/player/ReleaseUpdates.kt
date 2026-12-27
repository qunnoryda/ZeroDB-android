package app.zerodb.player

import kotlinx.serialization.json.*
import okhttp3.Request

internal data class AndroidRelease(val version: String, val url: String)

/** Ends the name of a version that comes before the release with the same numbers. */
internal const val PreviewSuffix = "-preview"

internal fun findAndroidUpdate(releases: JsonArray, current: String): AndroidRelease? {
    fun version(s: String): List<Int>? {
        val parts = s.removePrefix("v").split('.')
        if (parts.size != 3) return null
        return parts.map { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: return null }
    }
    fun compare(left: List<Int>, right: List<Int>): Int = left.zip(right).firstNotNullOfOrNull { (a, b) ->
        a.compareTo(b).takeIf { it != 0 }
    } ?: 0
    val preview = current.endsWith(PreviewSuffix)
    val numbers = current.removeSuffix(PreviewSuffix)
    val installed = version(if (numbers.count { it == '.' } == 1) "$numbers.0" else numbers) ?: return null
    return releases.filterIsInstance<JsonObject>().mapNotNull { item ->
        if (item.str("draft") == "true" || item.str("prerelease") == "true") return@mapNotNull null
        val tag = item.str("tag_name")
        val parts = version(tag) ?: return@mapNotNull null
        val newer = compare(parts, installed)
        if (newer < 0 || newer == 0 && !preview) return@mapNotNull null
        val apk = item.entriesOf("assets").firstNotNullOfOrNull { asset ->
            val url = asset.str("browser_download_url").httpsOn("github.com") ?: return@firstNotNullOfOrNull null
            url.takeIf { it.host == "github.com" && it.encodedPath.startsWith("/qunnoryda/ZeroDB-android/releases/download/") &&
                it.encodedPath.endsWith(".apk", ignoreCase = true) }
        } ?: return@mapNotNull null
        parts to AndroidRelease(tag.removePrefix("v"), apk.toString())
    }.maxWithOrNull { left, right -> compare(left.first, right.first) }?.second
}

internal fun checkAndroidUpdate(current: String): AndroidRelease? {
    val request = Request.Builder().url("https://api.github.com/repos/qunnoryda/ZeroDB-android/releases?per_page=20").build()
    return findAndroidUpdate(Json.parseToJsonElement(checkNotNull(fetchPublicBody(request))).jsonArray, current)
}
