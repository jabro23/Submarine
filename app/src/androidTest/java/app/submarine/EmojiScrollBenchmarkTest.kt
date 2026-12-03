package app.submarine
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.MotionEvent
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.EmojiPicker
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
class EmojiScrollBenchmarkTest {
 @Test fun repeatedScrollingKeepsPickerResponsive() {
  val ins = InstrumentationRegistry.getInstrumentation()
  val frames = ConcurrentLinkedQueue<Long>()
  val listener = Window.OnFrameMetricsAvailableListener { _,metrics,_ -> frames.add(metrics.getMetric(FrameMetrics.TOTAL_DURATION)) }
  fun grid(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
   if(node == null) return null
   val rect = Rect(); node.getBoundsInScreen(rect)
   if(node.isScrollable && rect.height() > 300) return node
   for(i in 0 until node.childCount) grid(node.getChild(i))?.let { return it }; return null
  }
  ActivityScenario.launch(MainActivity::class.java).use { scenario ->
   scenario.onActivity { activity -> activity.setContent { MaterialTheme { Column(Modifier.fillMaxSize()) { Spacer(Modifier.weight(1f)); EmojiPicker(Modifier.fillMaxWidth().height(310.dp)) { false } } } } }
   Thread.sleep(2000)
   var found: AccessibilityNodeInfo? = null
   for(i in 0..30) { found = grid(ins.uiAutomation.rootInActiveWindow); if(found != null) break; Thread.sleep(100) }
   assertNotNull("Emoji grid must scroll",found)
   val rect = Rect(); found!!.getBoundsInScreen(rect)
   scenario.onActivity { it.window.addOnFrameMetricsAvailableListener(listener,Handler(Looper.getMainLooper())) }
   try {
    repeat(8) { direction ->
     val start = android.os.SystemClock.uptimeMillis()
     val a = rect.top+rect.height()*(if(direction%2 == 0) .82f else .20f)
     val b = rect.top+rect.height()*(if(direction%2 == 0) .20f else .82f)
     for(step in 0..16) {
      val action = if(step == 0) MotionEvent.ACTION_DOWN else if(step == 16) MotionEvent.ACTION_UP else MotionEvent.ACTION_MOVE
      val event = MotionEvent.obtain(start,android.os.SystemClock.uptimeMillis(),action,rect.centerX().toFloat(),a+(b-a)*step/16,0)
      event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
      ins.uiAutomation.injectInputEvent(event,true); event.recycle(); Thread.sleep(16)
     }
     Thread.sleep(160)
    }
   } finally { scenario.onActivity { it.window.removeOnFrameMetricsAvailableListener(listener) } }
   val sorted = frames.toList().sorted(); assertTrue(sorted.isNotEmpty())
   println("EMOJI_BENCH frames=${sorted.size} p90Ms=${sorted[(sorted.size*.9).toInt().coerceAtMost(sorted.lastIndex)]/1_000_000} over32=${sorted.count { it > 32_000_000 }}")
   assertNotNull(grid(ins.uiAutomation.rootInActiveWindow))
  }
 }
}
