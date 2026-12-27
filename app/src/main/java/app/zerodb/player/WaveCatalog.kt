package app.zerodb.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

internal data class WaveArtist(val id: Long, val name: String)

/** Popular tracks of an artist and, one list for each, of similar artists. */
internal class ArtistSongs(val own: List<WaveCandidate>, val related: List<List<WaveCandidate>>)

/** Deezer side of "My wave": artists, tracks and loudness/tempo of recordings. */
internal object WaveCatalog {
    private const val ROOT = "https://api.deezer.com"
    private val requests = Semaphore(5)
    // Deezer refuses more than 50 requests in 5 seconds. The rest is left for covers and new releases.
    private const val QUOTA = 40
    private const val QUOTA_MS = 5_000L
    private val sent = ArrayDeque<Long>()
    private val turn = Mutex()

    private suspend fun awaitTurn() = turn.withLock {
        if (sent.size >= QUOTA) delay(sent.removeFirst() + QUOTA_MS - System.nanoTime() / 1_000_000)
        sent.addLast(System.nanoTime() / 1_000_000)
    }

    private val artistCache by lazy { android.util.LruCache<String, KnownArtist>(300) }
    private val soundCache by lazy { android.util.LruCache<String, KnownSound>(1000) }

    /** Tracks of the artist and of similar ones, picked by Deezer. Empty if Deezer does not know the artist. */
    suspend fun around(artist: String): List<WaveCandidate> {
        val found = artistFor(artist) ?: return emptyList()
        return parseTracks(fetch(endpoint("artist/${found.id}/radio").addQueryParameter("limit", "40")))
    }

    /** Best known tracks of the artist and of similar artists. */
    suspend fun popularAround(artist: String): List<WaveCandidate> =
        songs(artist, own = 10, related = 6, each = 5)?.let { it.own + it.related.flatten() }.orEmpty()
            .distinctBy { it.track.uri }

    /**
     * [own] best known tracks of the artist and [each] of [related] similar artists, chosen by [random] among the
     * [nearest]. Null if Deezer does not know the artist. One silent similar artist does not spoil the answer.
     */
    suspend fun songs(artist: String, own: Int, related: Int, each: Int, nearest: Int = 20,
                      choose: (List<Long>, Int) -> List<Long> = { near, count -> near.shuffled().take(count) }): ArtistSongs? = coroutineScope {
        val found = artistFor(artist) ?: return@coroutineScope null
        suspend fun top(id: Long, count: Int) =
            parseTracks(fetch(endpoint("artist/$id/top").addQueryParameter("limit", "$count")))
        val best = async { top(found.id, own) }
        val similar = parseArtists(fetch(endpoint("artist/${found.id}/related").addQueryParameter("limit", "20")))
            .map { it.id }.filter { it != found.id }.take(nearest).let { choose(it, related) }
        val others = similar.map { other ->
            async {
                try {
                    top(other, each)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }
        ArtistSongs(best.await(), others.awaitAll())
    }

    /** For a listener with an empty collection. */
    suspend fun chart(): List<WaveCandidate> =
        parseTracks(fetch(endpoint("chart/0/tracks").addQueryParameter("limit", "50")))

    /** The same tracks, with energy filled in where Deezer knows it. Network errors are skipped; order and size stay. */
    suspend fun withEnergy(tracks: List<WaveCandidate>): List<WaveCandidate> = supervisorScope {
        tracks.map { candidate ->
            async {
                if (candidate.energy != null) return@async candidate
                try {
                    candidate.copy(energy = soundOf(candidate.track)?.energy)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    candidate
                }
            }
        }.awaitAll()
    }

    internal fun parseArtist(json: JsonObject, name: String): WaveArtist? {
        check("error" !in json)
        val key = trackKey("", name)
        return json.entriesOf("data").asSequence().filter { trackKey("", it.str("name")) == key }
            .mapNotNull { row ->
                row.str("id").toLongOrNull()?.takeIf { it > 0 }?.let { WaveArtist(it, row.str("name")) }
            }.firstOrNull()
    }

    internal fun parseArtists(json: JsonObject): List<WaveArtist> {
        check("error" !in json)
        return json.entriesOf("data").mapNotNull { row ->
            val id = row.str("id").toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val name = row.str("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            WaveArtist(id, name)
        }
    }

    internal fun parseTracks(json: JsonObject): List<WaveCandidate> {
        check("error" !in json)
        return json.entriesOf("data").mapNotNull { row ->
            val id = row.str("id").takeIf { (it.toLongOrNull() ?: 0) > 0 } ?: return@mapNotNull null
            val title = row.str("title")
            val artist = row.obj("artist").str("name")
            if (title.isBlank() || artist.isBlank()) return@mapNotNull null
            if ((row["readable"] as? JsonPrimitive)?.booleanOrNull == false) return@mapNotNull null
            val album = row.obj("album")
            val track = networkTrack(DEEZER, id, title, artist, row.durationMs(), album.str("title"),
                album.str("cover_medium"))
            WaveCandidate(track, row.str("rank").toLongOrNull() ?: 0L)
        }
    }

    /** Null if Deezer does not know the recording; the energy is null if both values are zero. */
    internal fun parseSound(json: JsonObject): WaveSound? {
        if (json.obj("error").str("code") == "800") return null
        check("error" !in json)
        return WaveSound(json.str("gain").toFloatOrNull() ?: 0f, json.str("bpm").toFloatOrNull() ?: 0f)
    }

    private suspend fun fetch(url: HttpUrl.Builder): JsonObject = requests.withPermit {
        awaitTurn()
        // Unlike a plain blocking call it stops when the wave no longer waits.
        runNetworkSearch { getJson(url.build(), it) }
    }

    private fun endpoint(path: String): HttpUrl.Builder = ROOT.toHttpUrl().newBuilder().addPathSegments(path)

    private suspend fun artistFor(artist: String): WaveArtist? {
        if (artist.isBlank()) return null
        val key = trackKey("", artist).last()
        artistCache.get(key)?.let { return it.artist }
        val url = endpoint("search/artist").addQueryParameter("q", artist).addQueryParameter("limit", "5")
        val found = parseArtist(fetch(url), artist)
        artistCache.put(key, KnownArtist(found))
        return found
    }

    private suspend fun soundOf(track: Track): WaveSound? {
        soundCache.get(track.uri)?.let { return it.sound }
        val id = if (track.provider == DEEZER) track.externalId else recordingId(track)
        val sound = id?.let { parseSound(fetch(endpoint("track/$it"))) }
        soundCache.put(track.uri, KnownSound(sound))
        return sound
    }

    private suspend fun recordingId(track: Track): String? {
        val url = endpoint("search/track").addQueryParameter("q", "${track.artist} ${track.title}".trim())
            .addQueryParameter("limit", "5")
        val candidates = parseTracks(fetch(url)).map { it.track }
        return bestMatch(track.title, track.artist, track.duration, candidates)?.externalId?.takeIf { it.isNotBlank() }
    }

    private class KnownArtist(val artist: WaveArtist?)
    private class KnownSound(val sound: WaveSound?)
}
