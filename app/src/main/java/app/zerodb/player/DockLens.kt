package app.zerodb.player

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.ceil

/**
 * Two rays per point, all sizes in dp. The bar with the page behind it passes round the lens without magnification,
 * so the edge of the bar bends in at the rim; the labels are magnified and curl in. Both pictures come in one sheet:
 * the ground above, the labels in the accent colour below.
 *
 * The optics are `tabLens` and `tabFace` of github.com/bilalgursen/liquid-glass, after github.com/unzoid/liquid-glass
 * (MIT, notice in res/raw/liquid_glass_mit.txt).
 */
private const val DockLensShader = """
uniform shader content;
uniform float2 sheet;
uniform float2 center;
uniform float2 halfSize;
uniform float density;
uniform float up;
uniform float swell;
uniform float zoom;
uniform float dark;

half4 picture(float2 p, float row) {
    float2 at = clamp(center + p * density, float2(0.5), sheet - 0.5);
    return content.eval(at + float2(0.0, row * sheet.y));
}
float profile(float within, float band) {
    float t = clamp(within / max(band, 0.0001), 0.0, 1.0);
    return 1.0 - sqrt(t * (2.0 - t));
}
float cover(float d, float px) { return 1.0 - smoothstep(-0.8 * px, 0.8 * px, d); }
float rimLine(float d, float width, float px) {
    float line = 7.0 * (cover(d - width * 0.173, px) + cover(d - width * 0.827, px)) + 16.0 * cover(d - width * 0.5, px);
    return max(line / 30.0 - cover(d, px), 0.0);
}
float3 field(float2 p) {
    float r = min(halfSize.x, halfSize.y);
    float2 v = p - clamp(p, r - halfSize, halfSize - r);
    float l = length(v);
    return float3(l > 0.0001 ? v / l : float2(0.0, -1.0), l - r);
}
half4 seen(float2 p) {
    float3 f = field(p);
    if (f.z >= 0.0) return picture(p, 0.0);
    float within = -f.z;
    float size = 2.0 * min(halfSize.x, halfSize.y);
    float inner = min(60.0, 0.15 * size) * up * profile(within, min(0.1 * size, 20.0) * up);
    float below = 9.0 * swell * profile(within + inner, 36.0);
    half4 ground = picture(p + f.xy * (below * up - inner), 0.0);
    float material = 0.2 * size * up * profile(within, 0.16 * size);
    float curl = 17.5 * up * profile(within + material, 11.2);
    half4 label = picture((p - f.xy * (material + curl)) / zoom, 1.0);
    label.rgb = min(label.rgb + label.a * half(dark * 0.62) * max(ground.rgb - 0.06, half3(0.0)), half3(label.a));
    return label + ground * (1.0 - label.a);
}
half4 lens(float2 p, float2 n, float depth, float px) {
    half4 middle = seen(p);
    if (depth >= 14.0) return middle;
    float2 way = float2(-0.258819 * n.x + 0.965926 * n.y, 0.965926 * n.x + 0.258819 * n.y)
        * (2.0 * min(halfSize.x, halfSize.y) * up / 57.0);
    half4 w1 = seen(p + way);
    half4 c1 = seen(p - way);
    half4 w2 = seen(p + 2.0 * way);
    half4 c2 = seen(p - 2.0 * way);
    half4 w3 = seen(p + 3.0 * way);
    half4 c3 = seen(p - 3.0 * way);
    half3 parted = half3(
        (w1.r + 2.0 * w2.r + 3.0 * w3.r) / 6.0,
        (3.0 * middle.g + 2.0 * (w1.g + c1.g) + w2.g + c2.g) / 9.0,
        (c1.b + 2.0 * c2.b + 3.0 * c3.b) / 6.0);
    middle.rgb = mix(middle.rgb, parted, half((1.0 - depth / 14.0) * smoothstep(0.0, px, depth) * up));
    return middle;
}
// Light from straight above: a faint shade inside the edge, a sheen at the top and the bottom, a thin line on the rim.
float3 finish(float3 color, float2 n, float d, float px) {
    float depth = max(-d, 0.0);
    float flank = 1.0 - abs(n.y);
    float bump = depth < 7.0 ? smoothstep(0.0, 7.0, depth) : 1.0 - smoothstep(7.0, 18.0, depth);
    color *= 1.0 - 0.019 * (max(-n.y, 0.0) * bump + flank * (1.0 - smoothstep(5.0, 17.0, depth)));
    float shine = abs(n.y * n.y * n.y);
    color += (1.0 - color) * mix(0.099, 0.0825, dark) * shine * max(1.0 - depth / 6.0, 0.0);
    return min(color + mix(0.198, 0.275, dark) * shine * rimLine(-d, 1.02, px) / max(cover(d, px), 0.0001), float3(1.0));
}
half4 main(float2 at) {
    if (at.y >= sheet.y) return half4(0.0);
    float2 p = (at - center) / density;
    float px = 1.0 / density;
    float3 f = field(p);
    float2 n = f.xy;
    float d = f.z;
    float fade = min(1.0, up / 0.25);
    float inside = cover(d, px);
    float shade = 0.0;
    if (inside < 1.0) {
        // A soft shadow just past the lower edge and a hairline round the lens.
        float sigma = mix(1.0, 3.0, up);
        float drop = field(p - float2(0.0, 8.0)).z;
        shade = 0.1 * up * (smoothstep(-2.0, 2.0, (drop + 4.0) / sigma) - smoothstep(-2.0, 2.0, drop / sigma));
        float luma = dot(float3(picture(p, 0.0).rgb), float3(0.2126, 0.7152, 0.0722));
        float hair = rimLine(d, 0.85, px) * min(mix(0.38, 0.46, dark) * mix(mix(0.3, 0.0, dark), 1.0, 1.0 - abs(n.y))
            / max(luma, 0.35), 0.9);
        shade += min((1.45 + 0.6 * abs(n.y)) * hair, 0.95) * up * (1.0 - shade);
    }
    if (inside <= 0.0) return half4(0.0, 0.0, 0.0, half(shade * fade));
    float depth = max(-d, 0.0);
    half4 color = lens(p, n, depth, px);
    float weight = up * (1.0 - smoothstep(0.16, 0.4, depth / min(halfSize.x, halfSize.y)));
    float3 lit = finish(float3(color.rgb), n, d, px);
    lit *= 1.0 - min(rimLine(-d, px * 0.9, px) / max(inside, 0.0001), 1.0) * mix(0.16, 0.07 * (1.0 - abs(n.y)), dark);
    color.rgb = min(half3(mix(float3(color.rgb), lit, weight)), half3(color.a));
    return half4(color.rgb * half(inside), color.a * half(inside) + half(shade * (1.0 - inside))) * half(fade);
}
"""

/** Room of the sheet around the bar: the lens is taller than the bar and gets close to its ends. */
private val SideRoom = 32.dp
private val TopRoom = 20.dp
private val BottomRoom = 32.dp

/** The lens the selection of the dock rises into. Android before 13 has no shaders and only magnifies the labels. */
internal class DockLens(private val sheet: GraphicsLayer, private val dark: Boolean) {
    private val shader = if (Build.VERSION.SDK_INT >= 33) RuntimeShader(DockLensShader) else null
    private val outline = Path()
    val bends get() = shader != null

    fun outline(scope: DrawScope, frame: DockFrame): Path = with(scope) {
        val size = Size(frame.width.dp.toPx(), frame.height.dp.toPx())
        val origin = Offset(frame.x.dp.toPx() - size.width / 2, frame.y.dp.toPx() - size.height / 2)
        outline.rewind()
        outline.addRoundRect(RoundRect(Rect(origin, size), CornerRadius(minOf(size.width, size.height) / 2)))
        outline
    }

    /** [ground] draws the page with the bar on it, [labels] hold the tabs in the accent colour. */
    fun draw(scope: DrawScope, frame: DockFrame, labels: GraphicsLayer, ground: DrawScope.() -> Unit) = with(scope) {
        if (frame.up < .002f) return@with
        val zoom = 1f + .16f * frame.size
        if (Build.VERSION.SDK_INT < 33 || shader == null) {
            val path = outline(this, frame)
            clipPath(path) {
                drawRect(Color.White.copy(alpha = .12f * frame.up), topLeft = path.getBounds().topLeft, size = path.getBounds().size)
                scale(zoom, pivot = Offset(frame.x.dp.toPx(), frame.y.dp.toPx())) { drawLayer(labels) }
            }
            return@with
        }
        val left = ceil(SideRoom.toPx())
        val top = ceil(TopRoom.toPx())
        val width = ceil(size.width + 2 * left)
        val height = ceil(size.height + top + BottomRoom.toPx())
        sheet.record(size = IntSize(width.toInt(), 2 * height.toInt())) {
            clipRect(0f, 0f, width, height) { translate(left, top) { ground() } }
            translate(left, top + height) { drawLayer(labels) }
        }
        bend(shader, frame, Size(width, height), Offset(left + frame.x.dp.toPx(), top + frame.y.dp.toPx()), density, zoom)
        translate(-left, -top) { drawLayer(sheet) }
    }

    @RequiresApi(33)
    private fun bend(shader: RuntimeShader, frame: DockFrame, size: Size, center: Offset, density: Float, zoom: Float) {
        shader.setFloatUniform("sheet", size.width, size.height)
        shader.setFloatUniform("center", center.x, center.y)
        shader.setFloatUniform("halfSize", frame.width / 2, frame.height / 2)
        shader.setFloatUniform("density", density)
        shader.setFloatUniform("up", frame.up)
        shader.setFloatUniform("swell", frame.size)
        shader.setFloatUniform("zoom", zoom)
        shader.setFloatUniform("dark", if (dark) 1f else 0f)
        // The effect keeps the values it was made with, so each frame needs a new one.
        sheet.renderEffect = RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
    }
}

@Composable
internal fun rememberDockLens(dark: Boolean): DockLens {
    val sheet = rememberGraphicsLayer()
    return remember(sheet, dark) { DockLens(sheet, dark) }
}
