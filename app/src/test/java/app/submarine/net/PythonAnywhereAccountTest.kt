package app.submarine.net

import app.submarine.core.InvitationHosting
import app.submarine.core.VaultState
import app.submarine.core.migrateInvitationHosting
import org.junit.Assert.*
import org.junit.Test

class PythonAnywhereAccountTest {
    private val account=PythonAnywhereAccount("submarine",true)
    private val form="<form method='post' action='${account.extendPath}'><input name='csrfmiddlewaretoken' value='0123456789abcdefghijk'></form>"

    @Test fun acceptsOnlyUniquePostFormForTheConfiguredAccount() {
        assertEquals(account.extendPath,account.renewalForm(form).first.path)
        assertTrue(runCatching { account.renewalForm(form+form) }.isFailure)
        assertTrue(runCatching { account.renewalForm(form.replace("method='post'","method='get'")) }.isFailure)
        assertTrue(runCatching { account.renewalForm(form.replace(account.extendPath,"https://evil.example/extend")) }.isFailure)
        assertTrue(runCatching { account.renewalForm(form.replace("/user/submarine/","/user/other/")) }.isFailure)
    }

    @Test fun renewalIsBoundedByExpiryAndLastAttempt() {
        val now=1_000_000_000L
        val value=InvitationHosting(account.portal,token="token",webCookie="session",webVerified=true,
            renewalIntervalDays=20,nextRenewalDay=120)
        assertFalse(value.renewalDue(100,110,now))
        assertTrue(value.renewalDue(109,110,now))
        assertFalse(value.copy(lastRenewalAttempt=now-1000).renewalDue(109,110,now))
        assertFalse(value.copy(webVerified=false).renewalDue(109,110,now))
        assertTrue(value.canAutoRenew)
        assertFalse(value.copy(token="").canAutoRenew)
        assertFalse(value.copy(apiRejected=true).canAutoRenew)
        assertFalse(value.copy(webVerified=false).canAutoRenew)
        assertFalse(value.copy(webCookie="").canAutoRenew)
    }

    @Test fun migratedAccountStaysSignedOutAndSeparateServersRemain() {
        val origin="https://submarine.eu.pythonanywhere.com"
        val other="https://another.pythonanywhere.com"
        val legacy=VaultState(publicContactOrigin=origin,publicGroupReceiverOrigins=mapOf("group" to origin,"other" to other),
            publicGroupReceiverProvisionKeys=mapOf(origin to "secret",other to "other"))
        val migrated=legacy.migrateInvitationHosting()
        assertEquals(origin,migrated.invitationHosting?.origin)
        assertTrue(migrated.invitationHosting?.contactsEnabled==true)
        assertTrue(migrated.invitationHosting?.groupsEnabled==true)
        assertEquals(other,migrated.publicGroupReceiverOrigins["other"])
        val loggedOut=migrated.copy(invitationHosting=InvitationHosting(),publicContactOrigin=null)
        assertEquals("",loggedOut.migrateInvitationHosting().invitationHosting?.origin)
    }

    @Test fun savedGroupOnlyHostingRecoversItsAccountAndExpiry() {
        val origin="https://submarine.eu.pythonanywhere.com"
        val state=VaultState(invitationHosting=InvitationHosting(),publicGroupReceiverOrigins=mapOf("group" to origin),
            publicGroupReceiverProvisionKeys=mapOf(origin to "secret"),publicGroupReceiverRenewalDays=mapOf(origin to 21500L))
        val restored=state.migrateInvitationHosting()
        assertEquals(origin,restored.invitationHosting?.origin)
        assertTrue(restored.invitationHosting?.groupsEnabled==true)
        assertFalse(restored.invitationHosting?.contactsEnabled==true)
        assertEquals(21500L,restored.publicGroupReceiverRenewalDays[origin])
        assertEquals("",state.copy(publicGroupHostingSignedOut=setOf(origin)).migrateInvitationHosting().invitationHosting?.origin)
    }

    @Test fun iosAndAndroidLoaderLineEndingsAreCompatible() {
        assertTrue(compatibleHostingLoader("import sys\r\napplication = 1\r\n".encodeToByteArray(),"import sys\napplication = 1\n".encodeToByteArray()))
        assertFalse(compatibleHostingLoader("application = 2".encodeToByteArray(),"application = 1".encodeToByteArray()))
    }
}
