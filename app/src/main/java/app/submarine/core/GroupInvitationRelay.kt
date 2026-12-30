package app.submarine.core

import kotlinx.serialization.Serializable

@Serializable internal data class GroupInvitationGrant(
    val group:String,val title:String,val request:String,val broker:String,val guest:String,
    val revision:Long,val expiresAt:Long,val admin:Invitation,val revoked:Boolean=false,val signature:String=""
) {
    fun signedBytes()=("submarine/group-invitation/v1\n"+codec.encodeToString(serializer(),copy(signature=""))).encodeToByteArray()
}

@Serializable internal data class GroupInvitationAnswer(
    val group:String,val request:String,val broker:String,val admin:String,val revision:Long,
    val guest:Invitation,val accepted:Boolean,val signature:String=""
) {
    fun signedBytes()=("submarine/group-invitation-answer/v1\n"+codec.encodeToString(serializer(),copy(signature=""))).encodeToByteArray()
}

internal const val GROUP_RELAY_GRANT_MS=7*24*60*60*1000L

internal fun String.isAccountFingerprint()=length==64 && all { it in '0'..'9' || it in 'a'..'f' }

internal val groupAdminScopedOps=setOf("roster","memberEvent","line","avatar","wallpaper","pinState","status","mark","delete",
    "editLine","removeLine","albumCancel","meshRouteRelay","meshRouteRepair","meshMembership","meshRoster","meshActive","meshRouteAck","inviteDecision","inviteGrant","contactAsk","contactAccept","contactDecline")
internal val groupMemberScopedOps=setOf("say","leave","react","editLine","removeLine","albumCancel","pin","meshRoute","meshReady","meshRouteAck",
    "inviteSuggest","inviteWithdraw","inviteGrantAnswer","contactAsk","contactAccept","contactDecline")

