package app.submarine.ui

import android.graphics.RuntimeShader
import android.os.Build
import android.util.LruCache
import androidx.annotation.RequiresApi
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntSize
import app.submarine.core.GlassStyle
import app.submarine.core.VaultState
import kotlin.math.ceil
import kotlin.math.roundToInt

internal val LocalGlassStyle=staticCompositionLocalOf { GlassStyle.CLASSIC }
internal val supportsLiquidGlass get()=Build.VERSION.SDK_INT>=33

internal fun GlassStyle.forDevice():GlassStyle = if(supportsLiquidGlass) this else GlassStyle.CLASSIC

internal fun VaultState.activeInterfaceBlur():Float {
    if(!interfaceBlurEnabled || Build.VERSION.SDK_INT<31) return 0f
    return if(glassStyle.forDevice()==GlassStyle.CLASSIC) interfaceBlur else interfaceBlur.coerceAtLeast(1f)
}

internal data class PanelBackdropPass(val viewport:IntSize,val bleed:Int,val effect:RenderEffect,val shadesTint:Boolean)
private data class LensKey(val extra:Boolean,val size:Size,val bleed:Int,val bend:Float,val scatter:Float,val blur:Float?,val softenAfterRefraction:Boolean,
    val cornerRadius:Float?,val reflections:Boolean,val refractionDepth:Float?,val corners:RoundRect?,
    val joinAbove:Boolean,val joinBelow:Boolean,val panelTint:Color)
private val glassEffects=LruCache<LensKey,RenderEffect>(48)

internal fun panelBackdropPass(size:Size,pixelsPerDp:Float,blurPixels:Float,style:GlassStyle,
    minimumBlurPixels:Float=0f,cornerRadius:Float?=null,reflections:Boolean=false,
    refractionDepthDp:Float?=null,corners:RoundRect?=null,joinAbove:Boolean=false,joinBelow:Boolean=false,
    panelTint:Color=Color.Transparent):PanelBackdropPass {
    val (bend,scatter)=when(style) {
        GlassStyle.CLASSIC -> 0f to 0f
        GlassStyle.SOFT -> 4f to 0f
        GlassStyle.MEDIUM -> 10f to 2f
        GlassStyle.STRONG -> 17f to 6f
        GlassStyle.EXTRA -> 24f to 2f
    }
    val displacement=minOf(bend,refractionDepthDp ?: bend)*pixelsPerDp
    val blur=maxOf(blurPixels,minimumBlurPixels,.1f)
    val softenAfterRefraction=minimumBlurPixels>0f
    val softness=scatter*pixelsPerDp
    val lensBlur=if(style==GlassStyle.SOFT) blur else minimumBlurPixels.takeIf { softenAfterRefraction }
    val blurBleed=2*(if(style==GlassStyle.CLASSIC) blur else lensBlur ?: 0f)
    val bleed=ceil(blurBleed+displacement+2*softness).toInt()
    val viewport=IntSize(size.width.roundToInt()+2*bleed,size.height.roundToInt()+2*bleed)
    val lens=if(style!=GlassStyle.CLASSIC && supportsLiquidGlass && size.width>0f && size.height>0f) {
        val extra=style==GlassStyle.EXTRA
        val key=LensKey(extra,size,bleed,displacement,softness,lensBlur,softenAfterRefraction,cornerRadius,reflections,
            refractionDepthDp?.times(pixelsPerDp),corners.takeIf { extra },extra && joinAbove,extra && joinBelow,panelTint)
        glassEffects.get(key) ?: runCatching { glassEffect(key) }.getOrNull()?.also { glassEffects.put(key,it) }
    } else null
    return PanelBackdropPass(viewport,bleed,lens ?: BlurEffect(blur,blur,TileMode.Decal),shadesTint=lens!=null)
}

@RequiresApi(33)
private fun glassEffect(key:LensKey):RenderEffect {
    val shader=RuntimeShader(if(key.extra) EXTRA_GLASS_SHADER else LIQUID_GLASS_SHADER)
    shader.setFloatUniform("panelSize",key.size.width,key.size.height)
    shader.setFloatUniform("margin",key.bleed.toFloat())
    shader.setFloatUniform("bend",key.bend)
    shader.setFloatUniform("scatter",key.scatter)
    if(key.extra) {
        val corners=key.corners
        val radius=key.cornerRadius ?: 0f
        shader.setFloatUniform("cornerRadii",corners?.topLeftCornerRadius?.x ?: radius,
            corners?.topRightCornerRadius?.x ?: radius,corners?.bottomRightCornerRadius?.x ?: radius,
            corners?.bottomLeftCornerRadius?.x ?: radius)
        shader.setFloatUniform("joinedEdges",if(key.joinAbove) 1f else 0f,if(key.joinBelow) 1f else 0f)
    } else {
        shader.setFloatUniform("cornerRadius",key.cornerRadius ?: -1f)
    }
    shader.setFloatUniform("reflections",if(key.reflections) 1f else 0f)
    shader.setFloatUniform("refractionDepth",key.refractionDepth ?: 0f)
    shader.setColorUniform("panelTint",key.panelTint.toArgb())
    val lens=android.graphics.RenderEffect.createRuntimeShaderEffect(shader,"scene")
    val effect=key.blur?.let { blur ->
        val smoothing=android.graphics.RenderEffect.createBlurEffect(blur,blur,android.graphics.Shader.TileMode.DECAL)
        // Blur the refracted result so the lens does not sample the straight edge of a blur intermediate.
        if(key.softenAfterRefraction) android.graphics.RenderEffect.createChainEffect(smoothing,lens)
        else android.graphics.RenderEffect.createChainEffect(lens,smoothing)
    } ?: lens
    return effect.asComposeRenderEffect()
}

@RequiresApi(33)
internal fun submarineRimEffect(size:Size,rimPixels:Float):RenderEffect? = runCatching {
    val shader=RuntimeShader(SUBMARINE_RIM_SHADER)
    shader.setFloatUniform("panelSize",size.width,size.height)
    shader.setFloatUniform("rimWidth",rimPixels)
    android.graphics.RenderEffect.createRuntimeShaderEffect(shader,"scene").asComposeRenderEffect()
}.getOrNull()

private const val SUBMARINE_RIM_SHADER="""
    uniform shader scene;
    uniform float2 panelSize;
    uniform float rimWidth;

    half4 main(float2 p) {
        half4 original = scene.eval(p);
        float2 delta = p - panelSize * 0.5;
        float radius = length(delta);
        float edgeDistance = min(panelSize.x, panelSize.y) * 0.5 - radius;
        if (edgeDistance < 0.0 || edgeDistance >= rimWidth) return original;
        float edge = 1.0 - smoothstep(0.0, rimWidth, edgeDistance);
        float2 normal = delta / max(0.001, radius);
        float2 tangent = float2(-normal.y, normal.x);
        float2 ray = p - normal * rimWidth * (1.8 + 1.6 * edge);
        float2 split = (normal * 0.56 + tangent * 0.83) * rimWidth * (1.8 + 1.6 * edge);
        half4 center = scene.eval(ray);
        half4 red = scene.eval(ray - split);
        half4 blue = scene.eval(ray + split);
        half3 dispersed = min(half3(red.r, center.g, blue.b), half3(center.a));
        float light = max(dot(normal, float2(-0.49, -0.87)), 0.0);
        return mix(original, half4(dispersed, center.a), half(edge * (0.56 + light * 0.39)));
    }
"""

private const val GLASS_SURFACE_SHADER="""
    layout(color) uniform half4 panelTint;

    half4 tintSurface(half4 background) {
        return half4(panelTint.rgb * panelTint.a, panelTint.a) + background * (1.0 - panelTint.a);
    }

    float contourWidth(float bend) {
        return clamp(bend * 0.115, 1.8, 7.5);
    }

    float volumeContour(float distanceFromEdge, float bend, float facing, float horizontal,
        float reflectedLight, float transmittedLight) {
        float width = contourWidth(bend);
        float contour = 1.0 - smoothstep(width * 0.22, width, distanceFromEdge);
        float lightAcross = clamp(0.78 - 0.22 * horizontal, 0.56, 1.0);
        float lightSide = max(facing, 0.0);
        float direct = 0.055 + 0.27 * lightSide * lightSide * lightAcross + 0.055 * reflectedLight;
        float bounce = smoothstep(0.02, 0.27, reflectedLight - transmittedLight)
            * (0.09 + 0.16 * max(-facing, 0.0));
        return contour * (direct + bounce);
    }

    float innerBevelShade(float distanceFromEdge, float bend, float facing) {
        float width = contourWidth(bend);
        float bevel = smoothstep(width * 0.24, width * 0.82, distanceFromEdge)
            * (1.0 - smoothstep(width * 0.82, width * 1.95, distanceFromEdge));
        float shade = bevel * (0.06 + 0.13 * max(-facing, 0.0));
        // A tinted panel shares the bevel's material; keep the inner shadow shallow.
        return shade * (1.0 - 0.62 * panelTint.a);
    }
"""

private const val EXTRA_GLASS_SHADER="""
    uniform shader scene;
    uniform float2 panelSize;
    uniform float margin;
    uniform float bend;
    uniform float scatter;
    uniform float4 cornerRadii;
    uniform float2 joinedEdges;
    uniform float refractionDepth;
    uniform float reflections;

    $GLASS_SURFACE_SHADER

    half4 main(float2 p) {
        float2 halfSize = max(panelSize * 0.5, float2(1.0));
        float2 delta = p - float2(margin) - halfSize;
        float radius = delta.y < 0.0 ? (delta.x < 0.0 ? cornerRadii.x : cornerRadii.y)
            : (delta.x < 0.0 ? cornerRadii.w : cornerRadii.z);
        radius = clamp(radius, 0.0, min(halfSize.x, halfSize.y));
        float2 q = abs(delta) - halfSize + float2(radius);
        float2 corner = max(q, float2(0.0));
        float cornerLength = length(corner);
        float edgeDistance = radius - cornerLength - min(max(q.x, q.y), 0.0);
        float reach = clamp(bend * 1.65, 1.0, max(1.0, min(halfSize.x, halfSize.y) * 0.88));
        if (reflections > 0.0) reach *= 0.51;
        if (refractionDepth > 0.0) reach = min(reach, refractionDepth);
        float rim = 1.0 - smoothstep(0.0, reach, edgeDistance);

        half4 color = scene.eval(p) * 0.5
            + (scene.eval(p + float2(scatter, scatter)) + scene.eval(p - float2(scatter, scatter))) * 0.25;
        if (rim <= 0.0) return tintSurface(color);

        // The signed-distance gradient turns with the outline, even at rounded corners.
        float2 normal = q.x > q.y ? float2(sign(delta.x), 0.0) : float2(0.0, sign(delta.y));
        if (cornerLength > 0.001) normal = corner * sign(delta) / cornerLength;
        // A joined bubble has an optical edge along the exposed sides, with no lip across the join.
        float seam = delta.y < 0.0 ? joinedEdges.x : joinedEdges.y;
        float exposed = 1.0 - seam * smoothstep(0.25, 0.92, abs(normal.y));
        rim *= exposed;
        float2 tangent = float2(-normal.y, normal.x);
        float shift = min(bend, reach * 0.58) * rim * rim;
        float2 through = p - normal * shift;
        float spread = (scatter + shift * 0.17) * rim;
        half4 center = scene.eval(through);
        half4 warm = scene.eval(through - normal * spread);
        half4 cool = scene.eval(through + normal * spread);
        half3 dispersed = min(half3(warm.r, center.g, cool.b), half3(center.a));
        center.rgb = mix(center.rgb, dispersed, half(rim * 0.66));
        color = mix(color, center, half(smoothstep(0.0, 0.55, rim)));

        float reflectionDepth = bend * (0.25 + 0.69 * (1.0 - rim));
        float curved = smoothstep(0.0, max(1.0, radius * 0.20), min(corner.x, corner.y));
        if (radius > 0.0) {
            // Reverse the exterior strip across the bevel. Curved normals carry its color around the end of the glass.
            float bevelWidth = max(1.0, min(reach * 0.78, radius * 0.85));
            float depth = clamp(edgeDistance / bevelWidth, 0.0, 1.0);
            float folded = bend * mix(0.65, 0.90, curved) * depth * (2.0 - depth);
            reflectionDepth = mix(reflectionDepth, folded, 1.0 - smoothstep(0.78, 1.0, depth));
        }
        float2 reflection = p + normal * (max(edgeDistance, 0.0) + reflectionDepth);
        float2 along = tangent * (scatter + bend * mix(0.08, 0.15, curved));
        half4 reflected = (scene.eval(reflection - along) + scene.eval(reflection + along)) * 0.5;
        float facing = dot(normal, float2(-0.45, -0.893));
        float reflectance = radius > 0.0
            ? rim * rim * (0.28 + 0.12 * facing + curved * 0.28)
            : rim * rim * rim * (0.34 + 0.18 * facing);
        color = mix(color, reflected + color * half(1.0 - reflected.a), half(reflectance));

        float edge = exposed * (1.0 - smoothstep(0.0, max(1.0, min(reach * 0.16, scatter * 2.2)), edgeDistance));
        float light = clamp(dot(float3(reflected.rgb), float3(0.21, 0.72, 0.07)), 0.0, 1.0);
        float glint = edge * edge * (0.09 + max(facing, 0.0) * (0.28 + light * 0.24));
        float shade = max(-facing, 0.0) * rim * rim * 0.22;
        if (reflections > 0.0) {
            // Gloss follows the lit part of the bevel; the far side catches local color from the scene.
            float bevel = exposed * (1.0 - smoothstep(0.0, reach * 0.48, edgeDistance));
            float upperLight = max(facing, 0.0);
            float transmittedLight = dot(float3(center.rgb), float3(0.21, 0.72, 0.07));
            float sceneBounce = max(-facing, 0.0) * smoothstep(0.02, 0.26, light - transmittedLight);
            color.rgb = mix(color.rgb, min(reflected.rgb, half3(color.a)), half(bevel * sceneBounce * 0.54));
            glint = bevel * upperLight * (0.065 + light * 0.22);
            glint += (1.0 - glint) * exposed * volumeContour(
                edgeDistance, bend, facing, delta.x / halfSize.x, light, transmittedLight);
            shade = max(-facing, 0.0) * bevel * 0.12 + exposed * innerBevelShade(edgeDistance, bend, facing);
        }
        color = tintSurface(color);
        color.rgb = mix(color.rgb * half(1.0 - shade), half3(color.a), half(glint));
        return color;
    }
"""

private const val LIQUID_GLASS_SHADER="""
    uniform shader scene;
    uniform float2 panelSize;
    uniform float margin;
    uniform float bend;
    uniform float scatter;
    uniform float cornerRadius;
    uniform float reflections;
    uniform float refractionDepth;

    $GLASS_SURFACE_SHADER

    half4 main(float2 p) {
        float2 halfSize = max(panelSize * 0.5, float2(1.0));
        float2 delta = p - float2(margin) - halfSize;
        float2 remaining = halfSize - abs(delta);
        float reach = clamp(min(halfSize.x, halfSize.y) * 0.72, 6.0, 52.0);
        float distanceFromEdge = min(remaining.x, remaining.y);
        if (cornerRadius >= 0.0) {
            float2 q = abs(delta) - halfSize + float2(cornerRadius);
            distanceFromEdge = cornerRadius - length(max(q, float2(0.0))) - min(max(q.x, q.y), 0.0);
        }
        if (cornerRadius >= 0.0) {
            // Spread the same displacement across a wider rim instead of folding it over itself.
            reach = max(reach, bend * 1.1);
        }
        if (refractionDepth > 0.0) reach = min(reach, refractionDepth);
        float rim = 1.0 - smoothstep(0.0, reach, distanceFromEdge);
        // A smooth falloff avoids a visible inner seam when the lens reaches the flat centre.
        float shift = bend * rim * rim;
        float2 unit = delta / halfSize;
        float2 direction = unit / max(length(unit), 0.001);
        float2 samplePoint = p - direction * shift;
        half4 color = scene.eval(samplePoint);
        if (scatter > 0.0) {
            float radius = scatter * (0.65 + rim);
            half4 axial = scene.eval(samplePoint + float2(radius, 0.0))
                + scene.eval(samplePoint - float2(radius, 0.0))
                + scene.eval(samplePoint + float2(0.0, radius))
                + scene.eval(samplePoint - float2(0.0, radius));
            color = color * 0.4 + axial * 0.15;
        }
        float glint = 0.0;
        float shade = 0.0;
        if (reflections > 0.0 && rim > 0.0) {
            float normalBlend = smoothstep(-2.0, 2.0, remaining.y - remaining.x);
            float2 edgeNormal = normalize(mix(float2(0.0, sign(delta.y)), float2(sign(delta.x), 0.0), normalBlend));
            if (cornerRadius > 0.0) {
                float2 corner = max(float2(cornerRadius) - remaining, float2(0.0));
                if (length(corner) > 0.001) edgeNormal = normalize(corner) * sign(delta);
            }
            float2 tangent = float2(-edgeNormal.y, edgeNormal.x);
            float feather = 1.0 - smoothstep(0.0, reach * 0.66, distanceFromEdge);
            float upperLeft = clamp(0.63 - unit.y * 0.19 - unit.x * 0.11, 0.24, 0.91);
            // Reflect the scene beyond the bevel and soften the reflected image along the rim.
            float2 reflected = p + edgeNormal * bend * (0.32 + feather * 0.48) + tangent * bend * 0.12;
            float2 spread = tangent * (0.5 + bend * 0.10);
            half4 reflex = scene.eval(reflected) * 0.52
                + (scene.eval(reflected - spread) + scene.eval(reflected + spread)) * 0.24;
            float transmittedLight = dot(float3(color.rgb), float3(0.21, 0.72, 0.07));
            color = mix(color, reflex, half(upperLeft * feather * feather));
            // A narrow bevel remains perceptible over dark, low-contrast backgrounds.
            float facing = dot(edgeNormal, float2(-0.49, -0.87));
            float width = clamp(reach * 0.28, 2.5, 10.0);
            float bevel = 1.0 - smoothstep(0.0, width, distanceFromEdge);
            float sceneLight = dot(float3(reflex.rgb), float3(0.21, 0.72, 0.07));
            glint = max(facing, 0.0) * bevel * bevel * mix(0.16, 0.30, sceneLight) * upperLeft;
            glint += (1.0 - glint) * volumeContour(distanceFromEdge, bend, facing, unit.x, sceneLight, transmittedLight);
            shade = max(-facing, 0.0) * bevel * bevel * 0.14 + innerBevelShade(distanceFromEdge, bend, facing);
        }
        color = tintSurface(color);
        color.rgb = mix(color.rgb * half(1.0 - shade), half3(color.a), half(glint));
        return color;
    }
"""
