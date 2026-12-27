package app.zerodb.player.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import app.zerodb.player.R

internal object Type {
    private val inter = FontFamily(
        inter(FontWeight.Light),
        inter(FontWeight.Normal),
        inter(FontWeight.SemiBold),
        inter(FontWeight.Bold),
    )

    val display = style(40, 48, -0.6, FontWeight.SemiBold)
    val h1 = style(34, 40, -0.6, FontWeight.SemiBold)
    val h2 = style(24, 30, -0.4, FontWeight.SemiBold)
    val tagline = style(21, 26, -0.4, FontWeight.SemiBold)
    val h3 = style(18, 24, -0.4, FontWeight.SemiBold)
    val body = style(15, 22, -0.2, FontWeight.Normal)
    val cap = style(13, 18, -0.2, FontWeight.Normal)
    val fine = style(12, 16, -0.2, FontWeight.Normal)
    val duration = cap.copy(fontFeatureSettings = "tnum")

    val typography = Typography(
        displayLarge = display,
        displayMedium = display,
        displaySmall = h1,
        headlineLarge = h1,
        headlineMedium = h2,
        headlineSmall = tagline,
        titleLarge = h3,
        titleMedium = body.copy(fontWeight = FontWeight.SemiBold),
        titleSmall = cap.copy(fontWeight = FontWeight.SemiBold),
        bodyLarge = body,
        bodyMedium = body,
        bodySmall = cap,
        labelLarge = body.copy(fontWeight = FontWeight.SemiBold),
        labelMedium = cap,
        labelSmall = fine,
    )

    private fun inter(weight: FontWeight) = Font(
        R.font.inter,
        weight,
        variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)),
    )

    private fun style(size: Int, lineHeight: Int, tracking: Double, weight: FontWeight) = TextStyle(
        fontFamily = inter,
        fontWeight = weight,
        fontSize = size.sp,
        lineHeight = lineHeight.sp,
        letterSpacing = tracking.sp,
    )
}
