package app.zerodb.player

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackFeedbackTest {
    @Test
    fun opensOnlyThePublicWatchPageForAValidYouTubeTrack() {
        val id = "abcdefghijk"
        val page = "https://www.youtube.com/watch?v=$id"
        assertEquals(page, youtubeWatchPage(mediaId(YOUTUBE, id)))
        assertEquals(page, youtubeWatchPage(mediaId(YOUTUBE_MUSIC, id)))
        assertNull(youtubeWatchPage(mediaId(YOUTUBE, "$id&other=1")))
        assertNull(youtubeWatchPage(mediaId(SOUND, id)))
        assertNull(youtubeWatchPage(page))
    }

    @Test
    fun distinguishesMissingStorageFailedFallbackAndYouTubeErrors() {
        val local = "content://media/external/audio/media/1"
        assertEquals(R.string.local_file_unavailable,
            playbackErrorMessage(local, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertEquals(R.string.play_error,
            playbackErrorMessage(local, PlaybackException.ERROR_CODE_IO_NO_PERMISSION))
        assertEquals(R.string.local_and_online_unavailable, playbackErrorMessage(mediaId(""), null))
        assertEquals(R.string.youtube_playback_error, playbackErrorMessage(mediaId(YOUTUBE, "abcdefghijk"), null))
        assertEquals(R.string.online_error, playbackErrorMessage(mediaId(SOUND), null))
    }

    private fun mediaId(provider: String, id: String = "") = networkTrack(provider, id, "Test", "Artist", 0).uri
}
