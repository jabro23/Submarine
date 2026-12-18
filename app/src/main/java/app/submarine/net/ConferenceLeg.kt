package app.submarine.net

import app.submarine.core.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.webrtc.*
import java.nio.ByteBuffer

internal class CallControl(private val scope: CoroutineScope, pc: PeerConnection, opened: ()->Unit, var received: (JSONObject)->Unit, closed: ()->Unit = {}) {
    private var live = true
    private val channel = pc.createDataChannel("submarine-control", DataChannel.Init().apply { negotiated=true; id=4 })
    init {
        channel.registerObserver(object: DataChannel.Observer {
            override fun onBufferedAmountChange(amount:Long) {}
            override fun onStateChange() {
                when (channel.state()) {
                    DataChannel.State.OPEN -> scope.launch { if(live) opened() }
                    DataChannel.State.CLOSED -> scope.launch { if(live) closed() }
                    else -> Unit
                }
            }
            override fun onMessage(buffer:DataChannel.Buffer) {
                if(buffer.binary || buffer.data.remaining() !in 1..100000) return
                val bytes=ByteArray(buffer.data.remaining()); buffer.data.get(bytes)
                scope.launch { if(live) runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()?.let(received) }
            }
        })
    }
    val isOpen get() = live && channel.state() == DataChannel.State.OPEN
    val bufferedAmount:Long get()=if(isOpen) channel.bufferedAmount() else 0L
    fun send(data:JSONObject):Boolean = isOpen &&
        channel.send(DataChannel.Buffer(ByteBuffer.wrap(data.toString().toByteArray()), false))
    fun close() { live=false; channel.unregisterObserver(); channel.dispose() }
}

/** One additional audio path in a three-person full mesh. */
internal class ConferenceLeg(
    val peer:String, val id:String, private val scope:CoroutineScope,
    factory:PeerConnectionFactory, config:PeerConnection.RTCConfiguration, microphone:AudioTrack,
    private var emit:(CallSignal)->Unit, failed:()->Unit,
    opened:()->Unit, received:(JSONObject)->Unit, private val video:CallVideo?=null
) {
    private var live=true
    private var remoteSet=false
    private val early=mutableListOf<IceCandidate>()
    private var announced=false
    private val localIce=mutableListOf<IceCandidate>()
    var onFailure: ()->Unit = failed
    val pc=checkNotNull(factory.createPeerConnection(config,object:PeerConnection.Observer {
        override fun onIceCandidate(c:IceCandidate) = post {
            if(announced) sendIce(c) else if(localIce.size<128) localIce.add(c)
        }
        override fun onIceConnectionChange(s:PeerConnection.IceConnectionState) { if(s==PeerConnection.IceConnectionState.FAILED) post { onFailure() } }
        override fun onSignalingChange(s:PeerConnection.SignalingState) {}
        override fun onIceConnectionReceivingChange(flag:Boolean) {}
        override fun onIceGatheringChange(s:PeerConnection.IceGatheringState) {}
        override fun onIceCandidatesRemoved(c:Array<out IceCandidate>) {}
        override fun onAddStream(s:MediaStream) {}
        override fun onAddTrack(receiver:RtpReceiver,mediaStreams:Array<out MediaStream>) {
            video?.let { (receiver.track() as? VideoTrack)?.addSink(it.remote) }
        }
        override fun onRemoveStream(s:MediaStream) {}
        override fun onDataChannel(c:DataChannel) {}
        override fun onRenegotiationNeeded() {}
    }))
    val control=CallControl(scope,pc,opened,received,{ onFailure() })
    init {
        pc.addTrack(microphone,listOf("submarine"))
        video?.let { pc.addTrack(it.track,listOf("submarine")) }
    }
    val supportsVideo: Boolean get() = video != null &&
        listOf(pc.localDescription, pc.remoteDescription).all { sdp ->
            sdp?.description?.lineSequence()?.any { line ->
                line.startsWith("m=video ") && (line.split(' ').getOrNull(1)?.toIntOrNull() ?: 0) > 0
            } == true
        }
    private fun post(action:()->Unit) { scope.launch { if(live) action() } }
    private fun signal(kind:CallSignalKind,body:String="",mid:String="",line:Int=0) =
        emit(CallSignal(callId=id,kind=kind,body=body,mid=mid,line=line))
    private fun sendIce(c:IceCandidate)=signal(CallSignalKind.ICE,c.sdp,c.sdpMid.orEmpty(),c.sdpMLineIndex)
    private fun observer(created:(SessionDescription)->Unit={},set:()->Unit={}):SdpObserver = object:SdpObserver {
        override fun onCreateSuccess(sdp:SessionDescription)=post {created(sdp)}
        override fun onSetSuccess()=post(set)
        override fun onCreateFailure(error:String)=post { onFailure() }
        override fun onSetFailure(error:String)=post { onFailure() }
    }
    fun describe(offer:Boolean) {
        val ob=observer(created={ sdp -> pc.setLocalDescription(observer(set={
            val body=pc.localDescription?.description ?: sdp.description
            signal(if(offer) CallSignalKind.OFFER else CallSignalKind.ANSWER,body)
            announced=true
            if(live) localIce.filterNot { body.contains(it.sdp.trim()) }.forEach(::sendIce)
            localIce.clear()
        }),sdp) })
        if(offer) pc.createOffer(ob,MediaConstraints()) else pc.createAnswer(ob,MediaConstraints())
    }
    fun receive(s:CallSignal) {
        when(s.kind) {
            CallSignalKind.OFFER,CallSignalKind.ANSWER -> {
                val offer=s.kind==CallSignalKind.OFFER
                pc.setRemoteDescription(observer(set={
                    remoteSet=true; early.forEach { pc.addIceCandidate(it) }; early.clear()
                    if(offer) describe(false)
                }),SessionDescription(if(offer) SessionDescription.Type.OFFER else SessionDescription.Type.ANSWER,s.body))
            }
            CallSignalKind.ICE -> {
                val c=IceCandidate(s.mid,s.line,s.body)
                if(remoteSet) pc.addIceCandidate(c) else if(early.size<128) early.add(c)
            }
            else -> onFailure()
        }
    }
    fun stopRelayedSignaling() { emit = {} }
    fun close() { live=false; control.close(); pc.close(); pc.dispose() }
}

