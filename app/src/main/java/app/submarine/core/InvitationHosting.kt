package app.submarine.core

import kotlinx.serialization.Serializable
import java.time.LocalDate

/** Stored in the encrypted profile metadata; never included in an invitation. */
@Serializable
data class InvitationHosting(
    val origin:String="",val contactsEnabled:Boolean=false,val groupsEnabled:Boolean=false,
    val token:String="",val webCookie:String="",val webVerified:Boolean=false,
    val lastExpiryCheck:Long=0,val renewalIntervalDays:Int?=null,
    val nextRenewalDay:Long?=null,val lastRenewalAttempt:Long=0,val lastExpiryAttempt:Long=0
) {
    override fun toString()="InvitationHosting(origin=$origin, contactsEnabled=$contactsEnabled, groupsEnabled=$groupsEnabled, webVerified=$webVerified)"
    fun renewalDue(today:Long,expiry:Long?,now:Long):Boolean =
        renewalIntervalDays!=null && webVerified && token.isNotBlank() && webCookie.isNotBlank() &&
            expiry!=null && today>=minOf(nextRenewalDay ?: today,expiry-1) &&
            (lastRenewalAttempt==0L || now-lastRenewalAttempt>=86_400_000L)
}

internal fun VaultState.migrateInvitationHosting():VaultState {
    if(invitationHosting!=null) return this
    val available=(listOfNotNull(publicContactOrigin)+publicGroupReceiverOrigins.values)
        .distinct().filter { it !in publicGroupHostingSignedOut && !publicGroupReceiverProvisionKeys[it].isNullOrBlank() }
    val origin=available.firstOrNull() ?: return copy(invitationHosting=InvitationHosting(),publicContactOrigin=null)
    return copy(invitationHosting=InvitationHosting(origin,
        contactsEnabled=publicContactOrigin==origin,groupsEnabled=origin in publicGroupReceiverOrigins.values),
        publicContactOrigin=origin.takeIf { publicContactOrigin==origin })
}
