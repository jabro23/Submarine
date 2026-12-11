package app.submarine

import android.content.Intent
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.net.InternetLinkDetails
import app.submarine.net.LinkState
import app.submarine.ui.ConnectionInformation
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test

class ConnectionInformationTest {
    @Test fun collapseAnimatesTheGapBeforeTheFollowingItem() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val activity=ins.startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val positions=ConcurrentLinkedQueue<Int>()
        val expanded=mutableStateOf(false)
        val density=context.resources.displayMetrics.density
        fun await(condition:()->Boolean) {
            val until=SystemClock.elapsedRealtime()+5000
            while(SystemClock.elapsedRealtime()<until) {
                if(condition()) return
                Thread.sleep(25)
            }
            throw AssertionError("Connection details did not reach the expected state")
        }
        try {
            ins.runOnMainSync {
                activity.setContent {
                    MaterialTheme {
                        Column(verticalArrangement=Arrangement.spacedBy(14.dp)) {
                            ConnectionInformation(
                                LinkState(connected=true,detail="Соединение установлено",
                                    internetDetails=InternetLinkDetails("udp",false,30)),
                                expanded=expanded.value,onToggle={expanded.value=!expanded.value},
                                refresh={}
                            )
                            Text("Следующий пункт",Modifier.onGloballyPositioned {
                                positions.add(it.positionInRoot().y.roundToInt())
                            })
                        }
                    }
                }
            }
            await { positions.isNotEmpty() }
            val closed=positions.last()
            ins.runOnMainSync { expanded.value=true }
            await { (positions.lastOrNull() ?: closed)>closed+24*density }
            Thread.sleep(350)
            val opened=positions.last()
            positions.clear()
            ins.runOnMainSync { expanded.value=false }
            await { positions.lastOrNull()==closed }
            val frames=(listOf(opened)+positions.toList()).distinct()
            assertEquals(closed,frames.last())
            if(android.animation.ValueAnimator.areAnimatorsEnabled()) {
                assertTrue(frames.size>=3)
                assertTrue("The closing gap disappeared in one step: $frames",frames[frames.lastIndex-1]-closed<12*density)
            }
        } finally { ins.runOnMainSync { activity.finish() } }
    }
}
