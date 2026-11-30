package app.submarine

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import app.submarine.ui.LocalMessageTextRight
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.MessageBubbleContent
import org.junit.Assert.*
import org.junit.Test

class MessageCheckLayoutTest {
    @Test fun shortBubbleTracksStatusWidthAndTextAlignment() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val status=mutableStateOf<String?>(null)
        fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
            if(node==null) return null
            if(node.text?.toString()==label || node.contentDescription?.toString()==label) return node
            for(i in 0 until node.childCount) find(node.getChild(i),label)?.let {return it}
            return null
        }
        fun bounds(label:String):Rect {
            repeat(30) {
                if(android.os.Build.VERSION.SDK_INT>=33) instrumentation.uiAutomation.clearCache()
                find(instrumentation.uiAutomation.rootInActiveWindow,label)?.let {return Rect().also(it::getBoundsInScreen)}
                Thread.sleep(100)
            }
            error("Missing $label")
        }
        val reacting=mutableStateOf(false)
        val right=mutableStateOf(false)
        val mode=mutableStateOf("Галочки")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { MaterialTheme {
                CompositionLocalProvider(LocalMessageTextRight provides right.value) {
                androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.CenterEnd) {
                    MessageBubbleContent(Modifier.semantics {contentDescription="bubble"},6.dp,"12:34",status.value,mode.value,reactions=if(reacting.value) { { app.submarine.ui.ReactionList(mapOf("peer" to "👍","self" to "👍"),{it}) {} } } else null) {Text("я")}
                }
            } } } }
            var width=bounds("bubble").width()
            var previousX:Int?=null
            for(label in listOf("в очереди","на Диске","доставлено","прочитано")) {
                scenario.onActivity {status.value=label}
                Thread.sleep(400)
                val mark=bounds(label)
                val time=bounds("12:34")
                val currentWidth=bounds("bubble").width()
                if(previousX!=null) assertEquals(width,currentWidth)
                width=currentWidth
                val bubble=bounds("bubble")
                assertTrue(mark.left>=bubble.left && mark.right<=bubble.right)
                assertTrue(mark.left>=time.right)
                previousX?.let { old -> assertEquals(old,time.left) }
                previousX=time.left
                assertTrue(kotlin.math.abs(mark.centerY()-time.centerY())<=1)
            }
            val left=bounds("я")
            scenario.onActivity { right.value=true }; Thread.sleep(350)
            val aligned=bounds("я")
            assertTrue(aligned.left>left.left)
            assertEquals(left.width(),aligned.width())
            assertEquals(width,bounds("bubble").width())
            scenario.onActivity { mode.value="Расширенный"; status.value="на Диске" }
            Thread.sleep(400)
            val textBubble=bounds("bubble")
            val shortTime=bounds("12:34")
            scenario.onActivity {status.value="доставлено"}
            Thread.sleep(400)
            val longTime=bounds("12:34")
            assertTrue("long=$longTime short=$shortTime",longTime.left<shortTime.left)
            assertTrue(bounds("bubble").width()>textBubble.width())
            assertEquals(textBubble.right,bounds("bubble").right)
            assertEquals(shortTime.centerY(),longTime.centerY())
            scenario.onActivity {status.value="на Диске"}
            Thread.sleep(400)
            assertEquals(shortTime,bounds("12:34"))
            val bodyBefore=bounds("я")
            val heightBefore=bounds("bubble").height()
            scenario.onActivity { reacting.value=true }
            val reaction=bounds("👍 2")
            assertEquals(heightBefore,bounds("bubble").height())
            assertEquals(bodyBefore.top,bounds("я").top)
            assertTrue("reaction hit area=$reaction, clock=$shortTime",shortTime.centerY() in reaction.top..reaction.bottom)
        }
    }
}
