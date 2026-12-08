package app.submarine.core

import kotlinx.serialization.Serializable
import java.net.URI

@Serializable data class TurnServer(val urls: List<String>,val username: String,val credential: String)
@Serializable data class TurnConfiguration(val servers: List<TurnServer>,val obtainedAt: Long,val validUntil: Long)

internal fun TurnServer.connectionUrls():List<String> = urls.flatMap { url ->
    if(url.startsWith("turn:") && '?' !in url) listOf("$url?transport=tcp",url) else listOf(url)
}.distinct()

fun validVkCallLink(value: String): Boolean = runCatching {
    val uri=URI(value)
    uri.scheme=="https" && uri.host in setOf("vk.ru","vk.com") && uri.userInfo==null && uri.port==-1 &&
        uri.query==null && uri.fragment==null && uri.path.matches(Regex("/call/join/[A-Za-z0-9_-]{8,256}"))
}.getOrDefault(false)

@Serializable data class SharedVkInvite(val revision:Long=0,val link:String="")
internal fun SharedVkInvite.wireData()="vk-invite/$revision/$link"
internal fun Packet.callWithInvitation():CallSignal? = call?.let {
    if(event==null && it.kind==CallSignalKind.OFFER) it.copy(sharedInvite=parseSharedVkInvite(data)) else it
}

internal fun parseSharedVkInvite(data:String?):SharedVkInvite? {
    if(data==null || data.length>400 || !data.startsWith("vk-invite/")) return null
    val parts=data.split('/',limit=3)
    val revision=parts.getOrNull(1)?.toLongOrNull() ?: return null
    val link=parts.getOrNull(2) ?: return null
    if(revision<=0 || (link.isNotEmpty() && !validVkCallLink(link))) return null
    return SharedVkInvite(revision,link)
}

fun validTurnUrl(value: String): Boolean = runCatching {
    val match=Regex("turns?:([A-Za-z0-9.-]+):([0-9]{1,5})(?:\\?transport=(udp|tcp))?").matchEntire(value) ?: return false
    val host=match.groupValues[1]; val port=match.groupValues[2].toInt()
    val ip=host.split('.').map { it.toIntOrNull() }
    val publicIp=ip.size==4 && ip.all { it!=null && it in 0..255 } && ip[0] !in listOf(0,10,127,169) && ip[0]!!<224 &&
        !(ip[0]==172 && ip[1]!! in 16..31) && !(ip[0]==192 && ip[1]==168) && !(ip[0]==100 && ip[1]!! in 64..127)
    port in 1..65535 && (publicIp || listOf("vk.ru","vk.com","okcdn.ru").any { host.endsWith(".$it") })
}.getOrDefault(false)

fun validTurnConfiguration(value: TurnConfiguration,now: Long=System.currentTimeMillis()): Boolean =
    value.obtainedAt in (now-600_000)..(now+15_000) && value.validUntil in (now+1)..(value.obtainedAt+600_000) &&
        value.servers.size in 1..4 && value.servers.all { server ->
            server.username.length in 1..2048 && server.credential.length in 1..2048 &&
                server.urls.size in 1..8 && server.urls.all(::validTurnUrl)
        }
