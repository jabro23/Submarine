package app.submarine.net

// A caller cannot know the receiver's relay policy until the answer arrives.
// Keep host and server-reflexive candidates in normal networks for mixed calls.
internal fun relayOnly(restricted:Boolean,incoming:Boolean,hasTurn:Boolean)=restricted || incoming && hasTurn

internal enum class IncomingIce { DIRECT, LOCAL_VK, RESTRICTED }
internal fun incomingIce(restricted:Boolean,enabled:Boolean,prepared:Boolean,preferVk:Boolean) = when {
    restricted -> IncomingIce.RESTRICTED
    enabled && prepared && preferVk -> IncomingIce.LOCAL_VK
    else -> IncomingIce.DIRECT
}

internal val publicStun=listOf("stun:stun.cloudflare.com:3478","stun:stun.getbaton.io:3478","stun:global.stun.twilio.com:3478","stun:stun.l.google.com:19302")

// Legacy clients decode JSON strictly but ignore unknown SDP attributes.
internal fun withStunHints(sdp:String):String =
    sdp.replaceFirst("\nm=", "\na=x-submarine-stun:"+publicStun.joinToString(",")+"\r\nm=")

internal fun readStunHints(sdp:String):List<String> = sdp.lineSequence()
    .firstOrNull { it.startsWith("a=x-submarine-stun:") && it.length<=512 }
    ?.substringAfter(':')?.split(',')?.filter { it in publicStun }?.distinct().orEmpty()

internal fun normalizeStun(value:String):String? {
    val endpoint=value.trim().lowercase().removePrefix("stun:")
    val host=endpoint.substringBefore(':')
    val port=endpoint.substringAfter(':',"3478").toIntOrNull() ?: return null
    if(port !in 1..65535 || host.length !in 1..253 ||
        host.split('.').any { !it.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) }) return null
    return "stun:$host:$port"
}

internal fun prioritizedStun(last:String?,offered:List<String>,custom:String?,customFirst:Boolean,latency:Map<String,Long> = emptyMap()):List<String> {
    val known=publicStun.sortedWith(compareBy<String> { latency[it] ?: Long.MAX_VALUE }
        .thenBy { it!=last }.thenBy { it !in offered })
    val own=listOfNotNull(custom)
    return (if(customFirst) own+known else known+own).distinct()
}
