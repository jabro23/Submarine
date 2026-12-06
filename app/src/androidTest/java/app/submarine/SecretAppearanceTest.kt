package app.submarine

import android.content.ContextWrapper
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.newId
import app.submarine.data.Repository
import app.submarine.ui.AboutScreen
import app.submarine.ui.EmptyHistoryNotice
import app.submarine.ui.LoadedWallpaper
import app.submarine.ui.SceneWallpaper
import app.submarine.ui.SettingsFeedbackHost
import app.submarine.ui.rememberWallpaperEntryReady
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SecretAppearanceTest {
    @Test fun wallpaperEntryWaitsForFirstFrameAndFallsBackIfUnavailable() {
        val destination=mutableStateOf("contacts")
        val loaded=mutableStateOf<LoadedWallpaper?>(null)
        val screen=java.util.concurrent.atomic.AtomicReference<Pair<String,Boolean>>()
        val transitions=java.util.concurrent.ConcurrentLinkedQueue<Pair<String,Boolean>>()
        val picture=android.graphics.Bitmap.createBitmap(24,24,android.graphics.Bitmap.Config.ARGB_8888)
            .apply { eraseColor(android.graphics.Color.RED) }
        fun await(expected:Pair<String,Boolean>) {
            val deadline=SystemClock.elapsedRealtime()+2_000
            while(screen.get()!=expected && SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(20)
            assertEquals(expected,screen.get())
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    val id=destination.value
                    val firstFrame=loaded.value
                    val visible=rememberWallpaperEntryReady(id,true,firstFrame!=null)
                    SideEffect {
                        val stage=id to visible
                        screen.set(stage)
                        transitions.add(stage)
                    }
                    if(visible) SceneWallpaper(firstFrame,brightness=1f)
                }
            } }
            await("contacts" to false)
            scenario.onActivity { loaded.value=LoadedWallpaper(picture) }
            await("contacts" to true)
            val ins=InstrumentationRegistry.getInstrumentation()
            assertTrue((1..12).any {
                SystemClock.sleep(25)
                val frame=ins.uiAutomation.takeScreenshot()
                try { frame.getPixel(frame.width/2,frame.height/2)==android.graphics.Color.RED }
                finally { frame.recycle() }
            })
            scenario.onActivity { loaded.value=null }
            ins.waitForIdleSync()
            assertEquals("contacts" to true,screen.get())
            scenario.onActivity { destination.value="group" }
            await("group" to true)
            assertTrue(transitions.contains("group" to false))
        }
    }

    @Test fun emptyHistoryHintIsCenteredAndLeavesWhenContentArrives() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val empty=androidx.compose.runtime.mutableStateOf(true)
        val hint="Здесь начнётся ваша переписка"
        fun find(node:AccessibilityNodeInfo?):AccessibilityNodeInfo? {
            if(node==null || node.text?.toString()==hint) return node
            for(i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
            return null
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        EmptyHistoryNotice(empty.value,hint,Modifier.align(Alignment.Center))
                    }
                }
            } }
            val bounds=(1..30).firstNotNullOfOrNull {
                SystemClock.sleep(50)
                find(ins.uiAutomation.rootInActiveWindow)?.let { node -> Rect().also(node::getBoundsInScreen) }
            } ?: error("Empty history hint was not shown")
            val window=Rect().also(ins.uiAutomation.rootInActiveWindow::getBoundsInScreen)
            assertTrue(kotlin.math.abs(bounds.centerX()-window.centerX())<4)
            scenario.onActivity { empty.value=false }
            assertTrue((1..20).any { SystemClock.sleep(50); find(ins.uiAutomation.rootInActiveWindow)==null })
        }
    }

    @Test fun changingWallpaperBrightnessKeepsTheImageVisible() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val image=android.graphics.Bitmap.createBitmap(24,24,android.graphics.Bitmap.Config.ARGB_8888)
            .apply { eraseColor(android.graphics.Color.WHITE) }
        val brightness=androidx.compose.runtime.mutableFloatStateOf(.2f)
        fun sample():Int {
            val frame=ins.uiAutomation.takeScreenshot()
            return try { android.graphics.Color.red(frame.getPixel(frame.width/2,frame.height/2)) }
            finally { frame.recycle() }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme(colorScheme=androidx.compose.material3.darkColorScheme(background=androidx.compose.ui.graphics.Color.Black)) {
                        SceneWallpaper(LoadedWallpaper(image),brightness=.45f,liveBrightness={brightness.floatValue})
                    }
                } }
                assertTrue((1..30).any { SystemClock.sleep(30); sample() in 45..57 })
                scenario.onActivity { brightness.floatValue=.8f }
                assertTrue((1..30).any {
                    SystemClock.sleep(24)
                    val channel=sample()
                    assertTrue("Wallpaper flashed during the brightness change",channel in 45..210)
                    channel in 198..210
                })
            }
        } finally { image.recycle() }
    }

    @Test fun customWallpaperFadesWhenReplacedOrHidden() = runBlocking<Unit> {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"wallpaper-fade").toFile()
        val context=object:ContextWrapper(app) { override fun getFilesDir()=root }
        val repo=Repository(context).also { it.load() }
        val red=android.graphics.Color.RED
        val blue=android.graphics.Color.BLUE
        val black=android.graphics.Color.BLACK
        suspend fun wallpaper(color:Int,list:Boolean):String {
            val exports=File(app.cacheDir,"exports").apply { mkdirs() }
            val file=File.createTempFile("wallpaper-", ".png", exports)
            try {
                val bitmap=android.graphics.Bitmap.createBitmap(32,32,android.graphics.Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(color)
                    file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
                } finally { bitmap.recycle() }
                val uri=androidx.core.content.FileProvider.getUriForFile(app,"${app.packageName}.files",file)
                repo.wallpaper(list,uri)
                return if(list) repo.state.value.listWallpaper else repo.state.value.chatWallpaper
            } finally { file.delete() }
        }
        fun sample():Int {
            val frame=ins.uiAutomation.takeScreenshot()
            return try { frame.getPixel(frame.width/2,frame.height/2) } finally { frame.recycle() }
        }
        fun near(color:Int,target:Int):Boolean {
            fun channel(shift:Int)=kotlin.math.abs(((color shr shift) and 255)-((target shr shift) and 255))
            return channel(16)<8 && channel(8)<8 && channel(0)<8
        }
        try {
            val redKey=wallpaper(red,true)
            val blueKey=wallpaper(blue,false)
            val selected=androidx.compose.runtime.mutableStateOf("")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme(colorScheme=androidx.compose.material3.darkColorScheme(background=androidx.compose.ui.graphics.Color.Black)) {
                        SceneWallpaper(repo,selected.value,brightness=1f)
                    }
                } }
                fun change(key:String,from:Int,to:Int) {
                    scenario.onActivity { selected.value=key }
                    var intermediate=false
                    repeat(30) {
                        val color=sample()
                        if(near(color,to)) {
                            assertTrue("Expected a visible fade",intermediate)
                            return
                        }
                        if(!near(color,from)) intermediate=true
                        SystemClock.sleep(24)
                    }
                    error("Wallpaper transition did not reach its target")
                }
                Thread.sleep(500)
                assertTrue(near(sample(),black))
                change(redKey,black,red)
                change(blueKey,red,blue)
                change("",blue,black)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun sevenTapsUnlockOnlyLocalAppearance() = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val root=File(ins.targetContext.cacheDir,"appearance-test-"+newId()).apply { mkdirs() }
        val repo=Repository(object:ContextWrapper(ins.targetContext){ override fun getFilesDir()=root })
        fun find(node:AccessibilityNodeInfo?,match:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
            if(node==null || match(node)) return node
            for(i in 0 until node.childCount) find(node.getChild(i),match)?.let {return it}
            return null
        }
        fun lookup(match:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
            if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
            return find(ins.uiAutomation.rootInActiveWindow,match)
        }
        try {
            repo.load()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme { SettingsFeedbackHost { AboutScreen(repo,{},{},{}) } } } }
                ins.waitForIdleSync()
                val rect=Rect()
                for(attempt in 1..40) {
                    if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                    lookup {it.text?.startsWith("Версия ")==true}?.getBoundsInScreen(rect)
                    if(!rect.isEmpty) break
                    SystemClock.sleep(100)
                }
                assertFalse("Version label must be visible",rect.isEmpty)
                fun tap(x:Float=rect.exactCenterX(),y:Float=rect.exactCenterY()) {
                    val now=SystemClock.uptimeMillis()
                    for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                        val event=MotionEvent.obtain(now,SystemClock.uptimeMillis(),action,x,y,0)
                        try { ins.sendPointerSync(event) } finally {event.recycle()}
                    }
                }
                fun submit(word:String) {
                    SystemClock.sleep(750)
                    val field=requireNotNull(lookup {it.isEditable})
                    assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,android.os.Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,word)
                    }))
                    SystemClock.sleep(250)
                    val button=Rect()
                    requireNotNull(lookup {it.text?.toString()=="Открыть"}).getBoundsInScreen(button)
                    tap(button.exactCenterX(),button.exactCenterY())
                    SystemClock.sleep(650)
                }
                repeat(7){tap(rect.right+10f)}
                assertFalse(repo.state.value.secretAppearance)
                repeat(6){tap()}
                assertFalse(repo.state.value.secretAppearance)
                tap()
                submit("Submarine")
                assertFalse(repo.state.value.secretAppearance)
                assertNull(lookup {it.isEditable})
                repeat(6){tap()}
                assertNull(lookup {it.isEditable})
                tap()
                submit(BuildConfig.APPEARANCE_UNLOCK_WORD)
                repeat(40){if(!repo.state.value.secretAppearance) SystemClock.sleep(50)}
                assertTrue(repo.state.value.secretAppearance)
                assertTrue(repo.state.value.nickTints.isEmpty())
            }
        } finally { root.deleteRecursively() }
    }
}
