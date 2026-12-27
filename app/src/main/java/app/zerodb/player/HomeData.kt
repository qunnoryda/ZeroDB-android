package app.zerodb.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal data class HomeListen(val recording: String, val at: Long, val duration: Long, val artist: String)

internal data class HomeArtist(val name: String, val tracks: List<Track>)

internal data class HomeCollection(
    val records: Map<String, SyncRow>,
    val favorites: List<SyncRow>,
    val history: List<SyncRow>,
    val aliases: Map<String, String>,
)

internal fun CollectionSnapshot.homeCollection() = HomeCollection(records, favorites, history, aliases.ids)

internal data class HomePlaylistInputs(
    val owner: String?, val playlists: List<SyncRow>, val recentIds: List<String>,
) {
    fun cards(): List<SyncRow> {
        val recent = recentIds.toSet()
        val byId = playlists.asSequence().filter { it.uid in recent }.associateBy { it.uid }
        return (recentIds.asSequence().mapNotNull(byId::get) + playlists.asSequence().sortedByDescending { it.updated })
            .distinctBy { it.uid }.take(12).toList()
    }
}

internal class HomeData(cloud: CollectionSnapshot, private val library: Library?, now: Long,
                        private val unknownArtist: String, val today: LocalDate, zone: ZoneId) {
    private val history = cloud.history.map { row ->
        val id = row.text("recording")
        HomeListen(cloud.aliases.id(id), row.number("played_at", row.updated),
            row.number("listened_ms"), cloud.records[id]?.text("artist").orEmpty())
    }
    val counted = history.filter { it.duration >= 30_000 && it.at <= now }
    val records = cloud.records.values.sortedBy { it.updated }.associateBy { cloud.aliases.id(it.uid) }

    fun track(record: SyncRow) = library?.index?.match(record) ?: record.onlineTrack()

    private val favorites = cloud.favorites.mapNotNull { cloud.records[it.text("recording")] }
    val likedTracks = favorites.map(::track).distinctBy { it.uri }
    val recentTracks = cloud.history.distinctBy(cloud.aliases::target)
        .mapNotNull { cloud.records[it.text("recording")] }.map(::track).distinctBy { it.uri }

    private fun artistName(name: String) = name.isNotBlank() && name != "<unknown>" && name != unknownArtist
    private fun artistKey(name: String) = trackKey("", name).last()
    private val recentArtists = counted.filter { it.at >= now - 90 * DAY_MS && artistName(it.artist) }
        .groupBy { artistKey(it.artist) }.values.sortedByDescending { it.size }.take(15).map { it.first().artist }
    val releaseArtists = (recentArtists + favorites.map { it.text("artist") } +
        library?.artists.orEmpty().map { it.name }).filter(::artistName).distinctBy(::artistKey).take(30)

    val artists: List<HomeArtist> = run {
        val local = library?.artists.orEmpty().associateBy { artistKey(it.name) }
        val heard = (recentTracks + likedTracks).filter { artistName(it.artist) }.groupBy { artistKey(it.artist) }
        (recentTracks.map { it.artist } + local.values.map { it.name } + likedTracks.map { it.artist })
            .filter(::artistName).distinctBy(::artistKey).map { name ->
                val key = artistKey(name)
                val tracks = local[key]?.tracks.orEmpty()
                HomeArtist(name, (tracks + heard[key].orEmpty()).distinctBy { it.uri })
            }
    }

    private val artistByKey = artists.associateBy { artistKey(it.name) }
    fun artist(name: String) = artistByKey[artistKey(name)]

    val forgotten = counted.groupBy { it.recording }.values.asSequence()
        .filter { it.size >= 3 && it.maxOf { play -> play.at } <= now - 60 * DAY_MS }
        .mapNotNull { plays -> records[plays.first().recording]?.let { library?.index?.match(it) } }
        .distinctBy { it.uri }.take(10).toList()

    // HomeData is built on Dispatchers.Default, before the cards enter the viewport.
    val summaries = summaryCards(today, zone)

    private companion object {
        const val DAY_MS = 86_400_000L
    }
}

private data class ArtistReleases(val fetchedAt: Long, val releases: List<Release>)
private val releaseCache by lazy { android.util.LruCache<String, ArtistReleases>(90) }
private val releaseRequests = Semaphore(4)

private const val RELEASE_TTL_MS = 43_200_000L

internal suspend fun homeReleases(artists: List<String>, today: LocalDate): List<Release> =
    withContext(Dispatchers.Default) {
        val now = System.currentTimeMillis()
        val keys = artists.map { trackKey("", it).last() }
        val results = keys.map { key -> releaseCache.get(key) }.toMutableList()
        supervisorScope {
            artists.mapIndexedNotNull { index, name ->
                val cached = results[index]
                if (cached != null && now - cached.fetchedAt in 0 until RELEASE_TTL_MS) {
                    return@mapIndexedNotNull null
                }
                async(Dispatchers.IO) {
                    releaseRequests.withPermit {
                        try {
                            val fetched = ArtistReleases(System.currentTimeMillis(), Deezer.recentReleases(name))
                            currentCoroutineContext().ensureActive()
                            releaseCache.put(keys[index], fetched)
                            index to fetched
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            index to cached
                        }
                    }
                }
            }.awaitAll().forEach { (index, result) -> results[index] = result }
        }
        val earliest = today.minusDays(90)
        results.asSequence().filterNotNull().flatMap { it.releases }.filter { release ->
            val date = runCatching { LocalDate.parse(release.date) }.getOrNull()
            date != null && date in earliest..today
        }.sortedByDescending { it.date }.distinctBy { it.id }.take(12).toList()
    }

internal fun LocalDate.epochMillis(zone: ZoneId) = atStartOfDay(zone).toInstant().toEpochMilli()
internal fun HomeListen.date(zone: ZoneId): LocalDate = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
