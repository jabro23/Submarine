package app.submarine.net

import app.submarine.core.DirectMessagePriority
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectMessagePriorityTest {
    @Test fun senderTriesItsPreferredRouteBeforeTheFallback()=runBlocking<Unit> {
        for(priority in DirectMessagePriority.entries) {
            val alternate=DirectMessagePriority.entries.single { it!=priority }
            val calls=mutableListOf<DirectMessagePriority>()
            fun attempt(route:DirectMessagePriority):Boolean {
                calls+=route
                return route==alternate
            }
            assertTrue(sendPreferredDirectMessage(priority,
                webRtc={ attempt(DirectMessagePriority.WEBRTC) },
                yggdrasil={ attempt(DirectMessagePriority.YGGDRASIL) }))
            assertEquals(listOf(priority,alternate),calls)
        }
    }

    @Test fun successOnThePreferredRouteDoesNotSendAgain()=runBlocking<Unit> {
        assertTrue(sendPreferredDirectMessage(DirectMessagePriority.YGGDRASIL,
            webRtc={ error("WebRTC must be skipped when Yggdrasil accepts the event") },yggdrasil={ true }))
    }
}
