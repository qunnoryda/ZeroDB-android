package app.zerodb.player

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.Type

/** Choices of "My wave": what the listener is doing, what they know and their mood. */
@Composable
internal fun WaveSheet(wave: Wave, canStart: Boolean, dismiss: () -> Unit) {
    GlassSheet(stringResource(R.string.home_wave), dismiss, R.drawable.settings) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceSm),
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
            WaveChoice(R.string.wave_activity, WaveActivity.entries, wave.settings.activity, { it.label }) {
                wave.settings = wave.settings.copy(activity = it)
            }
            WaveChoice(R.string.wave_familiarity, WaveFamiliarity.entries, wave.settings.familiarity, { it.label }) {
                wave.settings = wave.settings.copy(familiarity = it)
            }
            WaveChoice(R.string.wave_mood, WaveMood.entries, wave.settings.mood, { it.label }) {
                wave.settings = wave.settings.copy(mood = it)
            }
            if (wave.dislikes > 0) QuietButton(onClick = { wave.forgetDislikes() }) {
                Icon(painterResource(R.drawable.dislike), null, Modifier.size(Dimens.icon))
                Spacer(Modifier.width(Dimens.spaceXs))
                Text(stringResource(R.string.wave_forget_dislikes, wave.dislikes))
            }
            if (!wave.active) PrimaryButton(onClick = {
                wave.start()
                dismiss()
            }, modifier = Modifier.fillMaxWidth(), enabled = canStart && !wave.loading) {
                Text(stringResource(R.string.home_wave_play))
            }
        }
    }
}

/** One group of chips. Tapping the selected chip clears the choice. */
@Composable
private fun <T> WaveChoice(title: Int, options: List<T>, selected: T?, label: (T) -> Int, select: (T?) -> Unit) {
    // The chips bring their own space above and below: they are 48 dp to the touch.
    Column {
        Text(stringResource(title), Modifier.semantics { heading() }, style = Type.cap,
            color = LocalPalette.current.secondary)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
            options.forEach { option ->
                GlassFilterChip(
                    selected = option == selected,
                    onClick = { select(if (option == selected) null else option) },
                    label = { Text(stringResource(label(option))) },
                )
            }
        }
    }
}
