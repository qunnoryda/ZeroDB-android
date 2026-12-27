package app.zerodb.player

import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.common.util.BitmapLoader
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.session.CacheBitmapLoader
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.ListenableFutureTask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.io.IOException
import java.util.concurrent.Callable

// Online media IDs are internal lookup keys. Never open them as network image URLs.
internal fun sessionArtworkKey(id: String): String? =
    id.takeIf { it.isOnlineMediaId() }

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun sessionBitmapLoader(app: ZeroApplication): BitmapLoader {
    val fallback = DataSourceBitmapLoader.Builder(app).build()
    val executor = Dispatchers.IO.limitedParallelism(2).asExecutor()
    // Share the in-flight request between Android's media session and the notification.
    return CacheBitmapLoader(object : BitmapLoader {
        override fun supportsMimeType(mimeType: String) = fallback.supportsMimeType(mimeType)

        override fun decodeBitmap(data: ByteArray) = fallback.decodeBitmap(data)

        override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
            val key = sessionArtworkKey(uri.toString()) ?: return fallback.loadBitmap(uri)
            return ListenableFutureTask.create(Callable {
                val bytes = app.artwork.load(key) ?: throw IOException("No track artwork")
                decodeSampledBitmap(bytes, 768) ?: throw IOException("Invalid track artwork")
            }).also(executor::execute)
        }
    })
}
