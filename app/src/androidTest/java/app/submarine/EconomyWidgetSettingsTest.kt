package app.submarine

import android.app.job.JobScheduler
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.view.WindowCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.widget.WidgetSettingsEntry
import app.submarine.widget.WidgetSettings
import app.submarine.widget.WidgetSettingsTheme
import app.submarine.core.VaultState
import app.submarine.ui.submarineColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EconomyWidgetSettingsTest {
    @Test fun widgetSettingsFollowAppThemeAndUseContrastingSystemIcons() {
        ActivityScenario.launch(WidgetSettings::class.java).use { scenario ->
            fun checkTheme(mode:String,systemDark:Boolean,expectedDark:Boolean) {
                val applied=java.util.concurrent.LinkedBlockingQueue<Color>()
                scenario.onActivity { activity ->
                    val configuration=Configuration(activity.resources.configuration).apply {
                        uiMode=(uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                            (if(systemDark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
                    }
                    activity.setContent {
                        CompositionLocalProvider(LocalConfiguration provides configuration) {
                            WidgetSettingsTheme(VaultState(themeMode=mode,themePalette="rose"),activity.window) {
                                val surface=MaterialTheme.colorScheme.surface
                                SideEffect { applied.offer(surface) }
                            }
                        }
                    }
                }
                assertEquals(submarineColors(expectedDark,"rose").surface,applied.poll(5,java.util.concurrent.TimeUnit.SECONDS))
                scenario.onActivity { activity ->
                    val bars=WindowCompat.getInsetsController(activity.window,activity.window.decorView)
                    assertEquals(!expectedDark,bars.isAppearanceLightStatusBars)
                    assertEquals(!expectedDark,bars.isAppearanceLightNavigationBars)
                }
            }
            checkTheme("light",systemDark=true,expectedDark=false)
            checkTheme("dark",systemDark=false,expectedDark=true)
            checkTheme("system",systemDark=false,expectedDark=false)
            checkTheme("system",systemDark=true,expectedDark=true)
        }
    }

    @Test fun changingShortIntervalsReplacesThePendingJob() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("test-$name", mode)
        }
        val prefs = context.getSharedPreferences("background-connection", Context.MODE_PRIVATE)
        val scheduler = app.getSystemService(JobScheduler::class.java)
        fun pending() = scheduler.allPendingJobs.single { it.service.className == DiskSyncJob::class.java.name }
        prefs.edit().clear().commit()
        try {
            DiskSyncJob.setEconomy(context, 10)
            assertEquals(600_000L, pending().minLatencyMillis)
            DiskSyncJob.setEconomy(context, 5)
            assertEquals(5, DiskSyncJob.savedInterval(context))
            assertEquals(300_000L, pending().minLatencyMillis)
            assertFalse(pending().isPeriodic)
            DiskSyncJob.schedule(context)
            assertEquals(300_000L, pending().minLatencyMillis)
            DiskSyncJob.setEconomy(context, 20)
            assertTrue(pending().isPeriodic)
            assertEquals(1_200_000L, pending().intervalMillis)
        } finally {
            prefs.edit().clear().commit()
            DiskSyncJob.schedule(app)
        }
    }

    @Test fun desktopWidgetsButtonListsAllTypesAndOpensNetworkSettings() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        fun find(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
            if (node == null || node.text?.toString() == text) return node
            return (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it), text) }
        }
        fun awaitText(text: String): AccessibilityNodeInfo? = (1..50).firstNotNullOfOrNull {
            Thread.sleep(100)
            val automation = instrumentation.uiAutomation
            if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
            find(automation.rootInActiveWindow, text)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { WidgetSettingsEntry() } }
            fun click(label:Int) {
                var button = checkNotNull(awaitText(app.getString(label)))
                while (!button.isClickable) button = checkNotNull(button.parent)
                assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            }
            click(R.string.ui_desktop_widgets)
            assertNotNull(awaitText(app.getString(R.string.widget_catalog_connection)))
            assertNotNull(awaitText(app.getString(R.string.widget_catalog_trains)))
            assertNotNull(awaitText(app.getString(R.string.widget_catalog_weather)))
            click(R.string.widget_catalog_configure)
            assertNotNull(awaitText(app.getString(R.string.ui_communication_widget)))
            assertTrue(awaitText("Проверять доступность")!=null || awaitText("Вид на рабочем столе")!=null)
            instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            assertNotNull(awaitText(app.getString(R.string.widget_catalog_weather)))
            instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        }
    }
}
