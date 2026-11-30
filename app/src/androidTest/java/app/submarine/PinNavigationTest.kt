package app.submarine

import android.content.ContextWrapper
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class PinNavigationTest {
    @Test fun listBackAndCloseKeepNavigationInTheChat() = runBlocking<Unit> {
        val ins=InstrumentationRegistry.getInstrumentation()
        val root=File(ins.targetContext.cacheDir,"pin-fixture-"+newId()).apply {mkdirs()}
        try {
            val repo=Repository(object:ContextWrapper(ins.targetContext){ override fun getFilesDir()=root })
            repo.load()
            val chat=repo.identity.id
            repeat(36){ repo.send(chat,"Строка $it") }
            val rows=messages(repo.state.value,chat,chat)
            repo.pinMessage(chat,rows[23].base.id,true)
            repo.pinMessage(chat,rows[4].base.id,true)
            fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
                if(node==null) return null
                if(node.text?.toString()==label || node.contentDescription?.toString()==label) return node
                for(i in 0 until node.childCount) find(node.getChild(i),label)?.let { return it }
                return null
            }
            fun locate(label:String):Rect {
                repeat(45) {
                    if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                    find(ins.uiAutomation.rootInActiveWindow,label)?.let { return Rect().also(it::getBoundsInScreen) }
                    SystemClock.sleep(80)
                }
                error("Missing UI element: $label")
            }
            fun tap(label:String) {
                locate(label)
                var node=find(ins.uiAutomation.rootInActiveWindow,label)
                while(node!=null && !node.isClickable) node=node.parent
                check(node?.performAction(AccessibilityNodeInfo.ACTION_CLICK)==true) { "Cannot click $label" }
                SystemClock.sleep(300)
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.setContent { MaterialTheme {
                    ChatScreen(repo,chat,null,rows,null,"",{},"",false,emptyList(),false,back={},cancel={},attach={},send={},call={},exportHistory={},clearHistory={},replySelection={},forwardSelection={},selected=emptySet(),toggle={},clearSelection={},deleteSelection={},editSelection={},menu={},open={},save={},info={})
                } } }
                tap("К последнему закреплению")
                locate("Закрепления · 1 из 2")
                tap("Следующее закрепление")
                locate("Закрепления · 2 из 2")
                tap("Закрыть навигацию")
                locate("Строка 23")
                repo.setPinShortcut(false)
                SystemClock.sleep(450)
                if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                assertNull(find(ins.uiAutomation.rootInActiveWindow,"К последнему закреплению"))
                tap("Меню диалога"); tap("Закрепления"); tap("Строка 4")
                locate("Закрепления · 1 из 2")
                ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                locate("Закрыть список")
                tap("Строка 23"); tap("Закрыть навигацию")
                locate("Строка 23")
            }
        } finally { root.deleteRecursively() }
    }
}
