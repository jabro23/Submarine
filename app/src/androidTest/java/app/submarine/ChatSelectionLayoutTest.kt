package app.submarine
import android.content.ContextWrapper
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
class ChatSelectionLayoutTest {
 @Test fun selectingDoesNotMoveMessages() = runBlocking {
  val ins = InstrumentationRegistry.getInstrumentation(); val app = ins.targetContext
  val root = File(app.cacheDir,"selection-fixture-${newId()}").apply { mkdirs() }
  val ctx = object: ContextWrapper(app) { override fun getFilesDir() = root }
  fun find(node: AccessibilityNodeInfo?,text: String): AccessibilityNodeInfo? {
   if(node == null) return null
   if(node.text?.toString() == text || node.contentDescription?.toString() == text) return node
   for(i in 0 until node.childCount) find(node.getChild(i),text)?.let { return it }; return null
  }
  fun bounds(text: String): Rect {
   if(android.os.Build.VERSION.SDK_INT >= 33) ins.uiAutomation.clearCache()
   for(i in 0..30) { find(ins.uiAutomation.rootInActiveWindow,text)?.let { return Rect().also(it::getBoundsInScreen) }; Thread.sleep(100) }
   error("Missing fixture text")
  }
  try {
   val repo = Repository(ctx); repo.load()
   val messages = (0..18).map { val e = Event(chatId = "peer",origin = repo.identity.id,timestamp=1000L+it,text = "Selection fixture $it"); Message(e,e.text,false,false,true,false) }
   val visibleMessages=mutableStateOf(messages)
   val selected = mutableStateOf<Set<String>>(emptySet())
   ActivityScenario.launch(MainActivity::class.java).use { scenario ->
    scenario.onActivity { activity -> activity.setContent { MaterialTheme {
     ChatScreen(repo,"peer",null,visibleMessages.value,null,"",{},"",false,emptyList(),false,back = {},cancel = {},attach = {},send = {},call = {},exportHistory = {},clearHistory = {},replySelection = {},forwardSelection = {},selected = selected.value,toggle = {},clearSelection = {},deleteSelection = {},editSelection = {},menu = {},open = {},save = {},info = {})
    } } }
    Thread.sleep(1500)
    val before = bounds("Selection fixture 18")
    scenario.onActivity { selected.value = setOf(messages.last().base.id) }
    Thread.sleep(700)
    assertEquals("Selection must preserve message position and width",before,bounds("Selection fixture 18"))
    assertNotNull(find(ins.uiAutomation.rootInActiveWindow,"Переслать"))
    val closeButton = bounds("Отменить выделение")
    val singleDelete = bounds("Удалить")
    val singleForward = bounds("Переслать")
    assertTrue(closeButton.bottom <= before.top)
    scenario.onActivity { selected.value = messages.takeLast(2).map { it.base.id }.toSet() }
    Thread.sleep(600)
    ins.uiAutomation.waitForIdle(250,5000)
    for(attempt in 0..30) {
     if(android.os.Build.VERSION.SDK_INT >= 33) ins.uiAutomation.clearCache()
     if(find(ins.uiAutomation.rootInActiveWindow,"Ответить")==null) break
     Thread.sleep(100)
    }
    assertEquals(closeButton,bounds("Отменить выделение"))
    assertNull(find(ins.uiAutomation.rootInActiveWindow,"Ответить"))
    assertEquals(singleDelete,bounds("Удалить"))
    assertTrue("Compact actions should move right",bounds("Переслать").centerX()>singleForward.centerX())
    assertEquals(before,bounds("Selection fixture 18"))
    scenario.onActivity { selected.value = messages.takeLast(12).map { it.base.id }.toSet() }
    Thread.sleep(600)
    assertEquals(singleDelete,bounds("Удалить"))
    assertEquals(closeButton,bounds("Отменить выделение"))
    scenario.onActivity { selected.value = setOf(messages.last().base.id) }
    Thread.sleep(600)
    assertEquals(closeButton,bounds("Отменить выделение"))
    assertNotNull(find(ins.uiAutomation.rootInActiveWindow,"Ответить"))
    assertEquals(singleDelete,bounds("Удалить"))
    scenario.onActivity { selected.value = emptySet() }
    Thread.sleep(500)
    assertEquals(before,bounds("Selection fixture 18"))
    val originalGap=before.top-bounds("Selection fixture 17").bottom
    repo.mergeMinuteMessages(true)
    repo.showEachMessageTime(false)
    Thread.sleep(900)
    val compactGap=bounds("Selection fixture 18").top-bounds("Selection fixture 17").bottom
    assertTrue("Merged text should have a smaller gap",compactGap<originalGap)
    repo.showEachMessageTime(true)
    val short=messages.takeLast(2).mapIndexed { index,m -> m.copy(text=if(index==0) "да" else "ок",delivered=false) }
    scenario.onActivity { visibleMessages.value=short }
    Thread.sleep(500)
    val shortBounds=bounds("ок")
    for(next in listOf(short.last().copy(delivered=true),short.last().copy(read=true))) {
     scenario.onActivity { visibleMessages.value=listOf(short.first(),next) }
     Thread.sleep(450)
     assertEquals("Delivery text must preserve the merged bubble edge",shortBounds,bounds("ок"))
    }
    val previousSpacing=bounds("ок").top-bounds("да").bottom
    val original=short.last()
    val next=original.copy(base=original.base.copy(id=newId(),timestamp=original.base.timestamp+1),text="ну")
    scenario.onActivity { visibleMessages.value=visibleMessages.value+next }
    Thread.sleep(400)
    assertEquals("Appended message must share the existing seam",previousSpacing,bounds("ну").top-bounds("ок").bottom)
    scenario.onActivity { visibleMessages.value=messages }
    Thread.sleep(650)
    val oldBottom=bounds("Selection fixture 18").bottom
    val tail=messages.last()
    val appended=tail.copy(base=tail.base.copy(id=newId(),timestamp=tail.base.timestamp+1),text="Selection fixture 19")
    scenario.onActivity { visibleMessages.value=messages+appended }
    Thread.sleep(650)
    assertTrue("Scroll should follow the expanding final bubble",kotlin.math.abs(bounds("Selection fixture 19").bottom-oldBottom)<=2)


   }
  } finally { check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile); root.deleteRecursively() }
 }
}
