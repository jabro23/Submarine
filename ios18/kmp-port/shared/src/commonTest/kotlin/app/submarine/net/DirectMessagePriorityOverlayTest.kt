package app.submarine.net

import app.submarine.core.DirectMessagePriority
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectMessagePriorityOverlayTest {
    @Test fun explicitChoiceAndAutomaticRoutingUseTheAndroidPolicy() {
        assertFalse(DirectMessagePriority.WEBRTC.prefersYggdrasil(directWebRtc=false))
        assertTrue(DirectMessagePriority.YGGDRASIL.prefersYggdrasil(directWebRtc=true))
        assertFalse(DirectMessagePriority.AUTO.prefersYggdrasil(directWebRtc=true))
        assertTrue(DirectMessagePriority.AUTO.prefersYggdrasil(directWebRtc=false))
    }
}