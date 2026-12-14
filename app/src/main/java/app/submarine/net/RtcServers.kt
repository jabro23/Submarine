package app.submarine.net

import android.content.Context
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.security.SecureRandom
import kotlinx.coroutines.*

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

internal class RtcServers(context:Context) {
    private val connectivity=context.getSystemService(android.net.ConnectivityManager::class.java)
    private val prefs=context.getSharedPreferences("rtc-servers",Context.MODE_PRIVATE)
    var custom:String?
        get()=prefs.getString("custom",null)?.let(::normalizeStun)
        set(value){ prefs.edit().putString("custom",value).apply() }
    var customFirst:Boolean
        get()=custom!=null && prefs.getBoolean("first",false)
        set(value){ prefs.edit().putBoolean("first",value).apply() }
    var preferVk:Boolean
        get()=prefs.getBoolean("incomingVk",false)
        set(value){ prefs.edit().putBoolean("incomingVk",value).apply() }
    val lastPublic get()=prefs.getString("lastPublic",null)
    private companion object {
        var active:Job?=null
        var network:android.net.Network?=null
        var measuredAt=0L
        var measured=emptyMap<String,Long>()
        const val FRESH_MS=15*60*1000L
    }

    private fun fresh()=network==connectivity?.activeNetwork &&
        android.os.SystemClock.elapsedRealtime()-measuredAt in 0 until FRESH_MS

    // Called on the main dispatcher. Never wait for a UDP timeout before starting ICE.
    fun warmUp(scope:CoroutineScope) {
        val current=connectivity?.activeNetwork ?: return
        if(active?.isActive==true || fresh() && measuredAt>0) return
        active=scope.launch {
            val samples=mutableMapOf<String,Long>()
            coroutineScope { publicStun.forEach { url -> launch {
                val rtt=withContext(Dispatchers.IO) { stunLatency(url) }
                if(rtt!=null && current==connectivity.activeNetwork) {
                    samples[url]=rtt
                    record(samples)
                }
            } } }
            if(samples.isEmpty() && current==connectivity.activeNetwork) record(emptyMap())
        }
    }

    fun record(results:Map<String,Long?>) {
        network=connectivity?.activeNetwork
        measuredAt=android.os.SystemClock.elapsedRealtime()
        measured=publicStun.mapNotNull { url -> results[url]?.let { url to it } }.toMap()
        measured.minByOrNull { it.value }?.key?.let { worked(it) }
    }

    private fun worked(url:String?) {
        val server=url?.let(::normalizeStun) ?: return
        if(server in publicStun && server!=lastPublic) prefs.edit().putString("lastPublic",server).apply()
    }
    fun candidate(candidate:org.webrtc.IceCandidate) {
        if(" typ srflx " in candidate.sdp && (!fresh() || measured.isEmpty())) worked(candidate.serverUrl)
    }
    fun ordered(offered:List<String> = emptyList())=prioritizedStun(lastPublic,offered,custom,customFirst,if(fresh()) measured else emptyMap())
}

internal fun validBindingReply(bytes:ByteArray,length:Int,transaction:ByteArray):Boolean {
    if(length !in 20..bytes.size || transaction.size!=12) return false
    val b=ByteBuffer.wrap(bytes)
    return b.short.toInt()==0x101 && (b.short.toInt() and 65535)==length-20 &&
        length%4==0 && b.int==0x2112A442 && transaction.all { it==b.get() }
}

internal fun stunLatency(url:String):Long?=runCatching {
    val endpoint=requireNotNull(normalizeStun(url)).removePrefix("stun:")
    val address=InetSocketAddress(endpoint.substringBefore(':'),endpoint.substringAfter(':').toInt())
    val id=ByteArray(12).also { SecureRandom().nextBytes(it) }
    val request=ByteBuffer.allocate(20).putInt(0x00010000).putInt(0x2112A442).put(id).array()
    DatagramSocket().use { socket ->
        socket.soTimeout=2400
        socket.connect(address)
        val reply=DatagramPacket(ByteArray(2048),2048)
        val start=System.nanoTime()
        socket.send(DatagramPacket(request,request.size,address))
        socket.receive(reply)
        require(validBindingReply(reply.data,reply.length,id))
        ((System.nanoTime()-start)/1000000).coerceAtLeast(1L)
    }
}.getOrNull()
