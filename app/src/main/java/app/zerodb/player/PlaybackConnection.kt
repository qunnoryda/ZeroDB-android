package app.zerodb.player

import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal suspend fun maintainPlaybackConnection(
    context: Context,
    sessionToken: () -> SessionToken,
    onPlayback: (Playback?) -> Unit,
) = withContext(Dispatchers.Main.immediate) {
    val mainExecutor = ContextCompat.getMainExecutor(context)
    while (isActive) {
        val disconnected = CompletableDeferred<Unit>()
        val future = MediaController.Builder(context, sessionToken())
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
                    disconnected.complete(Unit)
                }
            })
            .buildAsync()
        val connected = CompletableDeferred<Result<MediaController>>()
        future.addListener({ connected.complete(runCatching { future.get() }) }, mainExecutor)
        var binding: Playback? = null
        try {
            val controller = withTimeoutOrNull(8_000) { connected.await().getOrNull() }
            if (controller != null && controller.isConnected && !disconnected.isCompleted &&
                controller.isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)) {
                binding = Playback(controller).also(controller::addListener)
                onPlayback(binding)
                disconnected.await()
            }
        } finally {
            binding?.let {
                it.player.removeListener(it)
                onPlayback(null)
            }
            MediaController.releaseFuture(future)
        }
        delay(1_000)
    }
}
