package app.submarine

import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.net.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.webrtc.*

class ConferenceMediaTest {
    @Test fun threeEndpointsExchangeControlOnEveryAudioPath() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
        val factory=PeerConnectionFactory.builder().createPeerConnectionFactory()
        val source=factory.createAudioSource(MediaConstraints())
        val tracks=(0..2).map { factory.createAudioTrack("silent"+it,source).apply {setEnabled(false)} }
        val paths=mutableMapOf<Pair<Int,Int>,ConferenceLeg>()
        val messages=mutableSetOf<Pair<Int,Int>>()
        val scope=CoroutineScope(Dispatchers.Main+SupervisorJob())
        val success=CompletableDeferred<Unit>()
        try {
            withContext(Dispatchers.Main) {
                for(a in 0..2) for(b in 0..2) if(a!=b) {
                    val config=PeerConnection.RTCConfiguration(emptyList()).apply { sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN }
                    paths[a to b]=ConferenceLeg(b.toString(),newId(),scope,factory,config,tracks[a],
                        { signal -> paths.getValue(b to a).receive(signal) },
                        { success.completeExceptionally(AssertionError("WebRTC failed on "+a+" to "+b)) },
                        { paths.getValue(a to b).control.send(JSONObject().put("from",a)) },
                        { data -> if(data.getInt("from")==b) messages.add(a to b); if(messages.size==6) success.complete(Unit) })
                }
                paths.forEach { (pair,leg) -> if(pair.first<pair.second) leg.describe(true) }
            }
            withTimeout(30000) { success.await() }
            assertEquals(6,messages.size)
        } finally {
            withContext(Dispatchers.Main) { paths.values.forEach { it.close() }; scope.cancel() }
            tracks.forEach { it.dispose() }; source.dispose(); factory.dispose()
        }
    }
}
