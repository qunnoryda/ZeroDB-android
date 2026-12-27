package app.zerodb.player

import android.content.ContentValues
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.MediaStore.Audio.Media
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

class DeviceLibraryTest {
    @Test fun addsAndRemovesMusicWithoutManualRefresh() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        assumeTrue(context.checkSelfPermission(audioLibraryPermission) == PackageManager.PERMISSION_GRANTED)
        val resolver = context.contentResolver
        val store = DeviceLibraryStore(context)
        lateinit var stopObserving: () -> Unit
        instrumentation.runOnMainSync { stopObserving = store.observeChanges(context) }
        try {
            runBlocking { withTimeout(5_000) { store.state.first { it.library != null && !it.scanning } } }
            val name = "ZeroDB-library-${UUID.randomUUID()}"
            val uri = checkNotNull(resolver.insert(Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(Media.DISPLAY_NAME, "$name.wav")
                    put(Media.TITLE, name)
                    put(Media.MIME_TYPE, "audio/wav")
                    put(Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC)
                    put(Media.IS_MUSIC, 1)
                    put(Media.IS_PENDING, 1)
                }))
            val id = uri.lastPathSegment
            fun DeviceLibrarySnapshot.hasTrack() = library?.tracks.orEmpty().any { it.uri.endsWith("/$id") }
            var deleted = false
            try {
                checkNotNull(resolver.openOutputStream(uri)).use { it.write(wav()) }
                check(resolver.update(uri, ContentValues().apply { put(Media.IS_PENDING, 0) }, null, null) == 1)
                runBlocking { withTimeout(8_000) { store.state.first { it.hasTrack() } } }
                check(resolver.delete(uri, null, null) == 1)
                deleted = true
                runBlocking { withTimeout(8_000) { store.state.first { it.library != null && !it.hasTrack() } } }
            } finally {
                if (!deleted) resolver.delete(uri, null, null)
            }
        } finally {
            instrumentation.runOnMainSync { stopObserving() }
        }
    }

    private fun wav(): ByteArray {
        val sampleRate = 8_000
        val dataSize = sampleRate * 2
        return ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".encodeToByteArray()).putInt(dataSize + 36)
            .put("WAVEfmt ".encodeToByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(sampleRate).putInt(dataSize)
            .putShort(2).putShort(16).put("data".encodeToByteArray()).putInt(dataSize)
            .array()
    }
}
