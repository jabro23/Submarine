package app.submarine.core

import app.submarine.BuildConfig
import kotlinx.serialization.Serializable
import java.net.URI
import java.util.Base64

internal enum class GroupLinkDuration(val id:String) {
    DAY("day"), WEEK("week"), MONTH("month"), UNLIMITED("unlimited")
}

@Serializable data class PublicGroupDescriptor(
    val group:String,val link:String,val title:String,val origin:String,val admin:Invitation
)

@Serializable internal data class SignedGroupDescriptor(val data:String,val signature:String)

@Serializable data class PublicGroupLink(
    val group:String,val url:String,val descriptor:String,val duration:String,
    val expires:Long?=null,val creating:Boolean=false,val revoked:Boolean=false,val reviewUntil:Long?=null
) {
    fun active(now:Long)=!creating && !revoked && (expires==null || expires>now)
}

@Serializable internal data class PublicGroupRequest(
    val group:String,val link:String,val request:String,val guest:Invitation
)

@Serializable internal data class PublicGroupEnvelope(val key:String,val data:String)

@Serializable data class OutgoingGroupJoin(
    val descriptor:PublicGroupDescriptor,val url:String,val request:String,val envelope:String,
    val created:Long,val submitted:Boolean=false,val declined:Boolean=false
)

internal data class GroupJoinAddress(val origin:String,val id:String) {
    val url get()="$origin/j/$id"
}

internal const val GROUP_JOIN_SCHEME="submarine://group-join/"
internal fun groupJoinAppLink(url:String)=GROUP_JOIN_SCHEME+groupJoinBase64(url.encodeToByteArray())
private val groupLinkId=Regex("[0-9a-f]{32}")
internal fun groupJoinId(value:String)=groupLinkId.matches(value)
internal fun compactGroupId(value:String)=value.replace("-","")

internal fun groupJoinBase64(value:ByteArray):String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(value)

internal fun groupJoinUnbase64(value:String,maxLength:Int):ByteArray {
    require(value.length in 1..maxLength && value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it=='-' || it=='_' })
    return Base64.getUrlDecoder().decode(value).also { require(groupJoinBase64(it)==value) }
}

internal fun groupJoinOrigin(value:String,local:Boolean=BuildConfig.DEBUG):String {
    val uri=URI(value.trim().trimEnd('/'))
    val host=uri.host
    require(host!=null && uri.userInfo==null && uri.path.orEmpty().isEmpty() && uri.query==null && uri.fragment==null &&
        uri.port in -1..65535 && uri.port!=0 &&
        (uri.scheme=="https" || (local && uri.scheme=="http" && host in setOf("127.0.0.1","localhost")))) {
        "Укажите адрес HTTPS-приёмника"
    }
    return "${uri.scheme}://${uri.rawAuthority.lowercase()}"
}

internal fun groupJoinAddress(value:String,local:Boolean=BuildConfig.DEBUG):GroupJoinAddress? = runCatching {
    val text=value.trim()
    val url=if(text.startsWith(GROUP_JOIN_SCHEME))
        groupJoinUnbase64(text.removePrefix(GROUP_JOIN_SCHEME),600).decodeToString() else text
    require(url.length<=450)
    val uri=URI(url)
    val path=uri.rawPath.orEmpty()
    require(uri.query==null && uri.fragment==null && path.startsWith("/j/"))
    val id=path.removePrefix("/j/")
    require(groupJoinId(id))
    GroupJoinAddress(groupJoinOrigin(url.removeSuffix(path),local),id)
}.getOrNull()
