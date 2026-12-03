package app.submarine

import android.content.ContextWrapper
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.ui.Modifier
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
            val chat="a".repeat(64)
            repo.addPeer(Invitation(fingerprint=chat,name="Контакт",hosts=listOf("127.0.0.1")),"127.0.0.1")
            val avatar=ins.context.assets.open("loop.gif").use { android.util.Base64.encodeToString(it.readBytes(),android.util.Base64.NO_WRAP) }
            repo.peerProfile(chat,"Контакт","",avatar)
            val peer=repo.state.value.peers.single()
            repo.setCallsEnabled(false)
            repeat(36){ repo.send(chat,"Строка $it") }
            val rows=messages(repo.state.value,chat,repo.identity.id)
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
                scenario.onActivity { it.setContent { MaterialTheme { Box(Modifier.systemBarsPadding()) {
                    val opened=androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                    if(!opened.value) ChatRow(peer.displayName,"Тестовая переписка",false,false,photo=peer.avatar,actor=peer.id) { opened.value=true }
                    else ChatScreen(repo,chat,peer,rows,null,"",{},"",false,emptyList(),false,back={},cancel={},attach={},send={},call={},exportHistory={},clearHistory={},replySelection={},forwardSelection={},selected=emptySet(),toggle={},clearSelection={},deleteSelection={},editSelection={},menu={},open={},save={},info={})
                } } } }
                val preview=locate("Тестовая переписка")
                val x=preview.left-32*ins.targetContext.resources.displayMetrics.density
                val at=SystemClock.uptimeMillis()
                for(step in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                    val event=MotionEvent.obtain(at,SystemClock.uptimeMillis(),step,x,preview.exactCenterY(),0)
                    ins.uiAutomation.injectInputEvent(event,true); event.recycle()
                }
                tap("Аватар контакта"); tap("Закрыть аватар")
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
                val before=repo.state.value
                val id=rows[7].base.id
                repo.favoriteMessage(chat,id,true)
                assertEquals(before.outbox,repo.state.value.outbox)
                assertEquals(before.events,repo.state.value.events)
                assertEquals(before.chatPins,repo.state.value.chatPins)
                repo.load()
                assertEquals(listOf(id),repo.state.value.chatFavorites[chat])
                tap("Меню диалога"); tap("Избранное"); tap("Строка 7")
                locate("Избранное · 1 из 1")
                tap("Закрыть навигацию")
                repo.setFavoriteShortcut(true)
                repo.setPinShortcut(true)
                repo.setCallsEnabled(true)
                SystemClock.sleep(500)
                val menuBounds=locate("Меню диалога")
                val callBounds=locate("Позвонить")
                val videoBounds=locate("Видеовызов")
                repeat(2) {
                    val command="input swipe ${videoBounds.centerX()} ${callBounds.centerY()} ${callBounds.left+2} ${callBounds.centerY()} 220"
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
                    SystemClock.sleep(400)
                }
                val afterSwipe=locate("Меню диалога")
                assertEquals(menuBounds.left,afterSwipe.left)
                assertEquals(menuBounds.right,afterSwipe.right)
                tap("К последнему избранному сообщению")
                locate("Избранное · 1 из 1")
                tap("Закрыть навигацию")
                repo.favoriteMessage(chat,id,false)
                repo.pinMessage(chat,rows[23].base.id,false)
                repo.pinMessage(chat,rows[4].base.id,false)
                tap("Меню диалога")
                assertNull(find(ins.uiAutomation.rootInActiveWindow,"Избранное"))
                assertNull(find(ins.uiAutomation.rootInActiveWindow,"Закрепления"))
            }
        } finally { root.deleteRecursively() }
    }
}
