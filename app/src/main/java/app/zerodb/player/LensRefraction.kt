package app.zerodb.player

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import app.zerodb.player.ui.theme.LocalPalette
import kotlin.math.ceil

/**
 * Magnifies the middle and bends the content inwards along the rim, with the colours slightly apart.
 * The rim formula follows github.com/bilalgursen/liquid-glass (MIT).
 */
private const val LensShader = """
uniform shader content;
uniform float2 center;
uniform float2 halfSize;
uniform float raised;
uniform float pixel;
uniform float rim;

half4 main(float2 at) {
    float2 local = at - center;
    float radius = min(halfSize.x, halfSize.y);
    float2 spine = halfSize - radius;
    float2 away = local - clamp(local, -spine, spine);
    float reach = length(away);
    float depth = radius - reach;
    if (depth < -pixel) return half4(0.0);

    float2 outward = away / max(reach, 0.001);
    float edge = 1.0 - smoothstep(0.0, radius * 0.5, depth);
    float2 bend = -outward * radius * 0.32 * raised * pow(edge, 1.6);
    float2 base = center + local / (1.0 + 0.11 * raised);
    half4 red = content.eval(base + bend * 1.035);
    half4 green = content.eval(base + bend);
    half4 blue = content.eval(base + bend * 0.965);
    half4 color = half4(red.r, green.g, blue.b, max(red.a, max(green.a, blue.a)));

    // Light from the top left and its echo at the bottom right; a faint dark line in the light theme.
    float facing = abs(dot(outward, normalize(float2(-0.45, -1.0))));
    float line = 1.0 - smoothstep(0.0, 1.5 * pixel, abs(depth - 0.75 * pixel));
    half light = half(line * raised * mix(0.12, 0.55, facing * facing));
    light *= half(mix(0.4, 1.0, rim));
    return color * (1.0 - light) + half4(half3(half(rim) * light), light);
}
"""

/** A selection pill as a lens. Android before 13 has no shaders and only magnifies. */
internal class RefractingLens(
    private val content: GraphicsLayer, private val glass: GraphicsLayer, private val rim: Color,
) {
    private val outline = Path()
    private val shader = if (Build.VERSION.SDK_INT >= 33) RuntimeShader(LensShader) else null

    /**
     * Draws [body] with the part under [pill] seen through the lens.
     * [room] is how far the pill may reach outside the bounds of the scope.
     */
    fun draw(scope: DrawScope, pill: RoundRect, raised: Float, room: Dp, body: () -> Unit) = with(scope) {
        if (raised <= .01f) {
            body()
            return@with
        }
        outline.rewind()
        outline.addRoundRect(pill)
        content.record { body() }
        clipPath(outline, ClipOp.Difference) { drawLayer(content) }
        if (Build.VERSION.SDK_INT < 33 || shader == null) {
            clipPath(outline) { scale(1f + .11f * raised, pivot = outline.getBounds().center) { drawLayer(content) } }
            return@with
        }
        val extra = ceil(room.toPx())
        glass.record(size = IntSize(ceil(size.width + 2 * extra).toInt(), ceil(size.height + 2 * extra).toInt())) {
            translate(extra, extra) { drawLayer(content) }
        }
        refract(shader, pill, raised, extra, density)
        clipPath(outline) { translate(-extra, -extra) { drawLayer(glass) } }
    }

    @RequiresApi(33)
    private fun refract(shader: RuntimeShader, pill: RoundRect, raised: Float, extra: Float, pixel: Float) {
        shader.setFloatUniform("center", (pill.left + pill.right) / 2 + extra, (pill.top + pill.bottom) / 2 + extra)
        shader.setFloatUniform("halfSize", pill.width / 2, pill.height / 2)
        shader.setFloatUniform("raised", raised)
        shader.setFloatUniform("pixel", pixel)
        shader.setFloatUniform("rim", rim.red)
        // The effect keeps the values it was made with, so each frame needs a new one.
        glass.renderEffect = RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
    }
}

@Composable
internal fun rememberRefractingLens(): RefractingLens {
    val content = rememberGraphicsLayer()
    val glass = rememberGraphicsLayer()
    val rim = LocalPalette.current.lensRim
    return remember(content, glass, rim) { RefractingLens(content, glass, rim) }
}
