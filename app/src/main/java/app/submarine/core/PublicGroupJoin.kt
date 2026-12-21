package app.submarine.core

import app.submarine.BuildConfig
import kotlinx.serialization.Serializable
import java.net.URI
import java.util.Base64

internal enum class GroupLinkDuration(val id:String) {
    DAY("day"), WEEK("week"), MONTH("month"), UNLIMITED("unlimited")
}

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable data class PublicGroupDescriptor(
    val group:String,val link:String,val title:String,val origin:String,val admin:Invitation,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val contact:Boolean=false
)

@Serializable internal data class SignedGroupDescriptor(val data:String,val signature:String)

@Serializable data class PublicGroupLink(
    val group:String,val url:String,val descriptor:String,val duration:String,
    val expires:Long?=null,val creating:Boolean=false,val revoked:Boolean=false,val reviewUntil:Long?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val autoApprove:Boolean=false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val autoAccepted:Int=0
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

@Serializable data class GroupJoinReview(val url:String,val request:String,val guest:Invitation)

@Serializable data class InvitationDecision(val review:GroupJoinReview,val approved:Boolean,
    val group:String?=null,val refused:Boolean=false)

internal data class GroupJoinAddress(val origin:String,val id:String,val contact:Boolean=false) {
    val url get()="$origin/${if(contact) "c" else "j"}/$id"
}

internal const val GROUP_JOIN_SCHEME="submarine://group-join/"
internal const val CONTACT_JOIN_SCHEME="submarine://contact-join/"
internal fun groupJoinAppLink(url:String)=GROUP_JOIN_SCHEME+groupJoinBase64(url.encodeToByteArray())
internal fun contactJoinAppLink(url:String)=CONTACT_JOIN_SCHEME+groupJoinBase64(url.encodeToByteArray())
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
        "Укажите HTTPS-адрес сервера приглашений"
    }
    return "${uri.scheme}://${uri.rawAuthority.lowercase()}"
}

internal fun contactJoinAddress(value:String)=groupJoinAddress(value,contact=true)

internal fun groupJoinAddress(value:String,local:Boolean=BuildConfig.DEBUG,contact:Boolean=false):GroupJoinAddress? = runCatching {
    val scheme=if(contact) CONTACT_JOIN_SCHEME else GROUP_JOIN_SCHEME
    val prefix=if(contact) "/c/" else "/j/"
    val text=value.trim()
    val url=if(text.startsWith(scheme))
        groupJoinUnbase64(text.removePrefix(scheme),600).decodeToString() else text
    require(url.length<=450)
    val uri=URI(url)
    val path=uri.rawPath.orEmpty()
    require(uri.query==null && uri.fragment==null && path.startsWith(prefix))
    val id=path.removePrefix(prefix)
    require(groupJoinId(id))
    GroupJoinAddress(groupJoinOrigin(url.removeSuffix(path),local),id,contact)
}.getOrNull()
