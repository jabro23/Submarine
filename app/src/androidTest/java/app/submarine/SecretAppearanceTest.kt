package app.submarine

import android.content.ContextWrapper
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.newId
import app.submarine.data.Repository
import app.submarine.ui.AboutScreen
import app.submarine.ui.SettingsFeedbackHost
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SecretAppearanceTest {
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
                scenario.onActivity { activity -> activity.setContent { MaterialTheme { SettingsFeedbackHost { AboutScreen(repo,{},{}) } } } }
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
                submit("Aqwa")
                repeat(40){if(!repo.state.value.secretAppearance) SystemClock.sleep(50)}
                assertTrue(repo.state.value.secretAppearance)
                assertTrue(repo.state.value.nickTints.isEmpty())
            }
        } finally { root.deleteRecursively() }
    }
}
