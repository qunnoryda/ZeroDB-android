package app.zerodb.player

import androidx.media3.common.C
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import java.util.Locale
import kotlin.math.log10

internal enum class ReplayGainMode(val label: Int) {
    Off(R.string.replay_gain_off), Track(R.string.replay_gain_track), Album(R.string.replay_gain_album),
}

internal fun replayGainDb(mode: ReplayGainMode, tags: Map<String, String>): Double {
    if (mode == ReplayGainMode.Off) return 0.0
    val stems = if (mode == ReplayGainMode.Album) listOf("ALBUM", "TRACK") else listOf("TRACK")
    for (stem in stems) {
        val value = tags["REPLAYGAIN_${stem}_GAIN"]?.trim()?.substringBefore(' ')?.toDoubleOrNull()
            ?.takeIf(Double::isFinite) ?: continue
        val peak = tags["REPLAYGAIN_${stem}_PEAK"]?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
        val limited = if (peak == null) value else minOf(value, -20.0 * log10(peak))
        return limited.coerceIn(-30.0, 12.0)
    }
    return 0.0
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun replayGainTags(tracks: Tracks): Map<String, String> = buildMap {
    for (group in tracks.groups) {
        if (group.type != C.TRACK_TYPE_AUDIO || !group.isSelected) continue
        for (index in 0 until group.length) {
            if (!group.isTrackSelected(index)) continue
            val metadata = group.getTrackFormat(index).metadata ?: continue
            for (entry in 0 until metadata.length()) {
                when (val tag = metadata[entry]) {
                    is VorbisComment -> put(tag.key.uppercase(Locale.ROOT), tag.value)
                    is TextInformationFrame -> {
                        val key = tag.description?.uppercase(Locale.ROOT) ?: continue
                        tag.values.firstOrNull()?.let { put(key, it) }
                    }
                }
            }
        }
    }
}
