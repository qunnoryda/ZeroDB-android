package app.zerodb.player

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

private val youtubeSearchHttp = musicHttp.newBuilder().callTimeout(1800, TimeUnit.MILLISECONDS).build()

internal fun searchYoutube(query: String, limit: Int, network: SearchNetwork,
                           onResults: (List<Track>) -> Unit): List<Track> {
    val tracks = linkedMapOf<String, Track>()
    var continuation: String? = null
    // One extra page covers searches whose first page contains fewer videos than requested.
    repeat(2) {
        val body = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "WEB")
                    put("clientVersion", "2.20260708.00.00")
                    put("hl", "en")
                }
            }
            if (continuation == null) {
                put("query", query)
                put("params", "EgIQAfABAQ==")
            } else {
                put("continuation", continuation)
            }
        }
        val request = Request.Builder().url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
            .header("Origin", "https://www.youtube.com")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val page = try {
            youtubeSearchHttp.newCall(request).readResponse(network) { response ->
                if (!response.isSuccessful || response.body.source().request(2_097_153L)) throw IOException()
                parseYoutubeSearchPage(Json.parseToJsonElement(response.body.string()) as? JsonObject ?: throw IOException())
            }
        } catch (_: SerializationException) {
            return tracks.values.toList()
        } catch (e: IOException) {
            // OkHttp reports a cancelled blocking call as an IOException.
            network.ensureActive()
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            return tracks.values.toList()
        }
        for (track in page.tracks) {
            tracks.putIfAbsent(track.externalId, track)
            if (tracks.size == limit) return tracks.values.toList()
        }
        continuation = page.continuation
        if (continuation == null || tracks.isEmpty()) return tracks.values.toList()
        if (it == 0) onResults(tracks.values.toList())
    }
    return tracks.values.toList()
}

internal data class YoutubeSearchPage(val tracks: List<Track>, val continuation: String?)

internal fun parseYoutubeSearchPage(root: JsonObject): YoutubeSearchPage {
    val sections = root.obj("contents").obj("twoColumnSearchResultsRenderer").obj("primaryContents")
        .obj("sectionListRenderer").entriesOf("contents").ifEmpty {
            (root.entriesOf("onResponseReceivedCommands") + root.entriesOf("onResponseReceivedActions"))
                .flatMap { it.obj("appendContinuationItemsAction").entriesOf("continuationItems") }
        }
    val rows = sections.flatMap { it.obj("itemSectionRenderer").entriesOf("contents").ifEmpty { listOf(it) } }
    val tracks = rows.mapNotNull { row ->
        val video = row.obj("videoRenderer")
        val id = video.str("videoId").takeIf(youtubeId::matches) ?: return@mapNotNull null
        val label = video.obj("title").youtubeText().takeIf(String::isNotBlank) ?: return@mapNotNull null
        val channel = video.obj("ownerText").youtubeText().ifBlank { video.obj("shortBylineText").youtubeText() }
        val artist = if (" - " in label) label.substringBefore(" - ") else channel.removeSuffix(" - Topic")
        val duration = parseCatalogDuration(video.obj("lengthText").youtubeText())
        networkTrack(YOUTUBE, id, label.substringAfter(" - "), artist, duration,
            art = "https://i.ytimg.com/vi/$id/hqdefault.jpg")
    }.distinctBy { it.externalId }
    val continuation = (sections.asSequence() + rows.asSequence()).mapNotNull {
        it.obj("continuationItemRenderer").obj("continuationEndpoint").obj("continuationCommand")
            .str("token").takeIf(String::isNotBlank)
    }.firstOrNull()
    return YoutubeSearchPage(tracks, continuation)
}

private fun JsonObject.youtubeText(): String =
    str("simpleText").ifBlank { entriesOf("runs").joinToString("") { it.str("text") } }
