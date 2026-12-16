package app.submarine

import android.content.Context
import android.util.Base64
import app.submarine.net.closeYggCallRelay
import app.submarine.net.openYggCallRelay
import app.submarine.net.parseYggLocalMedia
import kotlinx.coroutines.*
import org.webrtc.*
import java.io.File

private open class MediaSdpObserver : SdpObserver {
    override fun onCreateSuccess(description:SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(error:String) {}
    override fun onSetFailure(error:String) {}
}

internal suspend fun verifyYggVideoPath(
    app:Context,role:String,call:String,peer:String,addresses:Set<String>,stage:(String)->Unit
)=coroutineScope {
    val outgoing=File(app.cacheDir,"ygg-media-$role.local")
    val incoming=File(app.cacheDir,"ygg-media-$role.remote")
    PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
    val factory=PeerConnectionFactory.builder().setVideoEncoderFactory(SoftwareVideoEncoderFactory())
        .setVideoDecoderFactory(SoftwareVideoDecoderFactory()).createPeerConnectionFactory()
    val source=factory.createVideoSource(false)
    val track=factory.createVideoTrack("synthetic-video",source)
    val host=CompletableDeferred<IceCandidate>()
    val connected=CompletableDeferred<Unit>()
    val frameReceived=CompletableDeferred<Unit>()
    val config=PeerConnection.RTCConfiguration(emptyList()).apply {
        sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN
        bundlePolicy=PeerConnection.BundlePolicy.MAXBUNDLE
    }
    val observer=object:PeerConnection.Observer {
        override fun onSignalingChange(state:PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(state:PeerConnection.IceConnectionState) {
            if(state==PeerConnection.IceConnectionState.CONNECTED || state==PeerConnection.IceConnectionState.COMPLETED)
                connected.complete(Unit)
        }
        override fun onIceConnectionReceivingChange(receiving:Boolean) {}
        override fun onIceGatheringChange(state:PeerConnection.IceGatheringState) {}
        override fun onIceCandidate(candidate:IceCandidate) {
            if(parseYggLocalMedia(candidate,addresses)!=null) host.complete(candidate)
        }
        override fun onIceCandidatesRemoved(candidates:Array<out IceCandidate>) {}
        override fun onAddStream(stream:MediaStream) {}
        override fun onRemoveStream(stream:MediaStream) {}
        override fun onDataChannel(channel:DataChannel) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver:RtpReceiver,streams:Array<out MediaStream>) {
            (receiver.track() as? VideoTrack)?.addSink { frameReceived.complete(Unit) }
        }
    }
    val connection=checkNotNull(factory.createPeerConnection(config,observer))
    val caller=role=="offer"
    suspend fun receiveSdp(type:SessionDescription.Type):SessionDescription {
        withTimeout(60_000) { while(!incoming.isFile) delay(100) }
        return SessionDescription(type,Base64.decode(incoming.readText(),Base64.NO_WRAP).decodeToString())
    }
    suspend fun setRemote(description:SessionDescription) {
        val result=CompletableDeferred<Unit>()
        connection.setRemoteDescription(object:MediaSdpObserver() {
            override fun onSetSuccess() { result.complete(Unit) }
            override fun onSetFailure(error:String) { result.completeExceptionally(AssertionError(error)) }
        },description)
        withTimeout(10_000) { result.await() }
    }
    try {
        connection.addTrack(track,listOf("synthetic"))
        if(!caller) setRemote(receiveSdp(SessionDescription.Type.OFFER))
        val description=CompletableDeferred<SessionDescription>()
        val create=object:MediaSdpObserver() {
            override fun onCreateSuccess(value:SessionDescription) { description.complete(value) }
            override fun onCreateFailure(error:String) { description.completeExceptionally(AssertionError(error)) }
        }
        if(caller) connection.createOffer(create,MediaConstraints()) else connection.createAnswer(create,MediaConstraints())
        val local=withTimeout(10_000) { description.await() }
        val localSet=CompletableDeferred<Unit>()
        connection.setLocalDescription(object:MediaSdpObserver() {
            override fun onSetSuccess() { localSet.complete(Unit) }
            override fun onSetFailure(error:String) { localSet.completeExceptionally(AssertionError(error)) }
        },local)
        withTimeout(10_000) { localSet.await() }
        val media=checkNotNull(parseYggLocalMedia(withTimeout(20_000) { host.await() },addresses))
        val port=withContext(Dispatchers.IO) { openYggCallRelay(call,peer,media) }
        check(port>0) { "Could not open Yggdrasil media relay" }
        stage("media-relay-opened")
        val sdp=local.description.lineSequence().filterNot {
            it.startsWith("a=candidate:") || it=="a=end-of-candidates"
        }.joinToString("\r\n")
        val pending=File(app.cacheDir,"ygg-media-$role.part")
        pending.writeText(Base64.encodeToString(sdp.encodeToByteArray(),Base64.NO_WRAP))
        check(pending.renameTo(outgoing))
        if(caller) setRemote(receiveSdp(SessionDescription.Type.ANSWER))
        check(connection.addIceCandidate(media.relayCandidate(port))) { "WebRTC refused the reserve candidate" }
        withTimeout(45_000) { connected.await() }
        stage("media-ice-connected")
        source.capturerObserver.onCapturerStarted(true)
        val sender=launch {
            while(isActive) {
                val frame=VideoFrame(JavaI420Buffer.allocate(64,64),0,System.nanoTime())
                try { source.capturerObserver.onFrameCaptured(frame) } finally { frame.release() }
                delay(65)
            }
        }
        try {
            withTimeout(15_000) { frameReceived.await() }
            stage("media-video-frame-received")
            delay(3_000)
        } finally { sender.cancelAndJoin(); source.capturerObserver.onCapturerStopped() }
    } finally {
        closeYggCallRelay(call)
        connection.close()
        connection.dispose()
        track.dispose()
        source.dispose()
        factory.dispose()
        outgoing.delete()
        incoming.delete()
    }
}
