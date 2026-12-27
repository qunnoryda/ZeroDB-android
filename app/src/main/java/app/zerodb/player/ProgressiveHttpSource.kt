package app.zerodb.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

@OptIn(UnstableApi::class)
internal class ProgressiveHttpSource(
    private val upstream: DataSource,
    private val refreshRange: (DataSpec, rejected: Boolean) -> DataSpec = { spec, _ -> spec },
) : DataSource by upstream {
    private var request: DataSpec? = null
    private var remaining = C.LENGTH_UNSET.toLong()
    private var rangeRemaining = 0L
    private var rangeLimit = Long.MAX_VALUE
    private var bytesRead = 0L
    private var reopened = false

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.key?.contains(":format:") != true) return upstream.open(dataSpec)
        val uri = dataSpec.uri
        val total = uri.takeIf { it.host?.endsWith(".googlevideo.com") == true }
            ?.getQueryParameter("clen")?.toLongOrNull()
        if (total != null && total > dataSpec.position) {
            // Request the next range while Media3 still has audio buffered.
            rangeLimit = 512 * 1024L
            remaining = total - dataSpec.position
            if (dataSpec.length != C.LENGTH_UNSET.toLong()) remaining = minOf(remaining, dataSpec.length)
            request = dataSpec
            openRange(dataSpec)
            return remaining
        }
        val length = upstream.open(dataSpec)
        remaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            else -> length
        }
        rangeRemaining = remaining
        if (remaining != C.LENGTH_UNSET.toLong()) request = dataSpec
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val spec = request ?: return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        if (rangeRemaining == 0L) {
            reopened = false
            upstream.close()
            openRange(spec)
        }
        while (true) {
            try {
                val count = upstream.read(buffer, offset, minOf(length.toLong(), rangeRemaining).toInt())
                if (count == C.RESULT_END_OF_INPUT) throw EOFException("Incomplete audio response")
                bytesRead += count
                remaining -= count
                rangeRemaining -= count
                return count
            } catch (e: IOException) {
                if (reopened || Thread.currentThread().isInterrupted ||
                    (e is InterruptedIOException && e !is SocketTimeoutException)) throw e
                reopened = true
                upstream.close()
                openHttpRange(spec.subrange(bytesRead, rangeRemaining))
            }
        }
    }

    private fun openRange(spec: DataSpec) {
        rangeRemaining = minOf(remaining, rangeLimit)
        openHttpRange(spec.subrange(bytesRead, rangeRemaining))
    }

    private fun openHttpRange(spec: DataSpec) {
        val current = refreshRange(spec, false)
        try {
            upstream.open(current)
        } catch (e: InvalidResponseCodeException) {
            if (e.responseCode != 403) throw e
            val refreshed = refreshRange(current, true)
            if (current.uri == refreshed.uri) throw e
            upstream.close()
            upstream.open(refreshed)
        }
    }

    override fun close() {
        request = null
        rangeLimit = Long.MAX_VALUE
        bytesRead = 0
        reopened = false
        upstream.close()
    }
}
