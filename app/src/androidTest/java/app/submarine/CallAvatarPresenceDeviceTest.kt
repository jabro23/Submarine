package app.submarine

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.Peer
import app.submarine.net.CallPhase
import app.submarine.net.CallState
import app.submarine.net.RoomMember
import app.submarine.ui.CallScreen
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAvatarPresenceDeviceTest {
    @Test fun callAvatarsFollowTheirOwnRoutesAndSurvivingParticipant() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val direct=instrumentation.targetContext.getString(R.string.direct_transfer)
        val online="Активность за последние 5 минут"
        val idle="Активность за последние 15 минут"
        val offline="Нет недавней активности"
        val now=System.currentTimeMillis()
        val peer=Peer("a","Alice","",localName="Локальное имя")
        val call=mutableStateOf(CallState("fixture",peer.id,CallPhase.INCOMING))
        val presence=mutableStateOf(mapOf(peer.id to now))
        fun contains(node:AccessibilityNodeInfo?,label:String):Boolean {
            if(node==null) return false
            node.refresh()
            if(node.isVisibleToUser && (node.contentDescription?.toString()?.contains(label)==true || node.text?.toString()==label)) return true
            return (0 until node.childCount).any { contains(node.getChild(it),label) }
        }
        fun awaitLabels(vararg labels:String) {
            instrumentation.waitForIdleSync()
            SystemClock.sleep(800)
            val deadline=SystemClock.elapsedRealtime()+6000
            while(SystemClock.elapsedRealtime()<deadline) {
                if(labels.all { contains(instrumentation.uiAutomation.rootInActiveWindow,it) }) return
                SystemClock.sleep(80)
            }
            val root=instrumentation.uiAutomation.rootInActiveWindow
            fun descriptions(node:AccessibilityNodeInfo?):List<String> {
                if(node==null) return emptyList()
                return listOfNotNull(node.text?.toString(),node.contentDescription?.toString())+
                    (0 until node.childCount).flatMap { descriptions(node.getChild(it)) }
            }
            val missing=labels.filterNot { contains(root,it) }
            assertTrue("Missing labels: $missing. Visible: ${descriptions(root)}",missing.isEmpty())
        }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            val landscape=InstrumentationRegistry.getArguments().getString("landscapePreview")=="true"
            screen.onActivity { activity ->
                activity.setContent {
                    MaterialTheme {
                        CallScreen(call.value,peer,(activity.application as SubmarineApp).calls,false,true,
                            showActivity=true,contactPresence=presence.value)
                    }
                }
                if(landscape) activity.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            if(landscape) {
                val deadline=SystemClock.elapsedRealtime()+5000
                while(instrumentation.targetContext.resources.configuration.orientation!=android.content.res.Configuration.ORIENTATION_LANDSCAPE &&
                    SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(80)
                screen.onActivity { activity ->
                    assertTrue("Activity must be in landscape",
                        activity.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                }
            }
            awaitLabels(online,"Локальное имя")
            screen.onActivity { call.value=call.value.copy(phase=CallPhase.OUTGOING); presence.value=mapOf(peer.id to now-600_000) }
            awaitLabels(idle)
            screen.onActivity { call.value=call.value.copy(phase=CallPhase.CONNECTING); presence.value=mapOf(peer.id to now-1_200_000) }
            awaitLabels(offline)
            screen.onActivity { call.value=call.value.copy(phase=CallPhase.ACTIVE,viaRelay=true,connectedAt=SystemClock.elapsedRealtime()) }
            awaitLabels(online)
            screen.onActivity { call.value=call.value.copy(viaRelay=false) }
            awaitLabels(direct)
            screen.onActivity { call.value=call.value.copy(member=RoomMember("b","Чарли"),memberOnline=true,memberViaRelay=true) }
            awaitLabels(direct,online,"Чарли")
            screen.onActivity { call.value=call.value.copy(member=null,continuingWith=RoomMember("b","Чарли"),viaRelay=null,memberOnline=false) }
            awaitLabels(online,"Чарли")
            screen.onActivity { call.value=call.value.copy(viaYggdrasil=true) }
            awaitLabels(direct,"Чарли")
            screen.onActivity { call.value=call.value.copy(phase=CallPhase.ENDED,viaYggdrasil=false) }
            awaitLabels(offline,"Чарли")
        }
    }
}
