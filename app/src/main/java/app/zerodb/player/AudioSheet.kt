package app.zerodb.player

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class AudioPage(val label: Int) {
    Playback(R.string.audio_page_playback),
    Timer(R.string.audio_page_timer),
    Equalizer(R.string.equalizer),
}

@Composable
internal fun AudioSheet(playback: Playback, dismiss: () -> Unit) {
    val audio = (LocalContext.current.applicationContext as ZeroApplication).audio
    var page by rememberSaveable { mutableStateOf(AudioPage.Playback) }
    val playbackScroll = rememberScrollState()
    val timerScroll = rememberScrollState()
    val equalizerScroll = rememberScrollState()
    val scroll = when (page) {
        AudioPage.Playback -> playbackScroll
        AudioPage.Timer -> timerScroll
        AudioPage.Equalizer -> equalizerScroll
    }

    GlassSheet(stringResource(R.string.sound_controls), dismiss, R.drawable.equalizer) {
        Column(Modifier.fillMaxWidth().height(460.dp)) {
            PageSelector(AudioPage.entries.map { it.label }, page.ordinal,
                Modifier.padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceXs)) { page = AudioPage.entries[it] }
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)
                    .padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceSm),
                verticalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
            ) {
                when (page) {
                    AudioPage.Playback -> PlaybackOptions(audio, playback)
                    AudioPage.Timer -> TimerOptions(audio)
                    AudioPage.Equalizer -> EqualizerOptions(audio)
                }
            }
        }
    }
}

@Composable
private fun PlaybackOptions(audio: AudioControl, playback: Playback) {
    var outputMenu by remember { mutableStateOf(false) }
    val systemOutput = stringResource(R.string.audio_output_system)
    val outputs = audio.outputs()
    val output = outputs.firstOrNull { it.id == audio.outputId }?.productName?.toString() ?: systemOutput

    AudioSection(R.string.playback_speed) {
        AudioChoices {
            PLAYBACK_SPEEDS.forEach { option ->
                GlassFilterChip(
                    selected = abs(audio.speed - option) < 0.01f,
                    onClick = { audio.setPlaybackSpeed(option, playback.player) },
                    label = { Text(formatSpeed(option)) },
                )
            }
        }
    }
    AudioSection(R.string.replay_gain) {
        AudioChoices {
            ReplayGainMode.entries.forEach { mode ->
                GlassFilterChip(
                    selected = audio.replayGain == mode,
                    onClick = { audio.setReplayGain(mode) },
                    label = { Text(stringResource(mode.label)) },
                )
            }
        }
    }
    AudioSection(R.string.crossfade) {
        AudioChoices {
            listOf(0, 2, 4, 6, 8, 10).forEach { seconds ->
                GlassFilterChip(
                    selected = audio.crossfadeSeconds == seconds,
                    onClick = { audio.setCrossfade(seconds) },
                    label = {
                        Text(if (seconds == 0) stringResource(R.string.replay_gain_off)
                            else stringResource(R.string.crossfade_time, seconds))
                    },
                )
            }
        }
    }
    AudioSection(R.string.audio_output) {
        Box {
            SecondaryButton(onClick = { outputMenu = true }) {
                Icon(painterResource(R.drawable.speaker), null, Modifier.size(Dimens.icon))
                Spacer(Modifier.width(Dimens.spaceXs))
                Text(output, Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(Dimens.spaceXs))
                Icon(painterResource(R.drawable.chevron_down), null, Modifier.size(Dimens.icon))
            }
            MoreMenu(outputMenu, { outputMenu = false }) {
                ActionMenuItem(systemOutput, R.drawable.speaker) {
                    audio.setOutput(null)
                    outputMenu = false
                }
                outputs.forEach { device ->
                    ActionMenuItem(device.productName.toString(), R.drawable.speaker) {
                        audio.setOutput(device.id)
                        outputMenu = false
                    }
                }
            }
        }
    }
}

@Composable
private fun TimerOptions(audio: AudioControl) {
    val timer = audio.sleepTimer
    var nowElapsed by remember(timer) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(timer) {
        if (timer !is SleepTimerState.Countdown) return@LaunchedEffect
        while (true) {
            nowElapsed = SystemClock.elapsedRealtime()
            delay(1000)
        }
    }
    val status = when (timer) {
        SleepTimerState.Off -> stringResource(R.string.sleep_timer_off)
        SleepTimerState.EndOfTrack -> stringResource(R.string.sleep_end_of_track)
        is SleepTimerState.Countdown ->
            stringResource(R.string.audio_timer_remaining, clockText(timer.remainingMs(nowElapsed)))
    }
    AudioSection(R.string.audio_timer_stop) {
        AudioChoices {
            SLEEP_TIMER_MINUTES.forEach { minutes ->
                GlassFilterChip(
                    selected = false,
                    onClick = { audio.startSleepMinutes(minutes) },
                    label = { Text(stringResource(R.string.sleep_minutes, minutes)) },
                )
            }
            GlassFilterChip(
                selected = timer is SleepTimerState.EndOfTrack,
                onClick = {
                    if (timer is SleepTimerState.EndOfTrack) audio.cancelSleepTimer()
                    else audio.startSleepEndOfTrack()
                },
                label = { Text(stringResource(R.string.sleep_end_of_track)) },
            )
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
        Text(status, Modifier.weight(1f), style = Type.body, color = LocalPalette.current.secondary)
        if (timer != SleepTimerState.Off) {
            QuietButton(onClick = audio::cancelSleepTimer) { Text(stringResource(R.string.cancel)) }
        }
    }
}

@Composable
private fun EqualizerOptions(audio: AudioControl) {
    val palette = LocalPalette.current
    SettingsRow(
        title = stringResource(R.string.equalizer),
        checked = audio.eqEnabled,
        onCheckedChange = audio::setEqualizerEnabled,
    )
    AudioSection(R.string.audio_eq_presets) {
        AudioChoices {
            EqPreset.entries.forEach { preset ->
                GlassFilterChip(
                    selected = audio.activePreset == preset,
                    onClick = { audio.applyPreset(preset) },
                    label = { Text(stringResource(preset.labelRes)) },
                )
            }
        }
    }
    val span = (audio.eqMaxMb - audio.eqMinMb).coerceAtLeast(1).toFloat()
    Column {
        audio.eqBands.forEach { band ->
            val db = (band.levelMb / 100f).roundToInt()
            val dbLabel = stringResource(if (db > 0) R.string.audio_band_gain_positive else R.string.audio_band_gain, db)
            val frequency = formatFreqHz(band.centerFreqHz)
            val fraction = ((band.levelMb - audio.eqMinMb) / span).coerceIn(0f, 1f)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
                Text(frequency, Modifier.weight(1f), style = Type.cap, color = palette.secondary)
                Text(dbLabel, style = Type.cap, color = if (audio.eqEnabled && db != 0) palette.accent else palette.secondary)
            }
            GlassSlider(
                value = fraction,
                onValueChange = { value ->
                    audio.setBandLevel(band.index, (audio.eqMinMb + value * span).roundToInt())
                },
                enabled = audio.eqEnabled,
                modifier = Modifier.semantics {
                    contentDescription = frequency
                    stateDescription = dbLabel
                },
            )
        }
    }
}

@Composable
private fun AudioSection(title: Int, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(title), Modifier.semantics { heading() }, style = Type.body, fontWeight = FontWeight.SemiBold)
        content()
    }
}

@Composable
private fun AudioChoices(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    FlowRow(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
    ) { content() }
}
