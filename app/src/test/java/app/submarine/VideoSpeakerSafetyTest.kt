package app.submarine

import app.submarine.net.canAutoRouteVideoAudio
import app.submarine.net.farFromEar
import org.junit.Assert.*
import org.junit.Test

class VideoSpeakerSafetyTest {
    @Test fun newProfilesOfferVideoWithManualCameraAndAudio() {
        val defaults=app.submarine.core.VaultState()
        assertTrue(defaults.experimentalVideo && defaults.videoShortcut)
        assertFalse(defaults.answerWithCamera || defaults.incomingVideoSpeaker)
        val saved=defaults.copy(videoShortcut=false,answerWithCamera=true)
        val json=app.submarine.core.codec
        assertEquals(saved,json.decodeFromString(app.submarine.core.VaultState.serializer(),json.encodeToString(app.submarine.core.VaultState.serializer(),saved)))
    }
    @Test fun remoteVideoNeedsConfirmedFarAndAwakeScreen() {
        for(distance in listOf(-1f,0f,0.5f,4.99f,Float.NaN,Float.POSITIVE_INFINITY)) {
            assertFalse(canAutoRouteVideoAudio(farFromEar(distance,5f),true,true))
        }
        assertFalse(farFromEar(5f,0f))
        assertFalse(canAutoRouteVideoAudio(true,false,true))
        assertFalse(canAutoRouteVideoAudio(true,true,false))
        assertTrue(canAutoRouteVideoAudio(farFromEar(1f,1f),true,true))
        assertTrue(canAutoRouteVideoAudio(farFromEar(5f,8f),true,true))
    }
}
