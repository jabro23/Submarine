package app.submarine.net

import java.net.URI
import java.security.SecureRandom
import kotlinx.serialization.Serializable

@Serializable
data class YggPeerSettings(
    val custom:String?=null,
    val customFirst:Boolean=false,
    val lastPublic:String?=null
)

internal fun normalizeYggPeer(value:String):String? {
    val text=value.trim()
    if(text.length !in 1..384 || text.any { it.isWhitespace() || it.isISOControl() }) return null
    val uri=runCatching { URI(text) }.getOrNull() ?: return null
    if(uri.scheme !in setOf("tls","quic","tcp") || uri.host.isNullOrEmpty() || uri.port !in 1..65535 ||
        !uri.rawPath.isNullOrEmpty() || uri.rawUserInfo!=null || uri.rawFragment!=null) return null
    if(uri.rawQuery?.matches(Regex("key=[0-9a-f]{64}"))==false) return null
    return uri.toASCIIString()
}

internal fun YggPeerSettings.ordered():List<String> {
    val defaults=EmbeddedYggdrasil.bootstrap.lines().sortedBy { it!=lastPublic }
    val own=listOfNotNull(custom?.let(::normalizeYggPeer))
    return (if(customFirst) own+defaults else defaults+own).distinct()
}

internal fun yggPeerHandshakeMillis(peer:String):Long? {
    val normalized=normalizeYggPeer(peer) ?: return null
    if(!EmbeddedYggdrasil.available) return null
    val seed=ByteArray(32).also { SecureRandom().nextBytes(it) }
    return try { EmbeddedYggdrasil.probePeer(seed,normalized).takeIf { it>=0 } }
    catch(_:LinkageError) { null }
    finally { seed.fill(0) }
}
