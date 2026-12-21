package app.submarine.net

import app.submarine.core.DirectMessagePriority
import app.submarine.core.VaultState
import app.submarine.core.codec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectMessagePriorityTest {
    @Test fun directGraceIsBoundedEvenWhenTheClockMovesBackwards() {
        assertTrue(waitForDirectWindow(0,true))
        assertTrue(waitForDirectWindow(3000,true))
        assertTrue(!waitForDirectWindow(3001,true))
        assertTrue(!waitForDirectWindow(-1,true))
        assertTrue(!waitForDirectWindow(100,false))
    }

    @Test fun autoIsPreferredByDefaultAndSavedWebRtcChoiceIsRespected() {
        assertEquals(DirectMessagePriority.AUTO,codec.decodeFromString(VaultState.serializer(),"{}").directMessagePriority)
        val saved=codec.encodeToString(VaultState.serializer(),VaultState(directMessagePriority=DirectMessagePriority.WEBRTC))
        assertEquals(DirectMessagePriority.WEBRTC,codec.decodeFromString(VaultState.serializer(),saved).directMessagePriority)
    }

    @Test fun senderTriesItsPreferredRouteBeforeTheFallback()=runBlocking<Unit> {
        for((priority,direct,preferred) in listOf(
            Triple(DirectMessagePriority.WEBRTC,false,DirectMessagePriority.WEBRTC),
            Triple(DirectMessagePriority.YGGDRASIL,true,DirectMessagePriority.YGGDRASIL),
            Triple(DirectMessagePriority.AUTO,true,DirectMessagePriority.WEBRTC),
            Triple(DirectMessagePriority.AUTO,false,DirectMessagePriority.YGGDRASIL),
        )) {
            val alternate=if(preferred==DirectMessagePriority.WEBRTC) DirectMessagePriority.YGGDRASIL else DirectMessagePriority.WEBRTC
            val calls=mutableListOf<DirectMessagePriority>()
            fun attempt(route:DirectMessagePriority):Boolean {
                calls+=route
                return route==alternate
            }
            assertTrue(sendPreferredDirectMessage(priority,
                webRtc={ attempt(DirectMessagePriority.WEBRTC) },
                yggdrasil={ attempt(DirectMessagePriority.YGGDRASIL) },directWebRtc=direct))
            assertEquals(listOf(preferred,alternate),calls)
        }
    }

    @Test fun successOnThePreferredRouteDoesNotSendAgain()=runBlocking<Unit> {
        assertTrue(sendPreferredDirectMessage(DirectMessagePriority.YGGDRASIL,
            webRtc={ error("WebRTC must be skipped when Yggdrasil accepts the event") },yggdrasil={ true }))
    }
}
