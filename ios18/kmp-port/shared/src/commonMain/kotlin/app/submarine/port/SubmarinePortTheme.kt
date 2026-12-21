package app.submarine.port

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp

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

@Composable
internal fun SubmarinePortTheme(palette: String, content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = submarineColors(isSystemInDarkTheme(), palette),
        shapes = Shapes(
            extraSmall = RoundedCornerShape(10.dp), small = RoundedCornerShape(14.dp),
            medium = RoundedCornerShape(18.dp), large = RoundedCornerShape(24.dp),
            extraLarge = RoundedCornerShape(28.dp)
        )
    ) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface, content = content)
    }
}
