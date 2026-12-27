package app.zerodb.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory

internal fun decodeSampledBitmap(bytes: ByteArray, maxEdge: Int): Bitmap? {
    require(maxEdge > 0)
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
    opts.inJustDecodeBounds = false
    val longest = maxOf(opts.outWidth, opts.outHeight)
    // Android treats an unset sample size as 1 during decoding but the field can still be 0.
    opts.inSampleSize = 1
    while (longest > maxEdge.toLong() * opts.inSampleSize) opts.inSampleSize *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
}
