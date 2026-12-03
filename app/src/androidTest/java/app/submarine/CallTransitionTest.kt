package app.submarine

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import app.submarine.net.*
import app.submarine.ui.CallScreen
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CallTransitionTest {
    @Test fun avatarTravelsThroughIntermediatePositionsAfterAnswer() {
        val first=CountDownLatch(1)
        val frames=CountDownLatch(3)
        val call=mutableStateOf(CallState("fixture","peer",CallPhase.OUTGOING))
        val positions=mutableSetOf<Int>()
        var initial=0
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.onActivity { activity -> activity.setContent {
                MaterialTheme { CallScreen(call.value,null,(activity.application as SubmarineApp).calls,false,true) {
                    Box(Modifier.size(80.dp).onGloballyPositioned {
                        val y=it.positionInWindow().y.toInt()
                        if(call.value.phase==CallPhase.OUTGOING) { initial=y; first.countDown() }
                        else if(y<initial && positions.add(y)) frames.countDown()
                    })
                } }
            } }
            assertTrue("Outgoing avatar displayed",first.await(8,TimeUnit.SECONDS))
            screen.onActivity { call.value=call.value.copy(phase=CallPhase.ACTIVE,connectedAt=android.os.SystemClock.elapsedRealtime()) }
            assertTrue("Avatar moves across several frames",frames.await(8,TimeUnit.SECONDS))
        }
    }
}
