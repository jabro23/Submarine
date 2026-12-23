package app.submarine

import app.submarine.core.newId
import app.submarine.core.Peer
import app.submarine.net.DIRECT_READINESS_TTL
import app.submarine.net.DirectReadiness
import app.submarine.net.DIRECT_CLOCK_SKEW
import app.submarine.net.InternetSignal
import app.submarine.net.YggRtcControl
import app.submarine.net.INTERNET_PROBE_FILE
import app.submarine.net.INTERNET_PROOF_FILE
import app.submarine.net.NetworkStatus
import app.submarine.net.ProbeResult
import app.submarine.net.ServiceAccess
import app.submarine.net.directAccessConfirmed
import app.submarine.net.isDiskControlFile
import app.submarine.net.permitsDirectOn
import app.submarine.net.probeAccess
import app.submarine.net.usesConfiguredTls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectAccessPolicyTest {
    @Test fun yggSignalingAcceptsOnlyOneFreshControl() {
        val now=System.currentTimeMillis()
        val probe=DirectReadiness(newId(),now)
        val signal=InternetSignal(newId(),true,now,"m=application 9 UDP/DTLS/SCTP webrtc-datachannel",probe.nonce)
        assertTrue(YggRtcControl(readiness=probe).validRemote())
        assertTrue(YggRtcControl(signal=signal).validRemote())
        assertEquals(probe.nonce,YggRtcControl(readiness=probe).id)
        assertEquals(signal.session,YggRtcControl(signal=signal).id)
        assertFalse(YggRtcControl().validRemote())
        assertFalse(YggRtcControl(readiness=probe,signal=signal).validRemote())
        assertFalse(YggRtcControl(readiness=probe.copy(createdAt=now-DIRECT_READINESS_TTL-DIRECT_CLOCK_SKEW-10_000)).validRemote())
    }
    @Test fun diskSuccessAppearsWhileGoogleIsStillPending() {
        val reachable=ProbeResult(true)
        val timeout=ProbeResult(false,timeout=true)
        assertEquals(ServiceAccess.CHECKING,probeAccess(null,null))
        assertEquals(ServiceAccess.CHECKING,probeAccess(null,timeout))
        assertEquals(ServiceAccess.CHECKING,probeAccess(timeout,null))
        assertEquals(ServiceAccess.DISK_ONLY,probeAccess(null,reachable))
        assertEquals(ServiceAccess.DISK_ONLY,probeAccess(timeout,reachable))
        assertEquals(ServiceAccess.GOOGLE,probeAccess(reachable,reachable))
        assertEquals(ServiceAccess.GOOGLE,probeAccess(reachable,null))
        assertEquals(ServiceAccess.UNREACHABLE,probeAccess(timeout,ProbeResult(false)))
    }

    @Test fun anOldHostCannotBypassReadinessForAPairedDiskContact() {
        val direct=Peer("peer","Peer","10.0.0.9")
        val cloud=direct.copy(diskUrl="https://disk.yandex.ru/d/test",encryptionKey="key")
        assertTrue(direct.usesConfiguredTls(true))
        assertTrue(cloud.usesConfiguredTls(false))
        assertFalse(cloud.usesConfiguredTls(true))
        assertFalse(direct.copy(host="").usesConfiguredTls(true))
    }

    @Test fun diskListingAllowsBothDirectReadinessRecords() {
        assertTrue(isDiskControlFile(INTERNET_PROBE_FILE))
        assertTrue(isDiskControlFile(INTERNET_PROOF_FILE))
        assertFalse(isDiskControlFile("capabilities-unknown.bin"))
    }

    @Test fun directIsBlockedBeforeProbeAndWhenOnlyDiskResponds() {
        assertFalse(NetworkStatus().directAccessConfirmed)
        assertFalse(NetworkStatus(disk=ProbeResult(true)).directAccessConfirmed)
        assertFalse(NetworkStatus(ServiceAccess.DISK_ONLY,ProbeResult(false),ProbeResult(true)).directAccessConfirmed)
        assertFalse(NetworkStatus(ServiceAccess.DISK_ONLY,ProbeResult(true),ProbeResult(true)).directAccessConfirmed)
    }

    @Test fun onlyConfirmedGoogleAccessOnAnActiveNetworkCanAllowDirect() {
        val confirmed=NetworkStatus(ServiceAccess.GOOGLE,ProbeResult(true))
        assertTrue(confirmed.directAccessConfirmed)
        assertFalse(confirmed.permitsDirectOn(null))
    }

    @Test fun onlyAFreshPositiveAnswerToThisProbePermitsDirect() {
        val now=100_000L
        val probe=DirectReadiness(newId(),now-1_000L)
        val answer=DirectReadiness(probe.nonce,now,true)
        assertTrue(answer.confirms(probe,now))
        assertFalse(answer.copy(available=false).confirms(probe,now))
        assertFalse(answer.copy(available=null).confirms(probe,now))
        assertFalse(answer.copy(nonce=newId()).confirms(probe,now))
        assertFalse(answer.copy(createdAt=now-DIRECT_READINESS_TTL-DIRECT_CLOCK_SKEW-1).confirms(probe,now))
        assertFalse(answer.confirms(probe.copy(createdAt=now-DIRECT_READINESS_TTL-1),now))
        assertTrue(answer.copy(createdAt=now+25_000L).confirms(probe,now))
        assertTrue(answer.copy(createdAt=now-25_000L).confirms(probe,now))
        assertFalse(answer.copy(createdAt=now+DIRECT_CLOCK_SKEW+1).confirms(probe,now))
        assertFalse(probe.copy(createdAt=now-35_001L).valid(now))
    }

    @Test fun anOfferMustCarryTheReadinessChallenge() {
        val now=100_000L
        val offer=InternetSignal(newId(),true,now,"m=application 9 UDP/DTLS/SCTP webrtc-datachannel")
        assertFalse(offer.valid(now))
        val matched=offer.copy(readinessNonce=newId())
        assertTrue(matched.valid(now))
        assertFalse(matched.copy(createdAt=now+25_000L).valid(now))
        assertTrue(matched.copy(createdAt=now+25_000L).validRemote(now))
        assertFalse(matched.copy(createdAt=now+DIRECT_CLOCK_SKEW+1).validRemote(now))
    }
}
