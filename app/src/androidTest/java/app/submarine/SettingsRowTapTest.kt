package app.submarine

import androidx.compose.foundation.layout.Box
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.Rect
import android.os.SystemClock
import android.view.MotionEvent

import androidx.activity.compose.setContent
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.RadioSetting
import app.submarine.ui.Toggle
import org.junit.Assert.*
import org.junit.Test

class SettingsRowTapTest {
    @Test fun labelEmptySpaceAndIndicatorShareOneAction() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val checked=mutableStateOf(false)
        val selected=mutableStateOf(false)
        var changes=0
        val rows=mutableMapOf<String,Rect>()
        fun position(label:String)=Modifier.onGloballyPositioned { rows[label]=it.boundsInWindow() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun tap(label:String,fraction:Float) {
                scenario.onActivity { activity ->
                    val bounds=rows.getValue(label)
                    val start=SystemClock.uptimeMillis()
                    for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                        val event=MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,bounds.left+bounds.width*fraction,bounds.center.y,0)
                        activity.dispatchTouchEvent(event);event.recycle()
                    }
                }
                ins.waitForIdleSync()
            }
            scenario.onActivity { it.setContent { MaterialTheme { Column(Modifier.systemBarsPadding()) {
                Box(position("Switch fixture")) { Toggle("Switch fixture",checked.value) {value->checked.value=value;changes++} }
                Box(position("Radio fixture")) { RadioSetting("Radio fixture",selected.value) {selected.value=true;changes++} }
                Box(position("Disabled fixture")) { Toggle("Disabled fixture",false,enabled=false) {changes++} }
            } } } }
            Thread.sleep(700)
            tap("Switch fixture",0.08f); assertTrue(checked.value)
            tap("Switch fixture",0.55f); assertFalse(checked.value)
            tap("Switch fixture",0.93f); assertTrue(checked.value)
            tap("Radio fixture",0.85f); assertTrue(selected.value)
            tap("Disabled fixture",0.50f); assertEquals(4,changes)
        }
    }
}
