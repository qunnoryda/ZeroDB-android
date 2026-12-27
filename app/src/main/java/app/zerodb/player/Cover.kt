package app.zerodb.player

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import app.zerodb.player.ui.theme.Dimens

private object Covers : LruCache<String, Bitmap>(20 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
}

@Composable
private fun artwork(uris: List<String>, size: Int): Bitmap? {
    val loader = (LocalContext.current.applicationContext as ZeroApplication).artwork
    fun cacheKey(uri: String) = "$uri/$size/${loader.revision(uri)}"
    // A hit on the first cover needs neither fallback keys nor a loading coroutine.
    Covers.get(cacheKey(uris.first()))?.let { return it }
    val cacheKeys = uris.map(::cacheKey)
    // A replaced cover stays on the screen until the new one is here.
    val replaced = loader.revision(uris.first()).takeIf { it > 0 }?.let { Covers.get("${uris.first()}/$size/${it - 1}") }
    return key(uris, size) {
        produceState(replaced, cacheKeys) {
            value = uris.indices.firstNotNullOfOrNull { index ->
                coroutineContext.ensureActive()
                val cacheKey = cacheKeys[index]
                Covers.get(cacheKey) ?: try {
                    loader.loadForDisplay(uris[index])?.let { bytes ->
                        withContext(artworkDecoding) { decodeSampledBitmap(bytes, size * 3 / 2) }
                            ?.also { Covers.put(cacheKey, it) }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
        }.value
    }
}

private val coverSets = LruCache<List<String>, List<Bitmap>>(12)

/** Up to [count] different covers of [uris], the first found first. Null while they are on their way. */
@Composable
internal fun rememberCovers(uris: List<String>, count: Int): List<Bitmap>? {
    val loader = (LocalContext.current.applicationContext as ZeroApplication).artwork
    val key = uris.map { "$it/${loader.revision(it)}" }
    return key(uris) {
        // The covers of yesterday's revision stay until the new ones are here.
        produceState(coverSets.get(key), key) {
            value = coverSets.get(key) ?: withContext(artworkDecoding) {
                val found = mutableListOf<Bitmap>()
                for (batch in uris.chunked(count)) {
                    val covers = batch.map { uri ->
                        async {
                            try {
                                withTimeoutOrNull(COVER_WAIT_MS) { loader.loadForDisplay(uri) }
                                    ?.let { decodeSampledBitmap(it, CoverStyle.Album.sampleEdge) }
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }.awaitAll()
                    covers.filterNotNull().forEach { cover -> if (found.none { it.sameAs(cover) }) found += cover }
                    if (found.size >= count) break
                }
                found.take(count).also { if (it.isNotEmpty()) coverSets.put(key, it) }
            }
        }.value
    }
}

private const val COVER_WAIT_MS = 10_000L

internal enum class CoverStyle(val sampleEdge: Int, val placeholder: Int, val shape: Shape) {
    Row(160, R.drawable.note, RoundedCornerShape(Dimens.radiusSmall)),
    PlaylistRow(160, R.drawable.playlists, RoundedCornerShape(Dimens.radiusSmall)),
    Album(384, R.drawable.note, RoundedCornerShape(Dimens.radiusLarge)),
    Playlist(384, R.drawable.playlists, RoundedCornerShape(Dimens.radiusLarge)),
    Artist(384, R.drawable.artist, CircleShape),
    Player(1024, R.drawable.note, RoundedCornerShape(Dimens.radiusLarge)),
    ArtistDetail(768, R.drawable.artist, CircleShape),
    PlaylistDetail(768, R.drawable.playlists, RoundedCornerShape(Dimens.radiusLarge)),
    LikedSongs(0, R.drawable.liked, RoundedCornerShape(Dimens.radiusLarge)),
    LikedSongsRow(0, R.drawable.liked, RoundedCornerShape(Dimens.radiusSmall)),
}

@Composable
internal fun Cover(uri: String?, modifier: Modifier, style: CoverStyle = CoverStyle.Row,
                   coverUris: List<String> = listOfNotNull(uri)) {
    if (style.sampleEdge == 0) {
        Box(modifier.clip(style.shape).background(Brush.radialGradient(listOf(Color(0xFF444444), Color(0xFF121212)))),
            contentAlignment = Alignment.Center) {
            Icon(painterResource(style.placeholder), null, Modifier.fillMaxSize(.34f), tint = Color.White)
        }
        return
    }
    val art = if (coverUris.isEmpty()) null else artwork(coverUris, style.sampleEdge)
    val colors = MaterialTheme.colorScheme
    Box(modifier.clip(style.shape)
        .background(colors.secondaryContainer), contentAlignment = Alignment.Center) {
        if (art != null) Image(art.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(painterResource(style.placeholder), null, Modifier.fillMaxSize(.42f), tint = colors.primary)
    }
}
