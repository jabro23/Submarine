package app.submarine

import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.CallSettings
import app.submarine.ui.QuickSetup
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class VkLinkKeyboardTest {
    @Test fun calls()=verify(false)
    @Test fun quickSetup()=verify(true)

    private fun verify(quick:Boolean) {
        assumeTrue(Build.VERSION.SDK_INT>=30)
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val automation=instrumentation.uiAutomation
        val linkLabel=instrumentation.targetContext.getString(R.string.ui_link_to_vk_call)
        fun nodes(root:AccessibilityNodeInfo?):Sequence<AccessibilityNodeInfo> = sequence {
            if(root!=null) {
                yield(root)
                for(i in 0 until root.childCount) yieldAll(nodes(root.getChild(i)))
            }
        }
        fun current():List<AccessibilityNodeInfo> {
            if(Build.VERSION.SDK_INT>=33) automation.clearCache()
            return nodes(automation.rootInActiveWindow).toList()
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val repo=(activity.application as SubmarineApp).repository
                activity.setContent { MaterialTheme { Box(Modifier.systemBarsPadding()) {
                    if(quick) QuickSetup(repo) else CallSettings(repo,repo.state.collectAsState().value)
                } } }
            }
            fun touch(label:AccessibilityNodeInfo) {
                val r=Rect().also(label::getBoundsInScreen)
                android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("input tap "+r.centerX()+" "+r.centerY())).use { it.readBytes() }
            }
            var field:AccessibilityNodeInfo?=null
            var didEdit=false
            var sawVkSection=false
            var diagnostic=""
            for(i in 0 until 24) {
                val visible=current()
                sawVkSection=sawVkSection || visible.any { it.text?.toString()=="VK TURN" }
                val fields=visible.filter { it.isEditable && it.isEnabled && it.isVisibleToUser }
                val labelled=fields.firstOrNull { node ->
                    sequenceOf(node.hintText,node.text,node.contentDescription).any { it?.contains(linkLabel)==true }
                }
                if(sawVkSection || labelled!=null) {
                    val edit=visible.firstOrNull { it.text?.toString()==instrumentation.targetContext.getString(R.string.ui_change) }
                    field=labelled ?: fields.singleOrNull()
                    if(field!=null) break
                    if(edit!=null) {
                        val button=generateSequence(edit){it.parent}.firstOrNull {it.isClickable}
                        didEdit=button?.performAction(AccessibilityNodeInfo.ACTION_CLICK)==true
                        if(didEdit) { SystemClock.sleep(300);continue }
                    }
                }
                diagnostic="nodes="+visible.size+" vk="+sawVkSection+" edits="+fields.size+" editMode="+didEdit+
                    " labels="+visible.mapNotNull { it.text?.toString()?.take(50) }.takeLast(10)
                val r=Rect().also {automation.rootInActiveWindow?.getBoundsInScreen(it)}
                automation.executeShellCommand("input swipe "+r.centerX()+" "+(r.bottom-r.height()/5)+" "+r.centerX()+" "+(r.top+r.height()/4)+" 260").use { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes() }
                SystemClock.sleep(180)
            }
            assertTrue("VK link input is available ($diagnostic)",field!=null)
            var imeTop=0
            var inputBounds=Rect()
            repeat(3) {
                if(imeTop>0) return@repeat
                SystemClock.sleep(300)
                val visible=current().filter { it.isEditable && it.isEnabled && it.isVisibleToUser }
                val input=visible.firstOrNull { node ->
                    sequenceOf(node.hintText,node.text,node.contentDescription).any { it?.contains(linkLabel)==true }
                } ?: visible.singleOrNull() ?: return@repeat
                inputBounds=Rect().also(input::getBoundsInScreen)
                if(!input.performAction(AccessibilityNodeInfo.ACTION_CLICK)) touch(input)
                for(i in 0 until 20) {
                    scenario.onActivity {
                        val decor=it.window.decorView
                        val insets=decor.rootWindowInsets
                        if(insets.isVisible(WindowInsets.Type.ime())) imeTop=decor.height-insets.getInsets(WindowInsets.Type.ime()).bottom
                    }
                    if(imeTop>0) break
                    SystemClock.sleep(100)
                }
            }
            assertTrue("Keyboard opened (field=$inputBounds, editable nodes="+current().filter { it.isEditable }
                .map { "focused=${it.isFocused}, hint=${it.hintText}" }+")",imeTop>0)
            SystemClock.sleep(500)
            scenario.onActivity {
                val decor=it.window.decorView
                imeTop=decor.height-decor.rootWindowInsets.getInsets(WindowInsets.Type.ime()).bottom
            }
            val input=current().first {it.isEditable && it.isFocused}
            val bounds=Rect().also(input::getBoundsInScreen)
            assertTrue("field=$bounds keyboard top=$imeTop",bounds.height()>0 && bounds.bottom<=imeTop+1)
        }
    }
}
