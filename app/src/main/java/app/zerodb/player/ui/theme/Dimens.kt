package app.zerodb.player.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

internal object Dimens {
    val radiusSmall = 8.dp
    val radiusMedium = 11.dp
    val radiusLarge = 18.dp

    val spaceXs = 8.dp
    val spaceSm = 12.dp
    val spaceMd = 16.dp
    val spaceLg = 24.dp
    val spaceXl = 32.dp
    val screenInset = spaceMd

    val trackRow = 48.dp
    val trackCover = 40.dp
    val touchTarget = 48.dp
    val icon = 20.dp

    val shapes = Shapes(
        extraSmall = RoundedCornerShape(radiusSmall),
        small = RoundedCornerShape(radiusMedium),
        medium = RoundedCornerShape(radiusLarge),
        large = RoundedCornerShape(radiusLarge),
        extraLarge = RoundedCornerShape(radiusLarge),
    )
}
