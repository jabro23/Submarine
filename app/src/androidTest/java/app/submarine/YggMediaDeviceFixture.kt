package app.submarine

import android.content.Context
import app.submarine.core.CallSignal
import app.submarine.core.CallSignalKind
import app.submarine.net.closeYggCallRelay
import app.submarine.net.openYggCallRelay
import app.submarine.net.parseYggLocalMedia
import app.submarine.net.yggCallMediaActive
import kotlinx.coroutines.*
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.coroutines.resume

private open class MediaSdpObserver : SdpObserver {
    override fun onCreateSuccess(description:SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(error:String) {}
    override fun onSetFailure(error:String) {}
}

internal suspend fun verifyYggVideoPath(
    app:Context,role:String,call:String,peer:String,addresses:Set<String>,stage:(String)->Unit,
    verifyHandoff:Boolean=false,
    sendSignal:suspend (CallSignal)->Boolean,receiveSignal:suspend (CallSignalKind)->CallSignal
)=coroutineScope {
    PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
    val micCapturing=CompletableDeferred<Unit>()
    val audio=JavaAudioDeviceModule.builder(app).setSamplesReadyCallback { samples ->
        if(samples.data.any { it!=0.toByte() }) micCapturing.complete(Unit)
    }.createAudioDeviceModule()
    val factory=PeerConnectionFactory.builder().setAudioDeviceModule(audio).setVideoEncoderFactory(SoftwareVideoEncoderFactory())
        .setVideoDecoderFactory(SoftwareVideoDecoderFactory()).createPeerConnectionFactory()
    audio.release()
    val micSource=factory.createAudioSource(MediaConstraints())
    val micTrack=factory.createAudioTrack("device-microphone",micSource)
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
        val kind=if(type==SessionDescription.Type.OFFER) CallSignalKind.OFFER else CallSignalKind.ANSWER
        val signal=withTimeout(60_000) { receiveSignal(kind) }
        check(signal.callId==call)
        return SessionDescription(type,signal.body)
    }
    suspend fun setRemote(description:SessionDescription) {
        val result=CompletableDeferred<Unit>()
        connection.setRemoteDescription(object:MediaSdpObserver() {
            override fun onSetSuccess() { result.complete(Unit) }
            override fun onSetFailure(error:String) { result.completeExceptionally(AssertionError(error)) }
        },description)
        withTimeout(10_000) { result.await() }
    }
    suspend fun stats():Map<String,RTCStats> = suspendCancellableCoroutine { result ->
        connection.getStats { report -> result.resume(report.statsMap) }
    }
    fun Map<String,RTCStats>.selectedRemote():Map<String,Any> {
        val pairId=values.firstOrNull { it.type=="transport" }?.members?.get("selectedCandidatePairId") as? String
        val remoteId=pairId?.let(::get)?.members?.get("remoteCandidateId") as? String
        return remoteId?.let(::get)?.members.orEmpty()
    }
    fun Map<String,RTCStats>.selectedRemotePort()=(selectedRemote()["port"] as? Number)?.toInt()
    fun Map<String,RTCStats>.received(kind:String,metric:String):Long = values.asSequence()
        .filter { it.type=="inbound-rtp" && (it.members["kind"] ?: it.members["mediaType"])==kind }
        .sumOf { (it.members[metric] as? Number)?.toLong() ?: 0L }
    suspend fun confirmed(signal:CallSignal) {
        withTimeout(45_000) { while(!withContext(Dispatchers.IO) { sendSignal(signal) }) delay(1_000) }
    }
    var directSocket:DatagramSocket?=null
    try {
        connection.addTrack(track,listOf("synthetic"))
        connection.addTrack(micTrack,listOf("audio"))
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
        val signal=CallSignal(callId=call,kind=if(caller) CallSignalKind.OFFER else CallSignalKind.ANSWER,body=sdp)
        confirmed(signal)
        stage("media-signaling-confirmed")
        if(caller) setRemote(receiveSdp(SessionDescription.Type.ANSWER))
        val relay=media.relayCandidate(port)
        val directJob=if(verifyHandoff) {
            // A plain LAN path we can cut without shutting down the Yggdrasil connection.
            val proxy=DatagramSocket(InetSocketAddress(media.host,0)).apply { soTimeout=500 }
            directSocket=proxy
            val direct=IceCandidate(media.mid,media.line,
                "candidate:fixture-direct 1 udp 2122260223 "+media.host+" "+proxy.localPort+" typ host")
            confirmed(CallSignal(callId=call,kind=CallSignalKind.ICE,body=direct.sdp,mid=direct.sdpMid.orEmpty(),line=direct.sdpMLineIndex))
            val peerCandidate=withTimeout(35_000) { receiveSignal(CallSignalKind.ICE) }
            val peerEndpoint=peerCandidate.body.split(" ")
            val remote=InetSocketAddress(peerEndpoint[4],peerEndpoint[5].toInt())
            val localRtc=InetSocketAddress(media.host,media.port)
            check(connection.addIceCandidate(direct))
            launch(Dispatchers.IO) {
                val buffer=ByteArray(8192)
                while(isActive) {
                    val packet=DatagramPacket(buffer,buffer.size)
                    try { proxy.receive(packet) } catch(_:SocketTimeoutException) { continue }
                    catch(error:java.net.SocketException) { if(proxy.isClosed) break else throw error }
                    val destination=when(packet.socketAddress) {
                        localRtc -> remote
                        remote -> localRtc
                        else -> continue
                    }
                    proxy.send(DatagramPacket(buffer,packet.length,destination))
                }
            }
        } else null
        if(directJob==null) check(connection.addIceCandidate(relay)) { "WebRTC refused the reserve candidate" }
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
            withTimeout(15_000) {
                micCapturing.await()
                while(stats().received("audio","packetsReceived")<10) delay(250)
            }
            stage("media-microphone-rtp-received")
            if(directJob==null) {
                check(yggCallMediaActive(call)) { "The relay did not report active audio or video" }
                stage("media-yggdrasil-active-confirmed")
            }
            if(directJob!=null) {
                withTimeout(10_000) {
                    while(stats().selectedRemotePort()!=directSocket?.localPort) delay(200)
                }
                stage("media-direct-route-confirmed")
                check(!yggCallMediaActive(call)) { "Direct ICE must not be reported as Yggdrasil" }
                check(connection.addIceCandidate(relay))
                delay(1_500)
                directJob.cancelAndJoin()
                directSocket?.close()
                stage("media-direct-route-disconnected")
                withTimeout(40_000) { while(stats().selectedRemotePort()!=port) delay(300) }
                val before=stats()
                withTimeout(12_000) {
                    while(true) {
                        val after=stats()
                        if(after.selectedRemotePort()==port &&
                            after.received("audio","packetsReceived")>before.received("audio","packetsReceived")+10 &&
                            after.received("video","framesDecoded")>before.received("video","framesDecoded")+5) break
                        delay(250)
                    }
                }
                check(yggCallMediaActive(call)) { "The relay did not report active audio or video after switching" }
                stage("media-yggdrasil-active-confirmed")
                stage("media-handoff-audio-and-video-confirmed")
                val selected=stats().selectedRemote()
                val candidateAddress=(selected["address"] ?: selected["ip"]) as? String
                stage("media-candidate-type="+selected["candidateType"])
                stage("media-relay-address-matches="+(candidateAddress==media.host))
                stage("media-relay-address-present="+!candidateAddress.isNullOrBlank())
                stage("media-relay-port-matches="+((selected["port"] as? Number)?.toInt()==port))
                confirmed(CallSignal(callId=call,kind=CallSignalKind.ICE,body="fixture-handoff-complete"))
                check(withTimeout(30_000) { receiveSignal(CallSignalKind.ICE) }.body=="fixture-handoff-complete")
            }
            delay(3_000)
        } finally { sender.cancelAndJoin(); source.capturerObserver.onCapturerStopped() }
    } finally {
        directSocket?.close()
        closeYggCallRelay(call)
        connection.close()
        connection.dispose()
        micTrack.dispose()
        micSource.dispose()
        track.dispose()
        source.dispose()
        factory.dispose()
    }
}
