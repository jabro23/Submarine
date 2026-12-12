package app.submarine

import android.app.KeyguardManager
import android.content.pm.ActivityInfo
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.OCEAN_WALLPAPER
import app.submarine.core.VaultState
import app.submarine.core.codec
import app.submarine.core.conversationWallpaper
import app.submarine.core.effectiveListWallpaper
import app.submarine.ui.renderOceanWallpaper
import app.submarine.ui.GeneralSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class DisplayPreferencesTest {
    private val context=InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun oceanWallpaperHasTwoHighResolutionLayoutsAndRespectsCustomPhotos() {
        fun dimensions(resource:Int):Pair<Int,Int> {
            val options=BitmapFactory.Options().apply { inJustDecodeBounds=true }
            BitmapFactory.decodeResource(context.resources,resource,options)
            return options.outWidth to options.outHeight
        }
        assertEquals(1440 to 3200,dimensions(R.drawable.ocean_wallpaper_portrait))
        assertEquals(3200 to 1440,dimensions(R.drawable.ocean_wallpaper_landscape))
        val state=VaultState()
        assertEquals("$OCEAN_WALLPAPER/ocean",state.conversationWallpaper)
        assertEquals(state.conversationWallpaper,state.effectiveListWallpaper)
        assertEquals("",state.copy(oceanWallpaperEnabled=false).conversationWallpaper)
        assertEquals("",state.copy(listOceanWallpaperEnabled=false).effectiveListWallpaper)
        assertEquals("wallpaper-custom",state.copy(chatWallpaper="wallpaper-custom").conversationWallpaper)
        assertEquals("wallpaper-custom",state.copy(listWallpaper="wallpaper-custom").effectiveListWallpaper)
        assertEquals("$OCEAN_WALLPAPER/rose",state.copy(themePalette="rose").effectiveListWallpaper)
        assertFalse(state.autoRotateScreen)
    }

    @Test fun retiredRotationPreferenceKeepsExistingScreenRotationSetting() {
        val saved=codec.decodeFromString<VaultState>("""{"showRotationShortcut":true,"autoRotateScreen":true}""")
        assertTrue(saved.autoRotateScreen)
    }

    @Test fun wallpaperStrokesFollowEachLightPaletteAndKeepTheDarkBase() {
        for(resource in listOf(R.drawable.ocean_wallpaper_portrait,R.drawable.ocean_wallpaper_landscape)) {
            val mask=BitmapFactory.decodeResource(context.resources,resource)
            var clear:Pair<Int,Int>?=null
            var stroke:Pair<Int,Int>?=null
            try {
                sample@ for(y in mask.height/4 until mask.height/2 step 5) for(x in 0 until mask.width step 5) {
                    val alpha=android.graphics.Color.alpha(mask.getPixel(x,y))
                    if(alpha==0 && clear==null) clear=x to y
                    if(alpha>=120 && stroke==null) stroke=x to y
                    if(clear!=null && stroke!=null) break@sample
                }
            } finally { mask.recycle() }
            val (clearX,clearY)=requireNotNull(clear)
            val (strokeX,strokeY)=requireNotNull(stroke)
            val colors=app.submarine.ui.themePalettes.map { palette ->
                val dark=requireNotNull(renderOceanWallpaper(context.resources,resource,palette.id))
                val darkStroke=try {
                    assertEquals(android.graphics.Color.BLACK,dark.getPixel(clearX,clearY))
                    dark.getPixel(strokeX,strokeY)
                }
                finally { dark.recycle() }
                val inverse=requireNotNull(renderOceanWallpaper(context.resources,resource,palette.id,light=true,invertPattern=true))
                try {
                    assertEquals(android.graphics.Color.WHITE,inverse.getPixel(clearX,clearY))
                    val invertedStroke=inverse.getPixel(strokeX,strokeY)
                    for(shift in listOf(0,8,16)) {
                        assertTrue(kotlin.math.abs(((darkStroke ushr shift) and 255)+((invertedStroke ushr shift) and 255)-255)<=2)
                    }
                } finally { inverse.recycle() }
                val darkInverse=requireNotNull(renderOceanWallpaper(context.resources,resource,palette.id,invertPattern=true))
                try {
                    assertEquals(android.graphics.Color.BLACK,darkInverse.getPixel(clearX,clearY))
                    assertNotEquals(darkStroke,darkInverse.getPixel(strokeX,strokeY))
                } finally { darkInverse.recycle() }
                val light=requireNotNull(renderOceanWallpaper(context.resources,resource,palette.id,light=true))
                try {
                    assertEquals(android.graphics.Color.WHITE,light.getPixel(clearX,clearY))
                    val lightStroke=light.getPixel(strokeX,strokeY)
                    val accent=palette.day
                    val weights=listOf(
                        (255-android.graphics.Color.red(lightStroke))/(255*(1-accent.red)),
                        (255-android.graphics.Color.green(lightStroke))/(255*(1-accent.green)),
                        (255-android.graphics.Color.blue(lightStroke))/(255*(1-accent.blue))
                    )
                    assertTrue("${palette.id}: $weights",weights.all { it in .16f..0.66f })
                    assertTrue("${palette.id}: $weights",weights.max()-weights.min()<.035f)
                    lightStroke
                } finally { light.recycle() }
            }
            assertEquals(6,colors.toSet().size)
        }
    }

    @Test fun turningOffTheBuiltInWallpaperKeepsTheSettingsPreviewInPlace() {
        assumeTrue(!context.getSystemService(KeyguardManager::class.java).isDeviceLocked)
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val state=mutableStateOf(VaultState())
        val app=context.applicationContext as SubmarineApp
        val description="Предпросмотр фона переписки"
        fun find(node:AccessibilityNodeInfo?,matches:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
            if(node==null || matches(node)) return node
            for(index in 0 until node.childCount) find(node.getChild(index),matches)?.let { return it }
            return null
        }
        fun bounds(scrollToPreview:Boolean=false):Rect {
            repeat(40) {
                val root=instrumentation.uiAutomation.rootInActiveWindow
                find(root) { it.contentDescription?.toString()==description && it.isVisibleToUser }?.let {
                    return Rect().also(it::getBoundsInScreen)
                }
                val scrolled=scrollToPreview && find(root) { it.isScrollable && it.className=="android.widget.ScrollView" }
                    ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)==true
                Thread.sleep(if(scrolled) 400 else 100)
            }
            throw AssertionError("Wallpaper preview was not visible")
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(.72f)) {
                    MaterialTheme { GeneralSettings(app.repository,state.value,appearance=true) }
                }
            } }
            val before=bounds(scrollToPreview=true)
            scenario.onActivity { state.value=state.value.copy(oceanWallpaperEnabled=false) }
            Thread.sleep(360)
            assertEquals(before,bounds())
        }
    }

    @Test fun mainActivityFollowsAnExplicitRotationPreference() = runBlocking {
        assumeTrue(context.packageName.endsWith(".audit"))
        assumeTrue("Rotation test needs an unlocked display",!context.getSystemService(KeyguardManager::class.java).isDeviceLocked)
        val repository=(context.applicationContext as SubmarineApp).repository
        withTimeout(10_000) { repository.ready.first { it } }
        val original=repository.state.value.autoRotateScreen
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun assertOrientation(mode:Int) {
                    var actual=ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    repeat(40) {
                        scenario.onActivity { actual=it.requestedOrientation }
                        if(actual==mode) return
                        Thread.sleep(100)
                    }
                    assertEquals(mode,actual)
                }
                repository.autoRotateScreen(false)
                assertOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
                repository.autoRotateScreen(true)
                assertOrientation(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR)
            }
        } finally { repository.autoRotateScreen(original) }
    }

    @Test fun grantedOverlayEnablesMiniCallUnlessTheUserChoosesOtherwise() {
        assumeTrue(context.packageName.endsWith(".audit"))
        val app=context.applicationContext as SubmarineApp
        assumeTrue(Settings.canDrawOverlays(app))
        val prefs=app.getSharedPreferences("alerts",0)
        val existing=prefs.all.filterKeys { it=="call_overlay" || it=="call_fullscreen" }
        try {
            prefs.edit().remove("call_overlay").remove("call_fullscreen").commit()
            assertTrue(app.incomingCalls.overlayEnabled())
            app.incomingCalls.setOverlayEnabled(false)
            assertFalse(app.incomingCalls.overlayEnabled())
            prefs.edit().remove("call_overlay").putBoolean("call_fullscreen",true).commit()
            assertFalse(app.incomingCalls.overlayEnabled())
        } finally {
            val editor=prefs.edit().remove("call_overlay").remove("call_fullscreen")
            for((key,value) in existing) editor.putBoolean(key,value as Boolean)
            editor.commit()
        }
    }
}
