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
private data class LensKey(val size:Size,val bleed:Int,val bend:Float,val scatter:Float,val blur:Float?,
    val cornerRadius:Float?,val reflections:Boolean)
private val glassEffects=LruCache<LensKey,RenderEffect>(48)

internal fun panelBackdropPass(size:Size,pixelsPerDp:Float,blurPixels:Float,style:GlassStyle,
    minimumBlurPixels:Float=0f,cornerRadius:Float?=null,reflections:Boolean=false):PanelBackdropPass {
    val (bend,scatter)=when(style) {
        GlassStyle.CLASSIC -> 0f to 0f
        GlassStyle.SOFT -> 4f to 0f
        GlassStyle.MEDIUM -> 10f to 2f
        GlassStyle.STRONG -> 17f to 3.5f
    }
    val displacement=bend*pixelsPerDp
    val softness=scatter*pixelsPerDp
    val blur=maxOf(blurPixels,minimumBlurPixels,.1f)
    val lensBlur=if(style==GlassStyle.SOFT) blur else minimumBlurPixels.takeIf { it>0f }
    val blurBleed=2*(if(style==GlassStyle.CLASSIC) blur else lensBlur ?: 0f)
    val bleed=ceil(blurBleed+displacement+2*softness).toInt()
    val viewport=IntSize(size.width.roundToInt()+2*bleed,size.height.roundToInt()+2*bleed)
    val lens=if(style!=GlassStyle.CLASSIC && supportsLiquidGlass && size.width>0f && size.height>0f) {
        val key=LensKey(size,bleed,displacement,softness,lensBlur,cornerRadius,reflections)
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
    val lens=android.graphics.RenderEffect.createRuntimeShaderEffect(shader,"scene")
    val blur=key.blur
    val effect=if(blur==null) lens else android.graphics.RenderEffect.createChainEffect(
        lens,android.graphics.RenderEffect.createBlurEffect(blur,blur,android.graphics.Shader.TileMode.DECAL))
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
        float rim = 1.0 - smoothstep(0.0, reach, distanceFromEdge);
        float shift = bend * (cornerRadius >= 0.0 ? clamp(1.0 - distanceFromEdge / reach, 0.0, 1.0) : rim * rim);
        float2 unit = delta / halfSize;
        float2 direction = unit / max(length(unit), 0.001);
        float2 samplePoint = p - direction * shift;
        half4 color = scene.eval(samplePoint);
        if (scatter > 0.0) {
            float radius = scatter * (0.65 + rim);
            color = color * 0.4
                + (scene.eval(samplePoint + float2(radius, 0.0))
                + scene.eval(samplePoint - float2(radius, 0.0))
                + scene.eval(samplePoint + float2(0.0, radius))
                + scene.eval(samplePoint - float2(0.0, radius))) * 0.15;
        }
        if (reflections > 0.0 && rim > 0.05 && unit.y < 0.48) {
            // Sample the scene on the other side of the curved bevel, strongest at grazing angles.
            float upper = 1.0 - smoothstep(-0.75, 0.48, unit.y);
            float left = 1.0 - smoothstep(-0.7, 0.9, unit.x);
            float specular = rim * rim * upper * mix(0.13, 0.34, left);
            half4 reflected = scene.eval(p + direction * shift * 0.78);
            color.rgb = mix(color.rgb, max(color.rgb, reflected.rgb * color.a), half(specular));
        }
        return color;
    }
"""
