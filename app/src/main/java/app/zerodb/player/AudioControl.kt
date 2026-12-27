package app.zerodb.player

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.pow
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.compose.runtime.*
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlin.math.roundToInt

val PLAYBACK_SPEEDS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
val SLEEP_TIMER_MINUTES = listOf(15, 30, 45, 60)

enum class EqPreset(val labelRes: Int) {
    Flat(R.string.eq_preset_flat),
    Bass(R.string.eq_preset_bass),
    Vocal(R.string.eq_preset_vocal),
    Rock(R.string.eq_preset_rock),
    Electronic(R.string.eq_preset_electronic),
}

data class EqBand(val index: Int, val centerFreqHz: Int, val levelMb: Int)

fun clampPlaybackSpeed(speed: Float): Float =
    if (!speed.isFinite()) 1.0f else speed.coerceIn(0.5f, 2.0f)

fun formatSpeed(speed: Float): String {
    val clean = (speed * 100f).roundToInt()
    return when {
        clean % 100 == 0 -> "${clean / 100}×"
        clean % 10 == 0 -> "${clean / 100}.${(clean % 100) / 10}×"
        else -> "${clean / 100}.${(clean % 100).toString().padStart(2, '0')}×"
    }
}

fun formatFreqHz(freqHz: Int): String =
    if (freqHz >= 1000) {
        val khz = freqHz / 1000.0
        if (freqHz % 1000 == 0) "${freqHz / 1000} kHz" else String.format(java.util.Locale.US, "%.1f kHz", khz)
    } else "$freqHz Hz"

fun presetBandLevels(preset: EqPreset, centerFreqsHz: List<Int>, minMb: Int, maxMb: Int): List<Int> {
    if (centerFreqsHz.isEmpty()) return emptyList()
    return centerFreqsHz.map { hz ->
        val raw = when (preset) {
            EqPreset.Flat -> 0
            EqPreset.Bass -> when {
                hz <= 150 -> 500
                hz <= 400 -> 300
                hz <= 1200 -> 0
                else -> -100
            }
            EqPreset.Vocal -> when {
                hz <= 150 -> -200
                hz <= 400 -> 100
                hz <= 2500 -> 400
                hz <= 6000 -> 200
                else -> -100
            }
            EqPreset.Rock -> when {
                hz <= 150 -> 400
                hz <= 400 -> 200
                hz <= 1500 -> -150
                hz <= 5000 -> 300
                else -> 400
            }
            EqPreset.Electronic -> when {
                hz <= 150 -> 500
                hz <= 400 -> 200
                hz <= 1500 -> -200
                hz <= 5000 -> 250
                else -> 450
            }
        }
        raw.coerceIn(minMb, maxMb)
    }
}

fun encodeEqBands(levels: List<Int>): String = levels.joinToString(",")

fun decodeEqBands(raw: String?, count: Int, minMb: Int, maxMb: Int): List<Int>? {
    if (raw.isNullOrBlank() || count <= 0) return null
    val parsed = raw.split(',').mapNotNull { it.trim().toIntOrNull() }
    if (parsed.size != count) return null
    return parsed.map { it.coerceIn(minMb, maxMb) }
}

sealed interface SleepTimerState {
    data object Off : SleepTimerState
    data class Countdown(val deadlineElapsedMs: Long) : SleepTimerState
    data object EndOfTrack : SleepTimerState

    fun remainingMs(nowElapsedMs: Long): Long = when (this) {
        is Countdown -> (deadlineElapsedMs - nowElapsedMs).coerceAtLeast(0L)
        else -> 0L
    }
}

internal fun isAutomaticTrackEnd(reason: Int): Boolean =
    reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
        reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT

@OptIn(UnstableApi::class)
class AudioControl(context: Context) {
    private val prefs = context.getSharedPreferences("audio_prefs", Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var attachedPlayer: Player? = null
    // Raising quiet tracks happens in SoundProcessor: player volume cannot exceed 1. Read by playback threads.
    @Volatile internal var boost = 1f
        private set
    @Volatile internal var previewBoost = 1f
        private set
    private var remoteGain = 1f
    /** Multiplies with loudness levelling and crossfade, which own the volume of the player. */
    internal val remoteVolume = RemoteVolume(MediaVolume(context)) {
        remoteGain = it
        applyVolume()
    }
    private val audioManager = context.getSystemService(AudioManager::class.java)
    internal var outputId by mutableStateOf<Int?>(null)
        private set
    internal var crossfadeSeconds by mutableIntStateOf(prefs.getInt("crossfade_seconds", 0).coerceIn(0, 10))
        private set
    internal var crossfadeChanged: (() -> Unit)? = null
    internal var crossfadeControlsVolume = false
    internal var replayGain by mutableStateOf(ReplayGainMode.entries.firstOrNull {
        it.name == prefs.getString("replay_gain", null)
    } ?: ReplayGainMode.Off)
        private set
    private val sleepCallback = Runnable { triggerSleepPause() }

    var speed by mutableFloatStateOf(clampPlaybackSpeed(prefs.getFloat("speed", 1.0f)))
        private set

    var sleepTimer by mutableStateOf<SleepTimerState>(SleepTimerState.Off)
        private set

    var eqEnabled by mutableStateOf(prefs.getBoolean("eq_enabled", false))
        private set
    var activePreset by mutableStateOf<EqPreset?>(
        prefs.getString("eq_preset", null)?.let { name -> EqPreset.entries.find { it.name == name } },
    )
        private set
    internal val eqMinMb = -EQ_LIMIT_MB
    internal val eqMaxMb = EQ_LIMIT_MB
    // Settings saved for the bands of the system effect no longer fit, but a preset can be rebuilt.
    var eqBands by mutableStateOf(
        (decodeEqBands(prefs.getString("eq_bands", null), EQ_FREQUENCIES.size, eqMinMb, eqMaxMb)
            ?: presetBandLevels(activePreset ?: EqPreset.Flat, EQ_FREQUENCIES, eqMinMb, eqMaxMb))
            .mapIndexed { i, level -> EqBand(i, EQ_FREQUENCIES[i], level) },
    )
        private set
    // Read by the playback thread of every player.
    @Volatile internal var eqSettings = EqSettings(eqEnabled, eqBands.map { it.levelMb })
        private set

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (sleepTimer is SleepTimerState.EndOfTrack && isAutomaticTrackEnd(reason)) {
                triggerSleepPause()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (sleepTimer is SleepTimerState.EndOfTrack && playbackState == Player.STATE_ENDED) {
                triggerSleepPause()
            }
        }

        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            applyReplayGain()
        }
    }

    fun attachPlayer(player: Player) {
        detachPlayer()
        attachedPlayer = player
        player.addListener(playerListener)
        player.setPlaybackSpeed(speed)
        setOutput(outputId)
        applyReplayGain()
    }

    fun detachPlayer() {
        attachedPlayer?.removeListener(playerListener)
        attachedPlayer = null
        remoteVolume.reset()
        boost = 1f
        mainHandler.removeCallbacks(sleepCallback)
        sleepTimer = SleepTimerState.Off
    }

    internal fun outputs(): List<AudioDeviceInfo> = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .filter { it.type in setOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HEARING_AID) }

    internal fun setOutput(id: Int?) {
        val device = outputs().firstOrNull { it.id == id }
        outputId = device?.id
        (attachedPlayer as? ExoPlayer)?.setPreferredAudioDevice(device)
        crossfadeChanged?.invoke()
    }

    internal fun route(player: ExoPlayer) { player.setPreferredAudioDevice(outputs().firstOrNull { it.id == outputId }) }

    internal fun setCrossfade(seconds: Int) {
        crossfadeSeconds = seconds.coerceIn(0, 10)
        prefs.edit().putInt("crossfade_seconds", crossfadeSeconds).apply()
        crossfadeChanged?.invoke()
    }

    internal fun normalVolume(player: Player) =
        10.0.pow(minOf(0.0, replayGainDb(replayGain, replayGainTags(player.currentTracks))) / 20.0).toFloat() * remoteGain

    private fun applyVolume() {
        val player = attachedPlayer ?: return
        if (!crossfadeControlsVolume) player.volume = normalVolume(player)
    }

    internal fun setReplayGain(mode: ReplayGainMode) {
        replayGain = mode
        prefs.edit().putString("replay_gain", mode.name).apply()
        applyReplayGain()
        crossfadeChanged?.invoke()
    }

    private fun applyReplayGain() {
        val player = attachedPlayer ?: return
        applyVolume()
        boost = boostOf(player.currentTracks)
    }

    internal fun preparePreview(tracks: androidx.media3.common.Tracks) {
        previewBoost = boostOf(tracks)
    }

    private fun boostOf(tracks: androidx.media3.common.Tracks) =
        10.0.pow(replayGainDb(replayGain, replayGainTags(tracks)).coerceAtLeast(0.0) / 20.0).toFloat()

    fun setPlaybackSpeed(newSpeed: Float, controller: Player? = null) {
        val clamped = clampPlaybackSpeed(newSpeed)
        speed = clamped
        prefs.edit().putFloat("speed", clamped).apply()
        attachedPlayer?.setPlaybackSpeed(clamped)
        controller?.setPlaybackSpeed(clamped)
    }

    fun startSleepMinutes(minutes: Int) {
        mainHandler.removeCallbacks(sleepCallback)
        val delayMs = minutes.coerceAtLeast(1) * 60_000L
        val deadline = SystemClock.elapsedRealtime() + delayMs
        sleepTimer = SleepTimerState.Countdown(deadline)
        mainHandler.postDelayed(sleepCallback, delayMs)
    }

    fun startSleepEndOfTrack() {
        mainHandler.removeCallbacks(sleepCallback)
        sleepTimer = SleepTimerState.EndOfTrack
    }

    fun cancelSleepTimer() {
        mainHandler.removeCallbacks(sleepCallback)
        sleepTimer = SleepTimerState.Off
    }

    private fun triggerSleepPause() {
        mainHandler.removeCallbacks(sleepCallback)
        sleepTimer = SleepTimerState.Off
        attachedPlayer?.pause()
    }

    fun setEqualizerEnabled(enabled: Boolean) {
        eqEnabled = enabled
        prefs.edit().putBoolean("eq_enabled", enabled).apply()
        applyEqualizer()
    }

    fun setBandLevel(index: Int, levelMb: Int) {
        if (index !in eqBands.indices) return
        saveBands(eqBands.map { if (it.index == index) levelMb.coerceIn(eqMinMb, eqMaxMb) else it.levelMb }, null)
    }

    fun applyPreset(preset: EqPreset) {
        saveBands(presetBandLevels(preset, EQ_FREQUENCIES, eqMinMb, eqMaxMb), preset)
        if (!eqEnabled && preset != EqPreset.Flat) setEqualizerEnabled(true)
    }

    private fun saveBands(levels: List<Int>, preset: EqPreset?) {
        eqBands = levels.mapIndexed { i, level -> EqBand(i, EQ_FREQUENCIES[i], level) }
        activePreset = preset
        prefs.edit().putString("eq_bands", encodeEqBands(levels)).putString("eq_preset", preset?.name).apply()
        applyEqualizer()
    }

    private fun applyEqualizer() {
        eqSettings = EqSettings(eqEnabled, eqBands.map { it.levelMb })
    }
}
