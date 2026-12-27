package app.zerodb.player

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.Assume.assumeTrue

// Optional live checks. No account or real collection is required.
class SourceSmokeTest {
    private fun music(): OnlineMusic {
        assumeTrue(InstrumentationRegistry.getArguments().getString("online") == "true")
        return (InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ZeroApplication).music
    }

    @Test fun albums() {
        music()
        check(Deezer.tracks(Deezer.search("Bach", false).first()).isNotEmpty())
    }

    @Test fun syncedArtwork() {
        music()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ZeroApplication
        for ((title, artist) in listOf("in the pool" to "kensuke ushio", "Hello" to "Adele")) {
            val uri = networkTrack("", "", title, artist, 0).uri
            val bytes = checkNotNull(app.artwork.load(uri)) { "Missing artwork for $title" }
            checkNotNull(decodeSampledBitmap(bytes, 160))
            check(bytes.contentEquals(app.artwork.load(uri)))
        }
    }

    @Test fun playlists() {
        music()
        check(Deezer.tracks(Deezer.search("Bach", true).first()).isNotEmpty())
    }

    @Test fun youtube() { verify(YOUTUBE) }

    @Test fun migratedDownload() {
        val title = InstrumentationRegistry.getArguments().getString("trackTitle")
        assumeTrue(!title.isNullOrBlank())
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ZeroApplication
        val queue = checkNotNull(app.getSharedPreferences("playback_resume", 0).getString("queue", null))
        val track = checkNotNull(decodePlaybackSnapshot(queue)).tracks.first { it.title == title }
        val root = audioKey(track.uri)
        val parts = app.getSharedPreferences("offline", 0).getStringSet("done:$root", emptySet()).orEmpty()
        check(downloadCacheKey(root, parts) != root) { "Legacy copy was not replaced" }
        val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
        while (root !in app.storage.available && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
        check(root in app.storage.available) { "Replacement did not survive restart" }
        checkCached(app.storage, track.uri)
    }

    @Test fun playlistPipeline() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("phase") == "playlist")
        val music = music()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ZeroApplication
        val storage = app.storage
        val list = "test/pipeline"
        val fixture = app.getSharedPreferences("pipeline_test", 0)
        if (InstrumentationRegistry.getArguments().getString("restore") == "true") {
            val saved = fixture.getStringSet("tracks", emptySet()).orEmpty()
            check(saved.size == 2)
            Thread.sleep(800)
            try {
                for (uri in saved) {
                    check(audioKey(uri) in storage.available)
                    checkCached(storage, uri)
                }
            } finally {
                storage.select(list, false)
                Thread.sleep(500)
            }
            return
        }
        val tracks = listOf(YOUTUBE, SOUND).map { provider ->
            music.search(provider, "Bach cello 30 seconds", 5).filter { it.duration > 0 }.minBy { it.duration }.uri
        }
        val started = android.os.SystemClock.elapsedRealtime()
        storage.select(list, true)
        try {
            storage.updateLists(mapOf(list to tracks))
            for (uri in tracks) {
                val key = audioKey(uri)
                while (key !in storage.available && storage.lastFailure == null &&
                    android.os.SystemClock.elapsedRealtime() - started < 120_000L) Thread.sleep(100)
                check(key in storage.available) { storage.lastFailure ?: "Timeout" }
            }
            android.util.Log.i("NetworkTiming", "playlist=${android.os.SystemClock.elapsedRealtime()-started} bytes=${storage.saved}")
            check(fixture.edit().putStringSet("tracks", tracks.toSet()).commit())
        } finally {
            if (InstrumentationRegistry.getArguments().getString("persist") != "true") {
                storage.select(list, false)
                Thread.sleep(500)
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun checkCached(storage: MusicStorage, uri: String) {
        val source = storage.offlineOnly().createDataSource()
        try {
            val length = source.open(androidx.media3.datasource.DataSpec(android.net.Uri.parse(uri)))
            val buffer = ByteArray(32768)
            var total = 0L
            while (true) {
                val n = source.read(buffer, 0, buffer.size)
                if (n < 0) break
                total += n
            }
            check(total == length && total > 0) { "Incomplete track or manifest" }
        } finally { source.close() }
    }
    @Test fun update() { check(music().update().isNotBlank()) }
    @Test fun soundcloud() { verify(SOUND) }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun verify(provider: String) {
        val music = music()
        val short = InstrumentationRegistry.getArguments().getString("offline") == "true"
        val inst = InstrumentationRegistry.getInstrumentation()
        val phase = InstrumentationRegistry.getArguments().getString("phase")
        val benchmark = phase == "timing"
        val startTime = android.os.SystemClock.elapsedRealtime()
        val fixture = inst.targetContext.getSharedPreferences("restart_test", 0)
        val rows = if (phase == "read") emptyList() else
            music.search(provider, InstrumentationRegistry.getArguments().getString("query")
                ?: if (short || benchmark) "Bach cello 30 seconds" else "Bach cello", 5)
        val searched = android.os.SystemClock.elapsedRealtime()
        val offline = short
        val storage = (inst.targetContext.applicationContext as ZeroApplication).storage
        val uri = if (phase == "read") checkNotNull(fixture.getString(provider, null))
            else (if (offline || benchmark) rows.filter { it.duration > 0 }.minByOrNull { it.duration }
            ?: rows.first() else rows.first()).uri
        val list = "test/$provider"
        if (benchmark) {
            music.stream(checkNotNull(uri.onlineInfo()))
            android.util.Log.i("NetworkTiming", "$provider search=${searched-startTime} resolve=${android.os.SystemClock.elapsedRealtime()-searched}")
        }
        if (phase == "read") {
            Thread.sleep(800)
            check(list in storage.selected) { "Lost playlist" }
            check(audioKey(uri) in storage.available) { "Lost downloaded track" }
            if (provider == YOUTUBE) checkCached(storage, uri)
        } else if (offline) {
            val start = android.os.SystemClock.elapsedRealtime()
            storage.select(list, true)
            storage.updateLists(mapOf(list to listOf(uri)))
            val key = audioKey(uri)
            val deadline = android.os.SystemClock.elapsedRealtime() + 120_000L
            storage.lastFailure = null
            while (key !in storage.available && storage.lastFailure == null &&
                android.os.SystemClock.elapsedRealtime() < deadline)
                Thread.sleep(200)
            check(key in storage.available) { storage.lastFailure ?: "Timeout" }
            android.util.Log.i("OfflineTiming", "ms=${android.os.SystemClock.elapsedRealtime()-start} bytes=${storage.saved}")
            if (phase == "write") {
                check(fixture.edit().putString(provider, uri).commit())
                return
            }
            storage.clear()
            Thread.sleep(400)
            check(storage.saved > 0 && storage.temporary == 0L)
        }
        val result = java.util.concurrent.CountDownLatch(1)
        var failure: Exception? = null
        lateinit var player: androidx.media3.exoplayer.ExoPlayer
        val prepared = android.os.SystemClock.elapsedRealtime()
        inst.runOnMainSync {
            val data = if (offline) storage.offlineOnly() else storage.playback()
            player = androidx.media3.exoplayer.ExoPlayer.Builder(inst.targetContext)
                .setLoadControl(streamingBuffer())
                .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(data)).build()
            player.preloadConfiguration = androidx.media3.exoplayer.ExoPlayer.PreloadConfiguration(5_000_000L)
            player.volume = 0f
            player.addListener(object : androidx.media3.common.Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) { if (isPlaying) result.countDown() }
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    failure = error
                    result.countDown()
                }
            })
            player.setMediaItem(androidx.media3.common.MediaItem.fromUri(uri))
            player.prepare()
            player.play()
        }
        try {
            check(result.await(90, java.util.concurrent.TimeUnit.SECONDS))
            failure?.let { throw it }
            if (benchmark) android.util.Log.i("NetworkTiming", "$provider play=${android.os.SystemClock.elapsedRealtime()-prepared}")
            Thread.sleep(1200)
            var position = 0L
            inst.runOnMainSync { position = player.currentPosition }
            check(position > 0)
        } finally {
            inst.runOnMainSync { player.release() }
            if (offline) {
                storage.select(list, false)
                Thread.sleep(500)
            }
        }
        if (benchmark) {
            val transfer = android.os.SystemClock.elapsedRealtime()
            storage.select(list, true)
            try {
                storage.updateLists(mapOf(list to listOf(uri)))
                val key = audioKey(uri)
                while (key !in storage.available && storage.lastFailure == null &&
                    android.os.SystemClock.elapsedRealtime() - transfer < 120_000L) Thread.sleep(100)
                check(key in storage.available) { storage.lastFailure ?: "Timeout" }
                android.util.Log.i("NetworkTiming", "$provider remaining=${android.os.SystemClock.elapsedRealtime()-transfer} size=${storage.saved}")
            } finally {
                storage.select(list, false)
                Thread.sleep(500)
            }
        }
    }
}
