package app.submarine

import android.content.ContextWrapper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.newId
import app.submarine.data.Repository
import app.submarine.data.TrainScheduleCache
import app.submarine.data.TrainStore
import app.submarine.net.Identity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TrainMacroInteractionTest {
    @Test fun opensFromComposerMenuWithoutChangingDraftOrSending() = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"train-composer-").toFile()
        val alias="train-${newId()}"
        try {
            val context=object:ContextWrapper(app) { override fun getFilesDir()=root }
            val repo=Repository(context,Identity(alias)).also {
                it.load()
                it.finishProfileWithAvatar("Train fixture","","")
                assertFalse(it.state.value.trainMacro.enabled)
                assertFalse(it.state.value.showComposerServiceCommands)
                assertFalse(it.state.value.weatherMacroEnabled)
                it.updateTrainMacro(it.state.value.trainMacro.copy(enabled=true,whiteScheduleBackground=true))
                it.enableWeatherMacro(true)
            }
            val drafts=java.util.concurrent.atomic.AtomicInteger()
            val sends=java.util.concurrent.atomic.AtomicInteger()
            fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
                if(node==null || node.text?.toString()==label || node.contentDescription?.toString()==label) return node
                for(i in 0 until node.childCount) find(node.getChild(i),label)?.let { return it }
                return null
            }
            fun await(label:String):AccessibilityNodeInfo {
                repeat(80) {
                    find(ins.uiAutomation.rootInActiveWindow,label)?.let { return it }
                    SystemClock.sleep(100)
                }
                error("Missing composer control: $label")
            }
            fun tap(label:String) {
                val control=generateSequence(await(label)) { it.parent }.first { it.isClickable }
                assertTrue(control.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme(colorScheme=darkColorScheme()) {
                    MessageComposer("fixture-chat","Unsent draft",{drafts.incrementAndGet()},false,"",emptyList(),false,
                        cancel={},attach={},send={sends.incrementAndGet()},repo=repo)
                } } }
                tap(app.getString(R.string.macro_title))
                tap(app.getString(R.string.weather_macro_title))
                await("Город")
                tap(app.getString(android.R.string.cancel))
                await("Open-Meteo")
                tap("Настройки погоды")
                await("Вручную")
                await("15 мин")
                tap(app.getString(R.string.ui_close))
                await("Open-Meteo")
                tap(app.getString(R.string.ui_close))
                tap(app.getString(R.string.macro_title))
                tap(app.getString(R.string.train_macro_title))
                await("API-ключ")
                tap(app.getString(R.string.ui_close))
                tap("Фильтры")
                await("Предстоящие")
                tap("Фильтры")
                val collapsed=(1..30).any {
                    SystemClock.sleep(100)
                    if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                    find(ins.uiAutomation.rootInActiveWindow,"Предстоящие")==null
                }
                assertTrue("The filter controls should disappear after collapsing",collapsed)
                SystemClock.sleep(350)
                val title=android.graphics.Rect().also(await(app.getString(R.string.train_macro_title))::getBoundsInScreen)
                val frame=ins.uiAutomation.takeScreenshot()
                try {
                    val pixel=frame.getPixel((title.left-8).coerceAtLeast(0),title.centerY())
                    assertTrue("The schedule background should be white in the dark theme",
                        android.graphics.Color.red(pixel)>245 && android.graphics.Color.green(pixel)>245 && android.graphics.Color.blue(pixel)>245)
                } finally { frame.recycle() }
                assertEquals(0,drafts.get())
                assertEquals(0,sends.get())
            }
        } finally {
            java.security.KeyStore.getInstance("AndroidKeyStore").apply {load(null); deleteEntry(alias)}
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }

    @Test fun catalogStreamsNestedPlacesAndKeepsPreviousDataAfterMalformedInput() {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val name="train-fixture-${newId()}.db"
        try {
            TrainStore(app,name).use { store ->
                val document="""{"countries":[{"regions":[{"settlements":[{"stations":[{"codes":{"yandex_code":"s100"},"title":"Ёлки","transport_type":"Поезд"}],"title":"Город"}],"title":"Регион"}],"title":"Страна"}]}"""
                store.replaceCatalog(document.byteInputStream())
                assertTrue(store.catalogAvailable())
                assertEquals(listOf("Город"),store.places(2,"гор","Страна","Регион"))
                assertEquals("s100",store.stations("ел","","","").single().code)
                assertThrows(Exception::class.java) { store.replaceCatalog("{\"countries\":[".byteInputStream()) }
                assertEquals("s100",store.stations("ел","Страна","Регион","Город").single().code)
                val sample=TrainScheduleCache(System.currentTimeMillis(),emptyList())
                store.saveSchedule("route/day",sample)
                assertEquals(sample,store.schedule("route/day"))
                store.clearSchedules()
                assertNull(store.schedule("route/day"))
                assertTrue(store.catalogAvailable())
            }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun existingCatalogMatchesStationNamesWithOrWithoutADash() {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val name="train-search-${newId()}.db"
        try {
            TrainStore(app,name).use { store ->
                val document="""{"countries":[{"title":"Россия","regions":[{"title":"Воронежская область","settlements":[{"title":"Воронеж","stations":[{"codes":{"yandex_code":"s100"},"title":"Воронеж-1","transport_type":"Поезд"}]}]}]}]}"""
                store.replaceCatalog(document.byteInputStream())
                store.writableDatabase.execSQL("UPDATE stations SET search='воронеж-1'")
                store.writableDatabase.version=1
            }
            TrainStore(app,name).use { store ->
                assertTrue(store.catalogAvailable())
                listOf("Воронеж 1","Воронеж-1","ВОРОНЕЖ—1").forEach { query ->
                    assertEquals("s100",store.stations(query,"Россия","Воронежская область","Воронеж").single().code)
                }
            }
        } finally { app.deleteDatabase(name) }
    }
}
