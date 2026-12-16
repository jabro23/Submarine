package app.submarine

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.net.YggPeerSettings
import app.submarine.ui.YggPeerDiagnostics
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class YggDiagnosticsScrollTest {
    @Test fun followsExpansionToTheLastSettingAndCollapsesSmoothly() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext.applicationContext as SubmarineApp
        val title=app.getString(R.string.ygg_diagnostics_title)
        val priority=app.getString(R.string.ygg_diagnostics_custom_first)
        val scroll=ScrollState(0)
        val frames=CopyOnWriteArrayList<Pair<Int,Int>>()
        fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
            if(node==null || node.text?.toString()==label) return node
            for(index in 0 until node.childCount) find(node.getChild(index),label)?.let { return it }
            return null
        }
        fun node(label:String):AccessibilityNodeInfo? {
            if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
            return find(ins.uiAutomation.rootInActiveWindow,label)
        }
        fun clickHeader() {
            var button=checkNotNull(node(title))
            while(!button.isClickable) button=checkNotNull(button.parent)
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        fun waitFor(condition:()->Boolean)= (1..35).any { if(condition()) true else { SystemClock.sleep(70); false } }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                LaunchedEffect(scroll) {
                    while(true) withFrameNanos { frames.add(scroll.maxValue to scroll.value) }
                }
                Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(scroll).padding(24.dp)) {
                    Spacer(Modifier.height(840.dp))
                    YggPeerDiagnostics(app.repository,YggPeerSettings(custom="tls://example.org:443"),scroll,enabled=true)
                }
            } } }
            assertTrue(waitFor { frames.any { it.first in 1 until Int.MAX_VALUE } })
            val closed=frames.last().first
            scenario.onActivity { scroll.dispatchRawDelta(closed.toFloat()) }
            assertTrue(waitFor { node(title)!=null })
            frames.clear()
            clickHeader()
            assertTrue(waitFor { node(priority)?.isVisibleToUser==true && frames.lastOrNull()?.let { it.first>closed && it.first==it.second }==true })
            SystemClock.sleep(250)
            val open=frames.last().first
            assertEquals(open,frames.last().second)
            assertTrue("Scroll moves while the panel is still expanding",frames.any { it.first in (closed+1) until open && it.second>closed })
            scenario.onActivity { scroll.dispatchRawDelta((closed-scroll.value).toFloat()) }
            assertTrue(waitFor { node(title)?.isVisibleToUser==true })
            frames.clear()
            clickHeader()
            assertTrue(waitFor { frames.lastOrNull()?.first==closed })
            val sizes=frames.map { it.first }.distinct()
            assertTrue("Closing animates the height",sizes.size>=4)
            assertTrue("Closing keeps the final height change small",
                sizes[sizes.lastIndex-1]-closed <= 8*app.resources.displayMetrics.density)
            assertEquals(closed,frames.last().second)
        }
    }
}
