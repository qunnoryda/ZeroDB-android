package app.zerodb.player

import android.graphics.Bitmap
import android.graphics.Color as Pixel
import android.util.LruCache
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.scale
import app.zerodb.player.ui.theme.Motion
import app.zerodb.player.ui.theme.LocalReduceMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private object Backdrops : LruCache<String, ImageBitmap>(6 * 1024 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
}

private class BackdropLayer(val image: ImageBitmap?, visible: Boolean = false) {
    val opacity = Animatable(if (visible) 1f else 0f)
}

@Composable
internal fun PlaybackBackdrop(uri: String?, canvas: Color, fadeInitial: Boolean = true) {
    val drawBackdrop = rememberPlaybackBackdrop(uri, canvas, fadeInitial)
    drawBackdrop()
}

@Composable
internal fun rememberPlaybackBackdrop(
    uri: String?,
    canvas: Color,
    fadeInitial: Boolean = true,
): @Composable () -> Unit {
    val reduced = LocalReduceMotion.current
    val backdrop = LocalBackdropSettings.current
    if (!backdrop.enabled) {
        return { Box(Modifier.fillMaxSize().background(canvas)) }
    }
    val imageAlpha = backdropImageAlpha(backdrop)
    val toneAlpha = backdropToneOverlayAlpha(backdrop)
    val app = LocalContext.current.applicationContext as ZeroApplication
    val cacheKey = uri?.let { "$it/${app.artwork.revision(it)}" }
    val layers = remember {
        mutableStateListOf<BackdropLayer>().apply {
            if (!fadeInitial && cacheKey != null) {
                Backdrops.get(cacheKey)?.let { add(BackdropLayer(it, visible = true)) }
            }
        }
    }
    LaunchedEffect(cacheKey) {
        val image = if (uri == null || cacheKey == null) null else Backdrops.get(cacheKey) ?: run {
            val bytes = try {
                app.artwork.loadForDisplay(uri)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (bytes == null) return@run null
            withContext(artworkDecoding) {
                decodeSampledBitmap(bytes, 192)?.let { blurArtwork(it).asImageBitmap() }
                    ?.also { Backdrops.put(cacheKey, it) }
            }
        }
        if (layers.lastOrNull()?.image !== image) layers.add(BackdropLayer(image))
    }

    layers.forEach { layer ->
        key(layer) {
            LaunchedEffect(layer, reduced) {
                if (reduced) layer.opacity.snapTo(1f)
                else layer.opacity.animateTo(1f, tween(Motion.backdrop, easing = Motion.backdropEasing))
                // Earlier layers stay visible until this layer fully covers them.
                repeat(layers.indexOf(layer).coerceAtLeast(0)) { layers.removeAt(0) }
            }
        }
    }

    return {
        Box(Modifier.fillMaxSize().background(canvas)) {
            layers.forEach { layer ->
                key(layer) {
                    val modifier = Modifier.fillMaxSize().graphicsLayer {
                        alpha = (if (reduced) 1f else layer.opacity.value) * imageAlpha
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    }
                    if (layer.image == null) Box(modifier.background(canvas))
                    else Image(layer.image, null, modifier, contentScale = ContentScale.Crop)
                }
            }
            if (toneAlpha > 0.001f) {
                val toneColor = if (backdrop.tone > 0f) Color.White else Color.Black
                Box(Modifier.fillMaxSize().background(toneColor.copy(alpha = toneAlpha)))
            }
        }
    }
}

internal fun blurArtwork(source: Bitmap): Bitmap {
    val longest = maxOf(source.width, source.height)
    val width = (source.width * 48f / longest).roundToInt().coerceAtLeast(1)
    val height = (source.height * 48f / longest).roundToInt().coerceAtLeast(1)
    val blurred = blurGrid(source.scale(width, height), radius = 4)
    return blurred.scale(
        (source.width * 320f / longest).roundToInt().coerceAtLeast(1),
        (source.height * 320f / longest).roundToInt().coerceAtLeast(1),
    )
}

internal fun blurGrid(source: Bitmap, radius: Int): Bitmap {
    val width = source.width
    val height = source.height
    val pixels = IntArray(width * height)
    val horizontal = IntArray(pixels.size)
    source.getPixels(pixels, 0, width, 0, 0, width, height)
    repeat(3) {
        boxPass(pixels, horizontal, width, height, radius, horizontalPass = true)
        boxPass(horizontal, pixels, width, height, radius, horizontalPass = false)
    }
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
}

private fun boxPass(input: IntArray, output: IntArray, width: Int, height: Int, radius: Int, horizontalPass: Boolean) {
    val count = radius * 2 + 1
    val stride = if (horizontalPass) 1 else width
    val edge = if (horizontalPass) width else height
    val lines = if (horizontalPass) height else width
    for (line in 0 until lines) {
        val start = if (horizontalPass) line * width else line
        var red = 0
        var green = 0
        var blue = 0
        // Start at the first pixel and repeat the edge pixels outside the image.
        for (offset in -radius..radius) {
            val color = input[start + offset.coerceIn(0, edge - 1) * stride]
            red += Pixel.red(color)
            green += Pixel.green(color)
            blue += Pixel.blue(color)
        }
        output[start] = Pixel.rgb(red / count, green / count, blue / count)
        for (coordinate in 1 until edge) {
            val leaving = input[start + (coordinate - radius - 1).coerceAtLeast(0) * stride]
            val entering = input[start + (coordinate + radius).coerceAtMost(edge - 1) * stride]
            red += Pixel.red(entering) - Pixel.red(leaving)
            green += Pixel.green(entering) - Pixel.green(leaving)
            blue += Pixel.blue(entering) - Pixel.blue(leaving)
            output[start + coordinate * stride] = Pixel.rgb(red / count, green / count, blue / count)
        }
    }
}
