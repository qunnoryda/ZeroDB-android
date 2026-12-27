package app.zerodb.player

import android.app.LocaleManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.compose.runtime.compositionLocalOf
import androidx.core.content.edit
import java.util.Locale
import kotlin.math.abs

enum class AppLanguage(val tag: String?, val labelRes: Int) {
    System(null, R.string.system),
    Russian("ru", R.string.lang_russian),
    English("en", R.string.lang_english);

    companion object {
        fun restore(saved: String?): AppLanguage =
            entries.find { it.name.equals(saved, ignoreCase = true) || it.tag == saved } ?: System
    }
}

data class BackdropSettings(
    val enabled: Boolean = true,
    val opacity: Float = DEFAULT_OPACITY,
    val tone: Float = DEFAULT_TONE,
) {
    val isDefault: Boolean
        get() = enabled && abs(opacity - DEFAULT_OPACITY) < 0.005f && abs(tone - DEFAULT_TONE) < 0.005f

    companion object {
        const val DEFAULT_OPACITY = 0.50f
        const val DEFAULT_TONE = 0f

        fun clamp(enabled: Boolean, opacity: Float, tone: Float) = BackdropSettings(
            enabled = enabled,
            opacity = if (opacity.isFinite()) opacity.coerceIn(0f, 1f) else DEFAULT_OPACITY,
            tone = if (tone.isFinite()) tone.coerceIn(-0.5f, 0.5f) else DEFAULT_TONE,
        )

        fun restore(prefs: SharedPreferences): BackdropSettings = clamp(
            enabled = prefs.getBoolean("blur_enabled", true),
            opacity = prefs.getFloat("blur_opacity", DEFAULT_OPACITY),
            tone = prefs.getFloat("blur_tone", DEFAULT_TONE),
        )
    }

    fun save(prefs: SharedPreferences) {
        prefs.edit {
            putBoolean("blur_enabled", enabled)
            putFloat("blur_opacity", opacity)
            putFloat("blur_tone", tone)
        }
    }
}

val LocalBackdropSettings = compositionLocalOf { BackdropSettings() }
/** The bottom dock shows larger icons without captions. */
internal val LocalDockIconsOnly = compositionLocalOf { false }
internal const val DOCK_ICONS_ONLY = "dock_icons_only"
internal val LocalPlaylistInsertPosition = compositionLocalOf { PlaylistInsertPosition.End }
internal const val PLAYLIST_INSERT_POSITION = "playlist_insert_position"

fun backdropImageAlpha(settings: BackdropSettings): Float =
    if (!settings.enabled) 0f else (0.15f + settings.opacity.coerceIn(0f, 1f) * 0.85f).coerceIn(0f, 1f)

fun backdropToneOverlayAlpha(settings: BackdropSettings): Float =
    if (!settings.enabled) 0f else (abs(settings.tone.coerceIn(-0.5f, 0.5f)) * 0.65f).coerceIn(0f, 0.4f)

fun applyAppLanguage(context: Context, language: AppLanguage) {
    val prefs = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    prefs.edit { putString("language", language.name) }
    if (Build.VERSION.SDK_INT >= 33) {
        val manager = context.getSystemService(LocaleManager::class.java)
        manager?.applicationLocales = if (language.tag == null) {
            LocaleList.getEmptyLocaleList()
        } else {
            LocaleList.forLanguageTags(language.tag)
        }
    }
}

fun wrapContextWithLanguage(base: Context): Context {
    if (Build.VERSION.SDK_INT >= 33) return base
    val prefs = base.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    val language = AppLanguage.restore(prefs.getString("language", null))
    val tag = language.tag ?: return base
    val locale = Locale.forLanguageTag(tag)
    Locale.setDefault(locale)
    val config = Configuration(base.resources.configuration)
    config.setLocale(locale)
    return base.createConfigurationContext(config)
}
