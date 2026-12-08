package app.submarine

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.ConfirmGroupRemoval
import app.submarine.ui.DeleteContactDialog
import org.junit.Assert.*
import org.junit.Test

class DeleteContactDialogTest {
    @Test fun contactConfirmationKeepsBothButtonsInPlace() = checkTimer(group=false)
    @Test fun groupDeletionWaitsFifteenSeconds() = checkTimer(group=true)
    @Test fun leaveConfirmationWaitsFiveSeconds() = checkTimer(group=true,leave=true)

    private fun checkTimer(group:Boolean,leave:Boolean=false) {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val duration=if(group && !leave) 15 else 5
        val countdown=(1..duration).map {
            if(leave) "Выйти через $it с" else context.getString(R.string.delete_confirmation_countdown,it)
        }
        val confirm=when {
            leave -> "Покинуть группу"
            group -> "Удалить у всех"
            else -> context.getString(R.string.ui_delete_2)
        }
        val cancel=context.getString(R.string.ui_cancellation)
        val visible=mutableStateOf(true)
        fun find(node:AccessibilityNodeInfo?,matches:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
            if(node==null || matches(node)) return node
            for(i in 0 until node.childCount) find(node.getChild(i),matches)?.let { return it }
            return null
        }
        fun await(matches:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo {
            repeat(40) {
                find(instrumentation.uiAutomation.rootInActiveWindow,matches)?.let { return it }
                SystemClock.sleep(100)
            }
            error("Expected dialog action did not appear")
        }
        fun button(node:AccessibilityNodeInfo):AccessibilityNodeInfo {
            return generateSequence(node) { it.parent }.firstOrNull {
                it.className=="android.widget.Button" || it.isClickable || !it.isEnabled
            } ?: node
        }
        fun bounds(node:AccessibilityNodeInfo)=Rect().also(button(node)::getBoundsInScreen)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    if(group) ConfirmGroupRemoval("Test group",dismiss={},leave=leave) { fail("Unexpected removal") }
                    else if(visible.value) DeleteContactDialog("Test contact",historyBackdrop=null,
                        onDismiss={ visible.value=false },onDelete={ fail("Unexpected deletion") })
                }
            } }
            val waiting=await { it.text?.toString() in countdown }
            assertFalse(button(waiting).isEnabled)
            val confirmBounds=bounds(waiting)
            val cancelBounds=if(group) null else bounds(await { it.isEnabled && it.text?.toString()==cancel })
            SystemClock.sleep(duration*1_000L-1_500)
            val ready=await { it.isEnabled && it.text?.toString()==confirm }
            if(!group) {
                assertEquals(confirmBounds,bounds(ready))
                var button=await { it.isEnabled && it.text?.toString()==cancel }
                assertEquals(cancelBounds,bounds(button))
                while(!button.isClickable) button=checkNotNull(button.parent)
                assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                instrumentation.waitForIdleSync()
                SystemClock.sleep(350)
                assertFalse(visible.value)
            }
        }
    }
}
