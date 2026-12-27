package app.zerodb.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.ExifInterface
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class AvatarImageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = File.createTempFile("avatar-test", ".jpg", context.cacheDir)

    private fun convert(write: (File) -> Unit): ByteArray? = try {
        write(file)
        avatarPng(context.contentResolver, file.toUri())
    } finally {
        file.delete()
    }

    /** Red on the left, blue on the right, taken with the phone held upright: red has to end up on top. */
    @Test fun wideCameraPhotoIsTurnedAndCroppedToTheMiddle() {
        val png = convert { target ->
            val photo = Bitmap.createBitmap(2000, 1000, Bitmap.Config.ARGB_8888)
            Canvas(photo).apply {
                drawColor(Color.BLUE)
                drawRect(0f, 0f, 1000f, 1000f, Paint().apply { color = Color.RED })
            }
            target.outputStream().use { photo.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            ExifInterface(target.path).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
        }!!
        val result = BitmapFactory.decodeByteArray(png, 0, png.size)
        assertEquals(AVATAR_SIDE to AVATAR_SIDE, result.width to result.height)
        assertTrue(Color.red(result.getPixel(256, 100)) > 200)
        assertTrue(Color.blue(result.getPixel(256, 400)) > 200)
    }

    @Test fun smallPictureIsNotEnlarged() {
        val png = convert { target ->
            target.outputStream().use { Bitmap.createBitmap(90, 60, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
        }!!
        val result = BitmapFactory.decodeByteArray(png, 0, png.size)
        assertEquals(60 to 60, result.width to result.height)
    }

    @Test fun otherFilesAreRefused() = assertNull(convert { it.writeText("not a picture") })
}
