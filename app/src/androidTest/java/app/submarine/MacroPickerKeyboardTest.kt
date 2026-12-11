package app.submarine

import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.WindowInsets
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
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.MacroVariablePicker
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class MacroPickerKeyboardTest {
    @Test fun openingTheMacroMenuKeepsTheEditorKeyboardVisible() {
        assumeTrue(Build.VERSION.SDK_INT>=30)
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        val accessibility=automation.serviceInfo
        val flags=accessibility.flags
        accessibility.flags=flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo=accessibility
        val button=AtomicReference<Pair<Int,Int>?>()
        fun await(condition:()->Boolean):Boolean {
            val until=SystemClock.elapsedRealtime()+5000
            while(SystemClock.elapsedRealtime()<until) {
                if(condition()) return true
                Thread.sleep(35)
            }
            return false
        }
        try {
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
                fun popupWindows():Set<String> = automation.executeShellCommand("dumpsys window windows").let {
                    ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().useLines { lines ->
                        lines.filter { line -> line.contains("Window{") && line.contains("Popup",ignoreCase=true) }.toSet()
                    }
                }
                val before=popupWindows()
                val (x,y)=checkNotNull(button.get())
                automation.executeShellCommand("input tap $x $y").let {
                    ParcelFileDescriptor.AutoCloseInputStream(it).use { input -> input.readBytes() }
                }
                assertTrue("Macro menu opened",await {
                    automation.windows.any { window ->
                        window.root?.findAccessibilityNodeInfosByText("Отправить радиограмму").orEmpty().isNotEmpty()
                    } || (popupWindows()-before).isNotEmpty()
                })
                assertTrue("Keyboard remains visible while the menu is open",keyboardVisible())
            }
        } finally {
            accessibility.flags=flags
            automation.serviceInfo=accessibility
        }
    }
}
