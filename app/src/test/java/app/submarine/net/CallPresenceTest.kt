package app.submarine.net

import app.submarine.core.IDLE_ACTIVITY_MS
import app.submarine.core.RECENT_ACTIVITY_MS
import app.submarine.ui.activityLevel
import org.junit.Assert.assertEquals
import org.junit.Test

class CallPresenceTest {
    private val call=CallState("call","a",CallPhase.ACTIVE)

    @Test fun activeMediaOverridesStalePresenceAndChatRoute() {
        assertEquals(CallPresence(true,false),callPresence(call,"a",true))
        assertEquals(CallPresence(true,false),callPresence(call.copy(viaRelay=true),"a",true))
        assertEquals(CallPresence(true,true),callPresence(call.copy(viaRelay=false),"a",false))
        assertEquals(CallPresence(true,true),callPresence(call.copy(viaYggdrasil=true),"a",false))
    }

    @Test fun probeAndUnconfirmedInternetRouteAreNotDirect() {
        assertEquals(false,LinkState(connecting=true).confirmedDirectForCall())
        assertEquals(false,LinkState(connected=true).confirmedDirectForCall())
        assertEquals(false,LinkState(connected=true,internetDetails=InternetLinkDetails("udp",true,10)).confirmedDirectForCall())
        assertEquals(true,LinkState(connected=true,internetDetails=InternetLinkDetails("udp",false,10)).confirmedDirectForCall())
        assertEquals(true,LinkState(connected=true,viaYggdrasil=true).confirmedDirectForCall())
        assertEquals(true,LinkState(connected=true,lastLanActivity=1).confirmedDirectForCall())
    }

    @Test fun ringingConnectingAndEndedUseKnownChatRoute() {
        for(phase in listOf(CallPhase.PERMISSION,CallPhase.INCOMING,CallPhase.OUTGOING,CallPhase.CONNECTING,CallPhase.ENDED)) {
            val state=call.copy(phase=phase,viaRelay=false)
            assertEquals(CallPresence(false,false),callPresence(state,"a",false))
            assertEquals(CallPresence(false,true),callPresence(state,"a",true))
        }
        assertEquals(2,activityLevel(RECENT_ACTIVITY_MS-1))
        assertEquals(1,activityLevel(RECENT_ACTIVITY_MS))
        assertEquals(1,activityLevel(IDLE_ACTIVITY_MS-1))
        assertEquals(0,activityLevel(IDLE_ACTIVITY_MS))
    }

    @Test fun conferenceLegsHaveIndependentRoutesAndSurvivorIdentity() {
        val group=call.copy(member=RoomMember("b","Same"),viaRelay=false)
        assertEquals(CallPresence(true,true),callPresence(group,"a",false))
        assertEquals(CallPresence(false,false),callPresence(group,"b",false))
        val connected=group.copy(memberOnline=true,memberViaRelay=true)
        assertEquals(CallPresence(true,false),callPresence(connected,"b",false))
        assertEquals(CallPresence(true,true),callPresence(connected.copy(memberViaRelay=false),"b",false))
        val survivor=connected.copy(member=null,continuingWith=RoomMember("b","Same"),viaRelay=null)
        assertEquals("b",survivor.primaryMember().id)
        assertEquals(CallPresence(true,false),callPresence(survivor,"b",false))
        assertEquals(CallPresence(false,false),callPresence(survivor,"a",false))
        val reinvited=survivor.copy(member=RoomMember("c","Same"),memberOnline=false,memberViaRelay=null)
        assertEquals(CallPresence(false,false),callPresence(reinvited,"c",false))
    }
}
