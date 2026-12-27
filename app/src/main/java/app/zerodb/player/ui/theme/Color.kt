package app.zerodb.player.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

internal val CoverShadow = Color(0x38000000)
internal val LocalPalette = staticCompositionLocalOf { Palette(dark = true) }

// theme.slint uses RRGGBBAA, Compose uses AARRGGBB.
internal class Palette(dark: Boolean) {
    val canvas = if (dark) Color(0xFF1D1D1F) else Color(0xFFF5F5F7)
    val surface = if (dark) Color(0xFF272729) else Color(0xFFFFFFFF)
    val hover = if (dark) Color(0xFF2C2C2E) else Color(0xFFEBEBED)
    val selected = if (dark) Color(0xFF3A2F2B) else Color(0xFFF7E5DE)
    val text = if (dark) Color(0xFFF5F5F7) else Color(0xFF1D1D1F)
    val secondary = if (dark) Color(0xFFA1A1A6) else Color(0xFF6E6E73)
    val accent = if (dark) Color(0xFFF0A48D) else Color(0xFF8C3826)
    val onAccent = if (dark) Color(0xFF1D1D1F) else Color(0xFFFFFFFF)
    val outline = if (dark) Color(0xFF6E6E73) else Color(0xFF86868B)
    val rule = if (dark) Color(0xFF38383A) else Color(0xFFD2D2D7)
    val hairline = if (dark) Color(0xFF323234) else Color(0xFFE0E0E0)
    val error = if (dark) Color(0xFFFFA4AF) else Color(0xFF962B36)
    val disabledFg = if (dark) Color(0xFF6E6E73) else Color(0xFF8E8E93)
    val disabledBg = if (dark) Color(0xFF2C2C2E) else Color(0xFFE8E8ED)
    val glassPressed = if (dark) Color(0x21FFFFFF) else Color(0x17000000)
    val glassSelected = if (dark) Color(0x24F0A48D) else Color(0x1A8C3826)
    val glassCard = if (dark) Color(0x0FFFFFFF) else Color(0x73FFFFFF)

    // Glassy in theme.slint: control plates, the selected pill and the moving lens.
    val track = if (dark) Color(0x14FFFFFF) else Color(0x0D000000)
    val trackRim = if (dark) Color(0x14FFFFFF) else Color(0x0A000000)
    // Brighter than #404040 on the desktop: on a phone card that value is hard to tell from an unselected chip.
    val pill = if (dark) Color(0xFF545457) else Color(0xFFFFFFFF)
    val lensAlpha = if (dark) .17f else 1f
    val lensRim = if (dark) Color.White else Color.Black
    val lensRimAlpha = if (dark) .16f else .07f

    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = accent, onPrimary = onAccent,
        primaryContainer = selected, onPrimaryContainer = accent,
        inversePrimary = if (dark) Color(0xFF8C3826) else Color(0xFFF0A48D),
        secondary = accent, onSecondary = onAccent,
        secondaryContainer = selected, onSecondaryContainer = accent,
        tertiary = accent, onTertiary = onAccent,
        tertiaryContainer = selected, onTertiaryContainer = accent,
        background = canvas, onBackground = text, surface = surface, onSurface = text,
        surfaceVariant = hover, onSurfaceVariant = secondary, surfaceTint = surface,
        surfaceBright = surface, surfaceDim = canvas,
        surfaceContainerLowest = canvas, surfaceContainerLow = surface,
        surfaceContainer = surface, surfaceContainerHigh = surface, surfaceContainerHighest = hover,
        inverseSurface = text, inverseOnSurface = canvas,
        outline = outline, outlineVariant = rule,
        error = error, onError = onAccent, errorContainer = error, onErrorContainer = onAccent,
    )
}
