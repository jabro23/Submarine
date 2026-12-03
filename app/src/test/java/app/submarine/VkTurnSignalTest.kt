package app.submarine

import app.submarine.core.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class VkTurnSignalTest {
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
