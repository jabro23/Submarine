package app.submarine

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.*
import org.junit.Assert.*
import org.junit.Test

class SettingsFeedbackLayoutTest {
    @Test fun overlayDoesNotMoveForm() {
        val ins=InstrumentationRegistry.getInstrumentation()
        var y=-1f
        lateinit var report:(String,Boolean)->Unit
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { MaterialTheme { SettingsFeedbackHost {
                report=LocalSettingsFeedback.current
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    Text("Профиль"); Spacer(Modifier.height(120.dp))
                    Text("Поле профиля",Modifier.onGloballyPositioned { y=it.positionInWindow().y })
                }
            } } } }
            ins.waitForIdleSync();Thread.sleep(350)
            val initial=y
            assertTrue(initial>0)
            scenario.onActivity {report("Профиль сохранён",true)}
            for(wait in listOf(120L,300L,4200L)) {
                Thread.sleep(wait); ins.waitForIdleSync()
                assertEquals(initial,y,0f)
            }
        }
    }
}
