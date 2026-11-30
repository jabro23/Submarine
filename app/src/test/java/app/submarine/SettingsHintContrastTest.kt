package app.submarine

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.submarine.ui.submarineColors
import app.submarine.ui.themePalettes
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsHintContrastTest {
    @Test fun descriptionsHaveReadableSecondaryContrastAcrossThemes() {
        fun contrast(a:Color,b:Color):Float {
            val x=a.luminance()
            val y=b.luminance()
            return (maxOf(x,y)+.05f)/(minOf(x,y)+.05f)
        }
        for(dark in listOf(false,true)) for(palette in themePalettes) {
            val scheme=submarineColors(dark,palette.id)
            for(background in listOf(scheme.surface,scheme.surfaceContainer,scheme.surfaceContainerHighest)) {
                val hint=contrast(app.submarine.ui.settingsHintColor(scheme),background)
                assertTrue("Hint contrast in "+palette.name+": "+hint,hint>=4.5f)
                assertTrue(hint<contrast(scheme.onSurface,background))
            }
        }
    }
}
