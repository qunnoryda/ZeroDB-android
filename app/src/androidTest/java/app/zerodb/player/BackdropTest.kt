package app.zerodb.player

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackdropTest {
    @Test fun smallImageRepeatsEdgePixelsInBothDirections() {
        val source = Bitmap.createBitmap(
            intArrayOf(
                0xff2b90ed.toInt(), 0xffd43305.toInt(), 0xff0a6140.toInt(),
                0xffe6fbae.toInt(), 0xff2c4dac.toInt(), 0xff86187b.toInt(),
            ),
            3, 2, Bitmap.Config.ARGB_8888,
        )
        val pixels = IntArray(6)

        blurGrid(source, radius = 2).getPixels(pixels, 0, 3, 0, 0, 3, 2)

        assertArrayEquals(
            intArrayOf(
                0xff6c768b.toInt(), 0xff6a7287.toInt(), 0xff686e83.toInt(),
                0xff6d768b.toInt(), 0xff6b7288.toInt(), 0xff696e84.toInt(),
            ),
            pixels,
        )
    }

    @Test fun flatTallCoverRetainsColorAndAspect() {
        val source = Bitmap.createBitmap(64, 128, Bitmap.Config.ARGB_8888)
        val color = Color.rgb(32, 110, 220)
        source.eraseColor(color)

        val blurred = blurArtwork(source)

        assertEquals(160, blurred.width)
        assertEquals(320, blurred.height)
        assertEquals(color, blurred.getPixel(0, 0))
        assertEquals(color, blurred.getPixel(159, 319))
    }

    @Test fun highContrastEdgeBlendsWithoutDarkeningFlatRegions() {
        val pixels = IntArray(96 * 48) { index -> if (index % 96 < 48) Color.WHITE else Color.BLACK }
        val source = Bitmap.createBitmap(pixels, 96, 48, Bitmap.Config.ARGB_8888)

        val blurred = blurArtwork(source)

        assertEquals(Color.WHITE, blurred.getPixel(0, 80))
        assertEquals(Color.BLACK, blurred.getPixel(319, 80))
        assertTrue(Color.red(blurred.getPixel(148, 80)) in 135..220)
        assertTrue(Color.red(blurred.getPixel(172, 80)) in 35..120)
    }
}
