package app.submarine.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import app.submarine.data.customFontFile

internal val LocalConversationAccentStrength=androidx.compose.runtime.staticCompositionLocalOf { 0f }

@Composable internal fun ConversationWallpaperTheme(wallpaper:LoadedWallpaper?,enabled:Boolean,dark:Boolean,
    content:@Composable ()->Unit) {
    val bitmap=wallpaper?.bitmap?.takeIf { enabled }
    val hue by androidx.compose.runtime.produceState<Float?>(null,bitmap) {
        value=bitmap?.let { image -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            runCatching { wallpaperHue(image) }.getOrNull()
        } }
    }
    val base=MaterialTheme.colorScheme
    val target=hue?.takeIf { bitmap!=null }?.let { Color.hsv(it,if(dark) .40f else .68f,if(dark) .94f else .47f) } ?: base.primary
    val accent by androidx.compose.animation.animateColorAsState(target,label="Wallpaper accent")
    val tint by androidx.compose.animation.core.animateFloatAsState(if(target==base.primary) 0f else 1f,label="Wallpaper tint")
    val container=lerp(base.secondaryContainer,lerp(base.surface,accent,if(dark) .24f else .16f),tint)
    fun tinted(color:Color,amount:Float)=lerp(color,accent,amount*tint)
    MaterialTheme(colorScheme=base.copy(primary=accent,secondary=accent,tertiary=accent,surfaceTint=accent,
        primaryContainer=lerp(base.primaryContainer,container,tint),secondaryContainer=container,
        surface=tinted(base.surface,.12f),surfaceContainerLowest=tinted(base.surfaceContainerLowest,.08f),
        surfaceContainerLow=tinted(base.surfaceContainerLow,.12f),surfaceContainer=tinted(base.surfaceContainer,.15f),
        surfaceContainerHigh=tinted(base.surfaceContainerHigh,.18f),surfaceContainerHighest=tinted(base.surfaceContainerHighest,.21f),
        surfaceVariant=tinted(base.surfaceVariant,.16f),onSurfaceVariant=tinted(base.onSurfaceVariant,.26f),
        outline=tinted(base.outline,.32f),outlineVariant=tinted(base.outlineVariant,.23f))) {
        CompositionLocalProvider(LocalConversationAccentStrength provides tint,content=content)
    }
}

private fun wallpaperHue(bitmap:android.graphics.Bitmap):Float? {
    val bins=FloatArray(24)
    val hsv=FloatArray(3)
    for(y in 0 until 16) for(x in 0 until 16) {
        val color=bitmap.getPixel(x*bitmap.width/16,y*bitmap.height/16)
        android.graphics.Color.colorToHSV(color,hsv)
        if(hsv[1]>.22f && hsv[2]>.18f && android.graphics.Color.alpha(color)>128)
            bins[(hsv[0]/15).toInt().coerceIn(0,23)]+=hsv[1]*hsv[2]
    }
    val index=bins.indices.maxBy { bins[it] }
    return if(bins[index]>0f) index*15f+7.5f else null
}

private val Night = darkColorScheme(primary = Color(0xFF8EE2CE), onPrimary = Color(0xFF0B2721), background = Color(0xFF0B1720), surface = Color(0xFF0B1720), surfaceContainer = Color(0xFF14232E), surfaceVariant = Color(0xFF1A2D38), onSurface = Color(0xFFEDF5F5), onSurfaceVariant = Color(0xFF9BB0BA), outline = Color(0xFF314752), secondaryContainer = Color(0xFF23453F), onSecondaryContainer = Color(0xFFEDF5F5))
private val Day = lightColorScheme(primary = Color(0xFF086859), onPrimary = Color.White, background = Color(0xFFF5F7F6), surface = Color(0xFFF5F7F6), surfaceContainer = Color.White, surfaceVariant = Color(0xFFE5EEEA), onSurface = Color(0xFF172B33), onSurfaceVariant = Color(0xFF586B72), outline = Color(0xFFADBEB7), secondaryContainer = Color(0xFFD5EEE7), onSecondaryContainer = Color(0xFF172B33))
data class ThemePalette(val id: String,val name: String,val night: Color,val day: Color)
val themePalettes = listOf(
    ThemePalette("ocean","Океан",Color(0xFF8EE2CE),Color(0xFF086859)),
    ThemePalette("blue","Глубина",Color(0xFF9ACBFF),Color(0xFF195C9C)),
    ThemePalette("violet","Сумерки",Color(0xFFD2B6FF),Color(0xFF7143A4)),
    ThemePalette("amber","Маяк",Color(0xFFFFCF85),Color(0xFF865309)),
    ThemePalette("rose","Коралл",Color(0xFFFFB4BC),Color(0xFF9A394B)),
    ThemePalette("graphite","Графит",Color(0xFFCAD5DE),Color(0xFF455D6D)))
fun submarineColors(dark: Boolean,palette: String): ColorScheme {
    val chosen = themePalettes.firstOrNull { it.id == palette } ?: themePalettes.first()
    val accent = if(dark) chosen.night else chosen.day
    val base = if(dark) Night else Day
    val background = if(palette == "ocean") base.background else lerp(if(dark) Color(0xFF0E141A) else Color(0xFFF8F9FA),accent,if(dark) .035f else .018f)
    val container = lerp(background,accent,if(dark) .17f else .14f)
    val foreground = if(dark) Color(0xFFF0F5F8) else Color(0xFF17252C)
    return base.copy(primary = accent,onPrimary = if(dark) Color(0xFF12232A) else Color.White,
        primaryContainer = container,onPrimaryContainer = foreground,secondary = accent,onSecondary = if(dark) Color(0xFF12232A) else Color.White,
        secondaryContainer = container,onSecondaryContainer = foreground,tertiary = accent,tertiaryContainer = container,onTertiaryContainer = foreground,
        background = background,onBackground = foreground,surface = background,onSurface = foreground,surfaceTint = accent,
        surfaceContainerLowest = background,surfaceContainerLow = lerp(background,accent,.035f),surfaceContainer = lerp(background,accent,.065f),
        surfaceContainerHigh = lerp(background,accent,.10f),surfaceContainerHighest = lerp(background,accent,.14f),surfaceVariant = lerp(background,accent,.11f),
        outline = lerp(background,accent,if(dark) .32f else .45f),outlineVariant = lerp(background,accent,.20f))
}
internal val ColorScheme.floatingSurface:Color get()=lerp(surface,primary,.21f)
private val roundedAvatar = androidx.compose.foundation.shape.CircleShape

internal val LocalAvatarShape = androidx.compose.runtime.staticCompositionLocalOf { roundedAvatar }

@Composable fun SubmarineTheme(dark: Boolean = isSystemInDarkTheme(),palette: String = "ocean",fontScale: Float = 1f,fontStyle: String = "system",boldText: Boolean = false,content: @Composable () -> Unit) {
    val context = LocalContext.current
    val imported = androidx.compose.runtime.remember(context,fontStyle) {
        customFontFile(context,fontStyle)?.takeIf { it.isFile }?.let { runCatching { FontFamily(Font(it)) }.getOrNull() }
    }
    MaterialTheme(colorScheme = submarineColors(dark,palette),typography = androidx.compose.runtime.remember(fontScale,fontStyle,boldText,imported) { submarineTypography(fontScale,fontStyle,boldText,imported) },shapes = Shapes(extraSmall = RoundedCornerShape(10.dp),small = RoundedCornerShape(14.dp),medium = RoundedCornerShape(18.dp),large = RoundedCornerShape(24.dp),extraLarge = RoundedCornerShape(28.dp)),content = { CompositionLocalProvider(LocalAvatarShape provides roundedAvatar, LocalContentColor provides MaterialTheme.colorScheme.onSurface,content = content) })
}
@Composable fun PixelSubmarine(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val s = minOf(size.width / 64, size.height / 40)
        val dx = (size.width - 64*s)/2; val dy = (size.height - 40*s)/2
        drawPixelSubmarine(s,dx,dy)
    }
}
internal fun DrawScope.drawPixelSubmarine(s: Float, dx: Float, dy: Float, light: Float = 0f, propellerHeight: Int = 15) {
        fun r(x: Int,y: Int,w: Int,h: Int,c: Long) = drawRect(Color(c),Offset(dx+x*s,dy+y*s),Size(w*s,h*s))
        r(27,7,3,9,0xFFD19A4C);r(27,7,10,3,0xFFF1CB7A);r(24,15,14,5,0xFFD9A34E)
        r(13,20,37,14,0xFFD7963D);r(9,23,46,8,0xFFD7963D);r(15,19,32,3,0xFFF8CF7F)
        r(13,22,39,3,0xFFEDB45E);r(15,32,32,3,0xFF986B38);r(5,23,5,9,0xFFB78342);r(3,27-propellerHeight/2,3,propellerHeight,0xFFE4B363)
        r(22,24,7,7,0xFF765A38);r(23,24,5,5,0xFF8BCBCE);r(35,24,7,7,0xFF765A38);r(36,24,5,5,0xFF8BCBCE)
        r(23,24,2,2,0xFFD9F3E7);r(36,24,2,2,0xFFD9F3E7);r(48,26,6,3,0xFFEFBD68)
        for(x in listOf(23,36)) {
            drawRect(lerp(Color(0xFF8BCBCE),Color(0xFFFFE49A),light),Offset(dx+x*s,dy+24*s),Size(5*s,5*s))
            drawRect(Color(0xFFFFD06B).copy(alpha = light * 0.18f),Offset(dx+(x-2)*s,dy+22*s),Size(9*s,9*s))
            r(x,24,2,2,0xFFFFF5CE)
        }
}

@Composable fun resolvedDark(state: app.submarine.core.VaultState): Boolean = when(state.themeMode) {
    "system" -> isSystemInDarkTheme()
    "light" -> false
    "dark" -> true
    else -> state.dark
}

internal fun submarineTypography(scale: Float,style: String,bold: Boolean, imported: FontFamily? = null): Typography {
    val factor = if(scale.isFinite()) scale.coerceIn(1f,1.6f) else 1f
    val family = imported ?: when(style) {
        "sans" -> androidx.compose.ui.text.font.FontFamily.SansSerif
        "serif" -> androidx.compose.ui.text.font.FontFamily.Serif
        "mono" -> androidx.compose.ui.text.font.FontFamily.Monospace
        else -> androidx.compose.ui.text.font.FontFamily.Default
    }
    fun resize(text: androidx.compose.ui.text.TextStyle) = text.copy(fontFamily = family,fontSize = text.fontSize*factor,lineHeight = text.lineHeight*factor,
        fontWeight = if(bold && (text.fontWeight?.weight ?: 400) < 600) androidx.compose.ui.text.font.FontWeight.SemiBold else text.fontWeight)
    val t = Typography()
    return Typography(displayLarge = resize(t.displayLarge),displayMedium = resize(t.displayMedium),displaySmall = resize(t.displaySmall),
        headlineLarge = resize(t.headlineLarge),headlineMedium = resize(t.headlineMedium),headlineSmall = resize(t.headlineSmall),
        titleLarge = resize(t.titleLarge),titleMedium = resize(t.titleMedium),titleSmall = resize(t.titleSmall),
        bodyLarge = resize(t.bodyLarge),bodyMedium = resize(t.bodyMedium),bodySmall = resize(t.bodySmall),
        labelLarge = resize(t.labelLarge),labelMedium = resize(t.labelMedium),labelSmall = resize(t.labelSmall))
}
