package app.zerodb.player

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore.Audio.Media
import android.provider.MediaStore
import androidx.annotation.MainThread
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val audioLibraryPermission: String
    get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

private const val LIBRARY_REUSE_WINDOW_MS = 5_000L
private const val MEDIASTORE_CHANGE_DELAY_MS = 300L

internal data class DeviceLibrarySnapshot(
    val granted: Boolean,
    val library: Library? = null,
    val scanning: Boolean = false,
    val failed: Boolean = false,
)

internal class DeviceLibraryStore(private val application: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val snapshot = MutableStateFlow(DeviceLibrarySnapshot(granted = hasPermission()))
    val state = snapshot.asStateFlow()
    private var scan: Job? = null
    private var refreshPending = false
    private var fallbacks: Pair<String, String>? = null
    private var lastSuccessAt = 0L

    @MainThread
    fun refresh(context: Context, force: Boolean = false) = refresh(fallbackLabels(context), force)

    @MainThread
    fun observeChanges(context: Context): () -> Unit {
        val labels = fallbackLabels(context)
        val resolver = application.contentResolver
        val handler = Handler(Looper.getMainLooper())
        var observing = true
        val update = Runnable { if (observing) refresh(labels, force = true) }
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                if (!observing) return
                handler.removeCallbacks(update)
                handler.postDelayed(update, MEDIASTORE_CHANGE_DELAY_MS)
            }
        }
        val registered = try {
            resolver.registerContentObserver(Media.EXTERNAL_CONTENT_URI, true, observer)
            true
        } catch (_: SecurityException) {
            false
        }
        refresh(labels, force = true)
        return {
            observing = false
            handler.removeCallbacks(update)
            if (registered) resolver.unregisterContentObserver(observer)
        }
    }

    private fun fallbackLabels(context: Context) =
        context.getString(R.string.unknown_artist) to context.getString(R.string.unknown_album)

    @MainThread
    private fun refresh(labels: Pair<String, String>, force: Boolean) {
        if (!hasPermission()) {
            scan?.cancel()
            scan = null
            snapshot.value = DeviceLibrarySnapshot(granted = false)
            return
        }

        val sameLanguage = fallbacks == labels
        var previous = snapshot.value.library.takeIf { sameLanguage }
        if (sameLanguage && scan?.isActive == true) {
            refreshPending = refreshPending || force
            return
        }
        if (!force && previous != null && !snapshot.value.failed &&
            SystemClock.elapsedRealtime() - lastSuccessAt < LIBRARY_REUSE_WINDOW_MS) return

        scan?.cancel()
        fallbacks = labels
        scan = scope.launch {
            while (true) {
                refreshPending = false
                snapshot.value = DeviceLibrarySnapshot(granted = true, library = previous, scanning = true)
                val result = scanLibrary(labels, previous)
                ensureActive()
                snapshot.value = result
                if (!result.granted || !refreshPending) break
                previous = result.library
            }
        }
    }

    private suspend fun scanLibrary(labels: Pair<String, String>, previous: Library?): DeviceLibrarySnapshot =
        try {
            val library = withContext(Dispatchers.IO) { application.scanMusic(labels.first, labels.second) }
            if (hasPermission()) {
                lastSuccessAt = SystemClock.elapsedRealtime()
                DeviceLibrarySnapshot(granted = true, library = library)
            } else DeviceLibrarySnapshot(granted = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            val granted = hasPermission()
            DeviceLibrarySnapshot(granted = granted, failed = granted)
        } catch (_: Exception) {
            val granted = hasPermission()
            DeviceLibrarySnapshot(granted = granted, library = previous.takeIf { granted }, failed = granted)
        }

    private fun hasPermission() =
        application.checkSelfPermission(audioLibraryPermission) == PackageManager.PERMISSION_GRANTED
}

@Composable
internal fun deviceLibraryStore(): DeviceLibraryStore =
    (LocalContext.current.applicationContext as ZeroApplication).deviceLibrary

@Composable
internal fun WatchDeviceLibrary() {
    val context = LocalContext.current
    val store = deviceLibraryStore()
    LifecycleResumeEffect(context) {
        val stopObserving = store.observeChanges(context)
        onPauseOrDispose { stopObserving() }
    }
}

suspend fun Context.scanMusic(): Library = scanMusic(
    getString(R.string.unknown_artist), getString(R.string.unknown_album),
)

private suspend fun Context.scanMusic(unknownArtist: String, unknownAlbum: String): Library {
    val fields = arrayOf(Media._ID, Media.TITLE, Media.ARTIST, Media.ALBUM, Media.ARTIST_ID,
        Media.ALBUM_ID, Media.TRACK, Media.DURATION, Media.DISPLAY_NAME) +
        if (Build.VERSION.SDK_INT >= 30) arrayOf(Media.GENRE) else emptyArray()
    val uri = Media.EXTERNAL_CONTENT_URI
    val items = mutableListOf<Track>()
    checkNotNull(contentResolver.query(uri, fields, "${Media.IS_MUSIC} != 0", null, null)).use { cursor ->
        fun value(index: Int, fallback: String) = cursor.getString(index)
            ?.takeUnless { it.isBlank() || it == MediaStore.UNKNOWN_STRING } ?: fallback
        while (cursor.moveToNext()) {
            currentCoroutineContext().ensureActive()
            items += Track(ContentUris.withAppendedId(uri, cursor.getLong(0)).toString(),
                value(1, cursor.getString(8).orEmpty()), value(2, unknownArtist), value(3, unknownAlbum),
                cursor.getLong(4), cursor.getLong(5), cursor.getInt(6), cursor.getLong(7),
                genre = if (cursor.columnCount > 9) cursor.getString(9).orEmpty() else "")
        }
    }
    return Library(items)
}
