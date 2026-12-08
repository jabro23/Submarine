package app.submarine.ui

import android.graphics.RuntimeShader
import android.os.Build
import android.util.LruCache
import androidx.annotation.RequiresApi
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asComposeRenderEffect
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

internal data class PanelBackdropPass(val viewport:IntSize,val bleed:Int,val effect:RenderEffect)
private data class LensKey(val size:Size,val bleed:Int,val bend:Float,val scatter:Float,val blur:Float?,val softenAfterRefraction:Boolean,
    val cornerRadius:Float?,val reflections:Boolean,val refractionDepth:Float?)
private val glassEffects=LruCache<LensKey,RenderEffect>(48)

internal fun panelBackdropPass(size:Size,pixelsPerDp:Float,blurPixels:Float,style:GlassStyle,
    minimumBlurPixels:Float=0f,cornerRadius:Float?=null,reflections:Boolean=false,
    refractionDepthDp:Float?=null):PanelBackdropPass {
    val (bend,scatter)=when(style) {
        GlassStyle.CLASSIC -> 0f to 0f
        GlassStyle.SOFT -> 4f to 0f
        GlassStyle.MEDIUM -> 10f to 2f
        GlassStyle.STRONG -> 17f to 6f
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
        val key=LensKey(size,bleed,displacement,softness,lensBlur,softenAfterRefraction,cornerRadius,reflections,
            refractionDepthDp?.times(pixelsPerDp))
        glassEffects.get(key) ?: runCatching { glassEffect(key) }.getOrNull()?.also { glassEffects.put(key,it) }
    } else null
    return PanelBackdropPass(viewport,bleed,lens ?: BlurEffect(blur,blur,TileMode.Decal))
}

@RequiresApi(33)
private fun glassEffect(key:LensKey):RenderEffect {
    val shader=RuntimeShader(LIQUID_GLASS_SHADER)
    shader.setFloatUniform("panelSize",key.size.width,key.size.height)
    shader.setFloatUniform("margin",key.bleed.toFloat())
    shader.setFloatUniform("bend",key.bend)
    shader.setFloatUniform("scatter",key.scatter)
    shader.setFloatUniform("cornerRadius",key.cornerRadius ?: -1f)
    shader.setFloatUniform("reflections",if(key.reflections) 1f else 0f)
    shader.setFloatUniform("refractionDepth",key.refractionDepth ?: 0f)
    val lens=android.graphics.RenderEffect.createRuntimeShaderEffect(shader,"scene")
    val effect=key.blur?.let { blur ->
        val smoothing=android.graphics.RenderEffect.createBlurEffect(blur,blur,android.graphics.Shader.TileMode.DECAL)
        // Blur the refracted result so the lens does not sample the straight edge of a blur intermediate.
        if(key.softenAfterRefraction) android.graphics.RenderEffect.createChainEffect(smoothing,lens)
        else android.graphics.RenderEffect.createChainEffect(lens,smoothing)
    } ?: lens
    return effect.asComposeRenderEffect()
}

private const val LIQUID_GLASS_SHADER="""
    uniform shader scene;
    uniform float2 panelSize;
    uniform float margin;
    uniform float bend;
    uniform float scatter;
    uniform float cornerRadius;
    uniform float reflections;
    uniform float refractionDepth;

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
        if (reflections > 0.0 && rim > 0.0) {
            float normalBlend = smoothstep(-2.0, 2.0, remaining.y - remaining.x);
            float2 edgeNormal = normalize(mix(float2(0.0, sign(delta.y)), float2(sign(delta.x), 0.0), normalBlend));
            if (cornerRadius > 0.0) {
                float2 corner = max(float2(cornerRadius) - remaining, float2(0.0));
                if (length(corner) > 0.001) edgeNormal = normalize(corner) * sign(delta);
            }
            float2 tangent = float2(-edgeNormal.y, edgeNormal.x);
            float feather = 1.0 - smoothstep(0.0, reach * 0.92, distanceFromEdge);
            float upperLeft = clamp(0.63 - unit.y * 0.19 - unit.x * 0.11, 0.24, 0.91);
            // Reflect the scene beyond the bevel and soften the reflected image along the rim.
            float2 reflected = p + edgeNormal * bend * (0.32 + feather * 0.48) + tangent * bend * 0.12;
            float2 spread = tangent * (0.5 + bend * 0.10);
            half4 reflex = scene.eval(reflected) * 0.52
                + (scene.eval(reflected - spread) + scene.eval(reflected + spread)) * 0.24;
            color = mix(color, reflex, half(upperLeft * feather * feather));
            // A narrow bevel remains perceptible over dark, low-contrast backgrounds.
            float facing = dot(edgeNormal, float2(-0.49, -0.87));
            float width = clamp(reach * 0.36, 4.0, 14.0);
            float bevel = 1.0 - smoothstep(0.0, width, distanceFromEdge);
            float sceneLight = dot(float3(reflex.rgb), float3(0.21, 0.72, 0.07));
            float glint = max(facing, 0.0) * bevel * bevel * mix(0.26, 0.47, sceneLight) * upperLeft;
            float shade = max(-facing, 0.0) * bevel * bevel * 0.20;
            color.rgb = mix(color.rgb * half(1.0 - shade), half3(color.a), half(glint));
        }
        return color;
    }
"""
