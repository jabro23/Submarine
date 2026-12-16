package app.submarine

import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.net.CallControl
import app.submarine.net.CallFrames
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.webrtc.*
import org.json.JSONObject

class VideoMediaTest {
    @Test fun receiveSyntheticVideoWhileOwnCameraStaysOff() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
        val egl=EglBase.create()
        val factory=PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext,true,true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext)).createPeerConnectionFactory()
        val sources=List(2){ factory.createVideoSource(false) }
        val tracks=sources.mapIndexed { i,source -> factory.createVideoTrack("camera"+i,source).apply {setEnabled(false)} }
        val endpoints=mutableListOf<PeerConnection>()
        val controls=mutableListOf<CallControl>()
        val ice=List(2){mutableListOf<IceCandidate>()}
        val remoteSet=BooleanArray(2)
        val scope=CoroutineScope(Dispatchers.Main+SupervisorJob())
        val opened=List(2){CompletableDeferred<Unit>()}
        val cameraOn=CompletableDeferred<Unit>()
        val cameraOff=CompletableDeferred<Unit>()
        val image=CompletableDeferred<Unit>()
        val floatingImage=CompletableDeferred<Unit>()
        val frames=CallFrames().apply {
            addSink(VideoSink { frame -> if(frame.rotatedWidth==320 && frame.rotatedHeight==240) image.complete(Unit) })
            addSink(VideoSink { frame -> if(frame.rotatedWidth==320 && frame.rotatedHeight==240) floatingImage.complete(Unit) })
        }
        fun sdp(created:(SessionDescription)->Unit={},set:()->Unit={})=object:SdpObserver {
            override fun onCreateSuccess(s:SessionDescription){scope.launch {created(s)}}
            override fun onSetSuccess(){scope.launch {set()}}
            override fun onCreateFailure(e:String){image.completeExceptionally(AssertionError(e))}
            override fun onSetFailure(e:String){image.completeExceptionally(AssertionError(e))}
        }
        try {
            withContext(Dispatchers.Main) {
                repeat(2) { i ->
                    val dst=1-i
                    val config=PeerConnection.RTCConfiguration(emptyList()).apply {sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN}
                    val pc=checkNotNull(factory.createPeerConnection(config,object:PeerConnection.Observer {
                        override fun onAddTrack(r:RtpReceiver,streams:Array<out MediaStream>) { if(i==1) (r.track() as? VideoTrack)?.addSink(frames) }
                        override fun onIceCandidate(c:IceCandidate) {scope.launch {if(remoteSet[dst]) endpoints[dst].addIceCandidate(c) else ice[dst].add(c)}}
                        override fun onSignalingChange(s:PeerConnection.SignalingState) {}
                        override fun onIceConnectionChange(s:PeerConnection.IceConnectionState) {}
                        override fun onIceConnectionReceivingChange(flag:Boolean) {}
                        override fun onIceGatheringChange(s:PeerConnection.IceGatheringState) {}
                        override fun onIceCandidatesRemoved(c:Array<out IceCandidate>) {}
                        override fun onAddStream(s:MediaStream) {}
                        override fun onRemoveStream(s:MediaStream) {}
                        override fun onDataChannel(c:DataChannel) {}
                        override fun onRenegotiationNeeded() {}
                    }))
                    endpoints.add(pc); pc.addTrack(tracks[i],listOf("submarine"))
                    controls.add(CallControl(scope,pc,{ opened[i].complete(Unit) },{ data ->
                        if(i==1 && data.optString("t")=="camera") (if(data.optBoolean("on")) cameraOn else cameraOff).complete(Unit)
                    }))
                }
                fun negotiate(i:Int) {
                    val dst=1-i
                    val ob=sdp(created={desc ->
                        endpoints[i].setLocalDescription(sdp(set={
                            endpoints[dst].setRemoteDescription(sdp(set={
                                remoteSet[dst]=true; ice[dst].forEach {endpoints[dst].addIceCandidate(it)}; ice[dst].clear()
                                if(i==0) negotiate(1)
                            }),desc)
                        }),desc)
                    })
                    if(i==0) endpoints[i].createOffer(ob,MediaConstraints()) else endpoints[i].createAnswer(ob,MediaConstraints())
                }
                negotiate(0)
            }
            withTimeout(20000) { opened.forEach {it.await()} }
            assertTrue(controls[0].send(JSONObject().put("t","camera").put("on",true)))
            withTimeout(5000) {cameraOn.await()}
            assertFalse(tracks[1].enabled())
            tracks[0].setEnabled(true)
            sources[0].capturerObserver.onCapturerStarted(true)
            withTimeout(10000) {
                while(!image.isCompleted || !floatingImage.isCompleted) {
                    val frame=VideoFrame(JavaI420Buffer.allocate(320,240),0,System.nanoTime())
                    sources[0].capturerObserver.onFrameCaptured(frame); frame.release(); delay(50)
                }
                image.await()
                floatingImage.await()
            }
            tracks[0].setEnabled(false); sources[0].capturerObserver.onCapturerStopped()
            assertTrue(controls[0].send(JSONObject().put("t","camera").put("on",false)))
            withTimeout(5000) {cameraOff.await()}
            assertFalse(tracks[1].enabled())
        } finally {
            withContext(Dispatchers.Main) { scope.cancel(); controls.forEach {it.close()}; endpoints.forEach { it.close(); it.dispose() } }
            tracks.forEach {it.dispose()}; sources.forEach {it.dispose()}; factory.dispose(); egl.release()
        }
    }
}
