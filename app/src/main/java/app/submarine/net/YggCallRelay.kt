package app.submarine.net

import app.submarine.core.validId
import org.webrtc.IceCandidate

private const val MEDIA_HINT="a=x-submarine-ygg-media:"

internal fun withYggCallHint(sdp:String,key:String?):String =
    if(key!=null && isYggNode(key)) sdp.replaceFirst("\nm=", "\n$MEDIA_HINT$key\r\nm=") else sdp

internal fun readYggCallHint(sdp:String):String? =
    sdp.lineSequence().firstOrNull { it.startsWith(MEDIA_HINT) && it.length==MEDIA_HINT.length+68 }
        ?.removePrefix(MEDIA_HINT)?.takeIf(::isYggNode)

internal data class YggLocalMedia(val host:String,val port:Int,val mid:String?,val line:Int) {
    fun relayCandidate(relayPort:Int)=IceCandidate(mid,line,
        "candidate:yggdrasil 1 udp 255 $host $relayPort typ relay raddr $host rport $port")
}

internal fun parseYggLocalMedia(candidate:IceCandidate,localAddresses:Set<String>):YggLocalMedia? {
    val parts=candidate.sdp.trim().split(Regex("\\s+"))
    if(parts.size<8 || parts[1]!="1" || !parts[2].equals("udp",true) || parts[6]!="typ" || parts[7]!="host") return null
    val host=parts[4].takeIf { it in localAddresses } ?: return null
    val port=parts[5].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    return YggLocalMedia(host,port,candidate.sdpMid,candidate.sdpMLineIndex)
}

internal fun openYggCallRelay(call:String,peer:String,media:YggLocalMedia):Int {
    if(!EmbeddedYggdrasil.available || !validId(call) || !isYggNode(peer)) return 0
    return try { EmbeddedYggdrasil.openMedia(call.replace("-","").hexBytes(),
        peer.removePrefix("key:").hexBytes(),media.host,media.port) }
    catch(_:LinkageError) { 0 }
}

internal fun yggCallMediaActive(call:String):Boolean {
    if(!EmbeddedYggdrasil.available || !validId(call)) return false
    return try { EmbeddedYggdrasil.mediaActive(call.replace("-","").hexBytes()) }
    catch(_:LinkageError) { false }
}

internal fun closeYggCallRelay(call:String) {
    if(EmbeddedYggdrasil.available && validId(call)) {
        try { EmbeddedYggdrasil.closeMedia(call.replace("-","").hexBytes()) }
        catch(_:LinkageError) { /* A build without the media bridge has nothing to close. */ }
    }
}

private fun String.hexBytes()=chunked(2).map { it.toInt(16).toByte() }.toByteArray()
