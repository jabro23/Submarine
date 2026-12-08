package app.submarine

import app.submarine.core.*
import app.submarine.net.SonarLoop
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class VkTurnSignalTest {
    @Test fun preservesAdvertisedTurnTransportsAndAddsTcpForAnUnqualifiedUrl() {
        val udp="turn:relay.vk.ru:3478?transport=udp"
        val secure="turns:relay.vk.ru:443?transport=tcp"
        val unspecified="turn:relay.vk.ru:443"
        assertEquals(listOf(udp,secure,"$unspecified?transport=tcp",unspecified),
            TurnServer(listOf(udp,secure,unspecified),"user","test").connectionUrls())
    }

    @Test fun sonarRingUsesTheCurrentPlaybackAnchorAcrossLoops() {
        val system=1_000_000_000L
        val beforeWrap=SonarLoop(2_050_000,system,1f,2_200)
        assertEquals(10f,beforeWrap.positionMs(system+160_000_000),.01f)
        val newAnchor=SonarLoop(80_000,system+250_000_000,1f,2_200)
        assertEquals(90f,newAnchor.positionMs(system+260_000_000),.01f)
        assertEquals(80f,newAnchor.copy(clockRate=0f).positionMs(system+300_000_000),.01f)
    }
    @Test fun onlyFreshOfferCanCarryTurn() {
        val now=System.currentTimeMillis()
        val config=TurnConfiguration(listOf(TurnServer(listOf("turn:95.163.34.187:19302"),"user","test")),now,now+600000)
        val offer=CallSignal(callId=newId(),kind=CallSignalKind.OFFER,turn=config)
        val decoded=Json.decodeFromString(CallSignal.serializer(),Json.encodeToString(CallSignal.serializer(),offer))
        assertEquals(config,decoded.turn)
        assertTrue(validCallSignal(decoded,now))
        assertFalse(validCallSignal(decoded.copy(kind=CallSignalKind.ICE),now))
        assertFalse(validTurnConfiguration(config,now+600001))
        assertFalse(validTurnUrl("turn:127.0.0.1:19302"))
        assertTrue(validCallSignal(offer.copy(turn=null),now))
    }
}
