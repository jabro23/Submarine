package app.submarine
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import android.view.accessibility.AccessibilityNodeInfo
import app.submarine.ui.DeleteContactDialog
import org.junit.Assert.*
import org.junit.Test
class DeleteContactDialogTest {
 @Test fun confirmationWaitsFifteenSeconds() = checkTimer(false)
 @Test fun groupConfirmationWaitsFifteenSeconds() = checkTimer(true)
 @Test fun leaveConfirmationWaitsFifteenSeconds() = checkTimer(true,true)
 private fun checkTimer(group:Boolean,leave:Boolean=false) {
  val instrumentation = InstrumentationRegistry.getInstrumentation()
  fun find(node: AccessibilityNodeInfo?,prefix: String): AccessibilityNodeInfo? {
   if(node == null) return null
   if(node.text?.toString()?.startsWith(prefix) == true) return node
   for(i in 0 until node.childCount) find(node.getChild(i),prefix)?.let { return it }
   return null
  }
  ActivityScenario.launch(MainActivity::class.java).use { scenario ->
   scenario.onActivity { it.setContent { MaterialTheme { if(group) app.submarine.ui.ConfirmGroupRemoval("Тестовая группа",{},leave=leave) {fail("Unexpected removal")} else DeleteContactDialog("Тестовый контакт",{}, { fail("No deletion should be triggered") }) } } }
   var disabled: AccessibilityNodeInfo? = null
   for(attempt in 0..30) {
    Thread.sleep(200)
    disabled = find(instrumentation.uiAutomation.rootInActiveWindow,if(leave) "Выйти через" else "Удалить через")
    if(disabled != null) break
   }
   assertNotNull("Countdown dialog must appear",disabled)
   var button = disabled!!
   while(button.parent != null && !button.isClickable) button = button.parent
   assertFalse(button.isEnabled)
   Thread.sleep(16000)
   val ready = find(instrumentation.uiAutomation.rootInActiveWindow,"Удалить")
   // Title also begins with Удалить: search for the exact action.
   fun enabledAction(node: AccessibilityNodeInfo?): Boolean {
    if(node == null) return false
    if(node.text?.toString() == (if(leave) "Покинуть группу" else if(group) "Удалить у всех" else "Удалить") && node.isEnabled) return true
    return (0 until node.childCount).any { enabledAction(node.getChild(it)) }
   }
   fun dump(node: AccessibilityNodeInfo?) {
    if(node == null) return
    if(node.text != null) println("TIMER_UI text=${node.text} enabled=${node.isEnabled} clickable=${node.isClickable}")
    for(i in 0 until node.childCount) dump(node.getChild(i))
   }
   dump(instrumentation.uiAutomation.rootInActiveWindow)
   assertTrue(enabledAction(instrumentation.uiAutomation.rootInActiveWindow))
  }
 }
}

