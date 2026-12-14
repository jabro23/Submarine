package app.submarine

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.ProfileSetupOffer
import app.submarine.ui.SubmarineTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileSetupDeviceTest {
    @Test fun actionsStayVisibleWhenTheSetupDetailsScroll() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val automation=instrumentation.uiAutomation
        val openLabel=context.getString(R.string.ui_open_quick_setup_2)
        val skipLabel=context.getString(R.string.ui_set_up_later)
        val titleLabel=context.getString(R.string.ui_profile_ready)

        fun nodes(root:AccessibilityNodeInfo?):Sequence<AccessibilityNodeInfo> = sequence {
            if(root!=null) {
                yield(root)
                for(i in 0 until root.childCount) yieldAll(nodes(root.getChild(i)))
            }
        }
        fun find(label:String):AccessibilityNodeInfo? {
            if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
            return nodes(automation.rootInActiveWindow).firstOrNull {
                it.isVisibleToUser && (it.text?.toString()==label || it.contentDescription?.toString()==label)
            }
        }
        fun bounds(node:AccessibilityNodeInfo)=Rect().also(node::getBoundsInScreen)
        fun await(condition:()->Boolean):Boolean {
            val deadline=SystemClock.uptimeMillis()+6_000
            do {
                if(condition()) return true
                SystemClock.sleep(100)
            } while(SystemClock.uptimeMillis()<deadline)
            return false
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    SubmarineTheme {
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                            Box(Modifier.fillMaxWidth().height(360.dp)) {
                                ProfileSetupOffer(open={},skip={})
                            }
                        }
                    }
                }
            }
            val actionsVisible=await { find(openLabel)!=null && find(skipLabel)!=null && find(titleLabel)!=null }
            assertTrue("Both actions are visible before scrolling. Visible text: "+
                nodes(automation.rootInActiveWindow).mapNotNull { it.text?.toString()?.take(70) }.take(18).toList(),actionsVisible)
            val openBounds=bounds(checkNotNull(find(openLabel)))
            val skipBounds=bounds(checkNotNull(find(skipLabel)))
            val title=checkNotNull(find(titleLabel))
            val initialTitleBounds=bounds(title)
            val scroll=generateSequence(title) { it.parent }.firstOrNull { it.isScrollable }
            assertNotNull("The setup details overflow the compact card",scroll)
            assertTrue(checkNotNull(scroll).performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
            assertTrue("The details move after scrolling",await { find(titleLabel)?.let(::bounds)!=initialTitleBounds })
            assertEquals(openBounds,bounds(checkNotNull(find(openLabel))))
            assertEquals(skipBounds,bounds(checkNotNull(find(skipLabel))))
        }
    }
}
