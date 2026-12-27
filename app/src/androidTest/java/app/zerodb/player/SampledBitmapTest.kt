package app.zerodb.player

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class SampledBitmapTest {
    private fun image(w: Int, h: Int, format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use {
            check(bitmap.compress(format, 90, it))
            it.toByteArray()
        }
    }

    @Test fun smallProfilePngRetainsSize() {
        val result = checkNotNull(decodeSampledBitmap(image(128, 128, Bitmap.CompressFormat.PNG), 512))
        assertEquals(128, result.width)
        assertEquals(128, result.height)
    }

    @Test fun largeJpegScalesForAvatarAndCover() {
        val bytes = image(640, 1280, Bitmap.CompressFormat.JPEG)
        for (limit in listOf(512, 240)) {
            val result = checkNotNull(decodeSampledBitmap(bytes, limit))
            assertTrue(result.height in 1..limit)
            assertEquals(result.height, result.width * 2)
        }
    }

    @Test fun malformedImageDoesNotCrash() {
        assertNull(decodeSampledBitmap(byteArrayOf(1, 2, 3), 512))
    }
}
