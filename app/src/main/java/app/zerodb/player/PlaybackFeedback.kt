package app.zerodb.player

import androidx.media3.common.PlaybackException

internal fun youtubeWatchPage(mediaId: String): String? {
    val info = mediaId.onlineInfo() ?: return null
    val provider = info.queryParameter("p")
    if (provider != YOUTUBE && provider != YOUTUBE_MUSIC) return null
    val id = info.queryParameter("id")?.takeIf(youtubeId::matches) ?: return null
    return "https://www.youtube.com/watch?v=$id"
}

internal fun playbackErrorMessage(mediaId: String, errorCode: Int?): Int {
    val info = mediaId.onlineInfo()
    return when {
        info == null -> if (errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) {
            R.string.local_file_unavailable
        } else R.string.play_error
        info.queryParameter("p").isNullOrBlank() -> R.string.local_and_online_unavailable
        youtubeWatchPage(mediaId) != null -> R.string.youtube_playback_error
        else -> R.string.online_error
    }
}
