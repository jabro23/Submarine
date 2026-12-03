package app.submarine
import android.app.NotificationManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
class IncomingNotificationActionTest {
 @Test fun actsOnIncomingNotification() {
  val ins=InstrumentationRegistry.getInstrumentation()
  val mode=InstrumentationRegistry.getArguments().getString("callAction") ?: "decline"
  val manager=ins.targetContext.getSystemService(NotificationManager::class.java)
  ActivityScenario.launch(MainActivity::class.java).use {
   Thread.sleep(1500)
   ins.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
   println("CALL_ACTION_READY $mode")
   var notification: android.app.Notification? = null
   for(i in 0..900) {
    notification=manager.activeNotifications.firstOrNull { it.id == 2002 }?.notification
    if(notification != null) break
    Thread.sleep(100)
   }
   assertNotNull("Incoming notification must be posted in background",notification)
   assertNotEquals("background-connection",notification!!.channelId)
   assertNotEquals("submarine-background",notification!!.group)
   val label=if(mode == "answer") "Ответить" else "Отклонить"
   val action=notification!!.actions.firstOrNull { it.title.toString() == label }
   assertNotNull("Missing call action: $label",action)
   action!!.actionIntent.send()
   for(i in 0..100) { if(manager.activeNotifications.none { it.id == 2002 }) break; Thread.sleep(100) }
   assertTrue("Action must dismiss ringing notification",manager.activeNotifications.none { it.id == 2002 })
   println("CALL_ACTION_OK $mode")
   if(mode == "answer") {
    fun find(n: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
     if(n == null) return null
     if(n.text?.toString() == "Завершить") return n
     for(j in 0 until n.childCount) find(n.getChild(j))?.let { return it }
     return null
    }
    var end: android.view.accessibility.AccessibilityNodeInfo? = null
    for(i in 0..50) { end=find(ins.uiAutomation.rootInActiveWindow); if(end != null) break; Thread.sleep(100) }
    assertNotNull("Answer must open call screen",end)
    var clickable=end
    while(clickable != null && !clickable.isClickable) clickable=clickable.parent
    clickable?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
   }
  }
 }
}
