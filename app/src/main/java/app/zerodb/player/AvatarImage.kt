package app.zerodb.player

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import java.io.IOException

internal const val AVATAR_SIDE = 512

/** The middle square of a picture as a PNG of at most [AVATAR_SIDE], turned the way the camera held it. Null if it is not a picture. */
internal fun avatarPng(resolver: ContentResolver, uri: Uri): ByteArray? {
    val square = try {
        if (Build.VERSION.SDK_INT >= 28) decodeSquare(ImageDecoder.createSource(resolver, uri)) else decodeSquare(resolver, uri)
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } ?: return null
    return ByteArrayOutputStream().use {
        if (square.compress(Bitmap.CompressFormat.PNG, 100, it)) it.toByteArray() else null
    }
}

@RequiresApi(28)
internal fun decodeSquare(source: ImageDecoder.Source): Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
    val (width, height) = info.size.width to info.size.height
    val side = minOf(width, height, AVATAR_SIDE)
    val scale = side.toFloat() / minOf(width, height)
    val scaledWidth = (width * scale).toInt().coerceAtLeast(side)
    val scaledHeight = (height * scale).toInt().coerceAtLeast(side)
    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    decoder.setTargetSize(scaledWidth, scaledHeight)
    val left = (scaledWidth - side) / 2
    val top = (scaledHeight - side) / 2
    decoder.crop = Rect(left, top, left + side, top + side)
}

/** Android 8 has no ImageDecoder, and its BitmapFactory ignores how the camera was held. */
private fun decodeSquare(resolver: ContentResolver, uri: Uri): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    val shortest = minOf(bounds.outWidth, bounds.outHeight)
    if (shortest <= 0) return null
    val options = BitmapFactory.Options().apply { inSampleSize = (shortest / AVATAR_SIDE).coerceAtLeast(1) }
    val image = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
    val turn = when (resolver.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) }) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }
    val side = minOf(image.width, image.height)
    val scale = minOf(1f, AVATAR_SIDE.toFloat() / side)
    return Bitmap.createBitmap(image, (image.width - side) / 2, (image.height - side) / 2, side, side,
        Matrix().apply { postScale(scale, scale); postRotate(turn) }, true)
}
