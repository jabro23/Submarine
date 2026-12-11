package app.submarine

import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets as ComposeInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import app.submarine.ui.MacroVariablePicker
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class MacroPickerKeyboardTest {
    @Test fun openingTheMacroMenuKeepsTheEditorKeyboardVisible() {
        assumeTrue(Build.VERSION.SDK_INT>=30)
        val button=AtomicReference<Pair<Int,Int>?>()
        fun await(condition:()->Boolean):Boolean {
            val until=SystemClock.elapsedRealtime()+5000
            while(SystemClock.elapsedRealtime()<until) {
                if(condition()) return true
                Thread.sleep(35)
            }
            return false
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme {
                        val requester=remember { FocusRequester() }
                        val keyboard=LocalSoftwareKeyboardController.current
                        val preserve=ComposeInsets.ime.getBottom(LocalDensity.current)>0
                        LaunchedEffect(Unit) {
                            requester.requestFocus()
                            withFrameNanos {}
                            keyboard?.show()
                        }
                        Column(Modifier.padding(24.dp)) {
                            OutlinedTextField("Текст сообщения",{},Modifier.focusRequester(requester))
                            MacroVariablePicker(null,compact=true,radioAction={},preserveKeyboard=preserve,
                                modifier=Modifier.onGloballyPositioned {
                                    val center=it.localToScreen(Offset(it.size.width/2f,it.size.height/2f))
                                    if(center.x.isFinite() && center.y.isFinite()) button.set(center.x.roundToInt() to center.y.roundToInt())
                                },insert={})
                        }
                    }
                }
            }
            fun keyboardVisible():Boolean {
                var visible=false
                scenario.onActivity {
                    visible=it.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime())==true
                }
                return visible
            }
            assertTrue("Keyboard and macro button are visible",await { button.get()!=null && keyboardVisible() })
            var previous=emptySet<android.view.View>()
            val (x,y)=checkNotNull(button.get())
            scenario.onActivity { activity ->
                previous=WindowInspector.getGlobalWindowViews().toSet()
                val origin=IntArray(2)
                activity.window.decorView.getLocationOnScreen(origin)
                val whenDown=SystemClock.uptimeMillis()
                for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                    val event=MotionEvent.obtain(whenDown,SystemClock.uptimeMillis(),action,
                        (x-origin[0]).toFloat(),(y-origin[1]).toFloat(),0)
                    try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
                }
            }
            assertTrue("Macro menu opened",await {
                var menuOpened=false
                scenario.onActivity {
                    menuOpened=WindowInspector.getGlobalWindowViews().any { view ->
                        view !in previous && view.isShown && view.width>0 && view.height>0
                    }
                }
                menuOpened
            })
            assertTrue("Keyboard remains visible while the menu is open",keyboardVisible())
        }
    }
}
