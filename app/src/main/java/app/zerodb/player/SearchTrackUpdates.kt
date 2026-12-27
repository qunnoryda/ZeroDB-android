package app.zerodb.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow

internal fun searchTrackUpdates(search: suspend ((List<Track>) -> Unit) -> List<Track>) = channelFlow<List<Track>> {
    try {
        val tracks = search { trySend(it) }
        send(tracks.distinctBy { it.externalId.ifEmpty { it.uri } })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        channel.close(e)
    }
}.buffer(Channel.CONFLATED)
