package app.zerodb.player

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.RenderEffect as ComposeRenderEffect

/** Blur of the page behind the glass in dp: 30 % of the plain frosted glass. */
internal const val DockGlassBlur = 3.6f

/**
 * The edge is a convex squircle, the ray from above is refracted by Snell's law. A veil in the colour of
 * the surface keeps the labels readable. All sizes inside are in dp.
 */
private const val BentGlassShader = """
uniform shader content;
uniform float2 sheet;
uniform float density;
uniform float4 first;
uniform float4 second;
uniform float corner;
uniform float4 neck;
uniform float neckY;
uniform float3 veil;

const float BEZEL = 22.0;
const float RISE = 22.0;
const float BASE = 6.0;

// Depth under the edge of the glass: both pieces and the neck between them.
float plate(float2 p, float4 box) {
    float r = min(corner, min(box.z, box.w));
    float2 q = abs(p - box.xy) - box.zw + r;
    return r - length(max(q, float2(0.0))) - min(max(q.x, q.y), 0.0);
}
float depthAt(float2 p) {
    float depth = max(plate(p, first), plate(p, second));
    if (neck.z > 0.0) {
        float along = (p.x - neck.x) / (neck.y - neck.x);
        if (along > 0.0 && along < 1.0) {
            depth = max(depth, neck.z - 3.0 * along * (1.0 - along) * neck.w - abs(p.y - neckY));
        }
    }
    return depth;
}
// How far a ray that falls straight down lands from its place under glass with this index.
float shift(float t, float index) {
    float away = 1.0 - t;
    float height = pow(max(1.0 - away * away * away * away, 0.0001), 0.25);
    float slope = away * away * away / (height * height * height) * RISE / BEZEL;
    float fall = atan(slope);
    float bent = asin(sin(fall) / index);
    return (height * RISE + BASE) * tan(fall - bent);
}
half4 page(float2 p) { return content.eval(clamp(p * density, float2(0.5), sheet - 0.5)); }

half4 main(float2 at) {
    float2 p = at / density;
    float depth = depthAt(p);
    float t = clamp(depth / BEZEL, 0.0, 1.0);
    float2 inwards = float2(0.0);
    float3 color;
    if (t >= 1.0) color = float3(page(p).rgb);
    else {
        float2 slope = float2(depthAt(p + float2(0.5, 0.0)) - depthAt(p - float2(0.5, 0.0)),
            depthAt(p + float2(0.0, 0.5)) - depthAt(p - float2(0.0, 0.5)));
        inwards = slope / max(length(slope), 0.0001);
        color = float3(page(p + inwards * shift(t, 1.46)).r, page(p + inwards * shift(t, 1.5)).g,
            page(p + inwards * shift(t, 1.54)).b);
    }
    float luma = dot(color, float3(0.2126, 0.7152, 0.0722));
    color = clamp(mix(float3(luma), color, 1.25), 0.0, 1.0);
    // The edge stays vivid, the middle under the labels is covered more.
    float middle = smoothstep(0.3, 1.0, t);
    color = mix(color, veil, mix(0.25, 0.51, middle));
    color = mix(color, float3(1.0), 0.08 * (1.0 - p.y * density / sheet.y));
    // The thick edge gathers light, more on the sides that face it.
    float edge = pow(1.0 - t, 4.0);
    float facing = abs(dot(inwards, normalize(float2(0.6, 1.0))));
    color += (1.0 - color) * edge * mix(0.05, 0.22, facing * facing);
    return half4(half3(color), 1.0);
}
"""

/** Edges of the dock in dp: see [BentGlass.effect]. */
internal class GlassOutline(
    val first: Rect,
    /** Without a radius the ends are round. */
    val corner: Float = 1000f,
    /** The second piece of glass; far away when there is none. */
    val second: Rect = Rect(-2000f, 0f, -1900f, 50f),
    /** The neck: its ends, half of its height at the ends and how much of that it loses towards the middle. */
    val neckStart: Float = 0f, val neckEnd: Float = 0f, val neckHalf: Float = 0f, val neckPinch: Float = 0f, val neckY: Float = 0f,
)

@RequiresApi(33)
internal class BentGlass(private val veil: Color, blur: Float) {
    private val shader = RuntimeShader(BentGlassShader)
    private val frost = RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP)

    /** [width] and [height] are in pixels. */
    fun effect(width: Float, height: Float, density: Float, outline: GlassOutline): ComposeRenderEffect = with(outline) {
        shader.setFloatUniform("sheet", width, height)
        shader.setFloatUniform("density", density)
        shader.setFloatUniform("first", first.center.x, first.center.y, first.width / 2, first.height / 2)
        shader.setFloatUniform("second", second.center.x, second.center.y, second.width / 2, second.height / 2)
        shader.setFloatUniform("corner", corner)
        shader.setFloatUniform("neck", minOf(neckStart, neckEnd), maxOf(neckStart, neckEnd), neckHalf, neckPinch)
        shader.setFloatUniform("neckY", neckY)
        shader.setFloatUniform("veil", veil.red, veil.green, veil.blue)
        // The effect keeps the values it was made with, so a changed outline needs a new one.
        val bend = RenderEffect.createRuntimeShaderEffect(shader, "content")
        RenderEffect.createChainEffect(bend, frost).asComposeRenderEffect()
    }
}
