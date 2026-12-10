package app.submarine.firebaseadmin

import org.junit.Assert.*
import org.junit.Test

class RelayCommandTest {
    @Test fun searchesProfileModelAndFingerprintTogether() {
        assertTrue(matchesDeviceQuery(listOf("vivo","bAd3","алек"),"Алекс","vivo X","fbad3d"))
        assertFalse(matchesDeviceQuery(listOf("vivo","unknown"),"Алекс","vivo X","fbad3d"))
        assertTrue(matchesDeviceQuery(emptyList(),"Фрагмент"))
    }

    @Test fun connectionAcceptsEitherRawOrCompleteDropbearFingerprintOutput() {
        val hash="a".repeat(42)+"/"
        val pin="SHA256:"+hash
        assertEquals(pin,normalizeRelayFingerprint(hash))
        assertEquals(pin,normalizeRelayFingerprint("  $pin  "))
        assertEquals(pin,normalizeRelayFingerprint("Public key portion is:\nssh-ed25519 sample\nFingerprint: $pin"))
        assertNull(normalizeRelayFingerprint("Fingerprint: $pin\nFingerprint: SHA256:"+"b".repeat(43)))
        assertNull(normalizeRelayFingerprint(pin+"bad"))
    }

    @Test fun onlyFixedCommandsAndCompleteDeviceIdsAreSent() {
        assertEquals("status",relayCommand())
        val device="a".repeat(64)
        assertEquals("revoke $device",relayCommand(device))
        assertEquals("test-push $device",testPushCommand(device))
        assertEquals("device-info $device",deviceInfoCommand(device))
        assertThrows(IllegalArgumentException::class.java) { relayCommand(device+"\nstatus") }
        assertThrows(IllegalArgumentException::class.java) { testPushCommand(device+"\nstatus") }
        assertThrows(IllegalArgumentException::class.java) { relayCommand(device.take(12)) }
    }

    @Test fun connectionRequiresACompleteHostKeyPin() {
        val connection=RelayConnection("192.168.24.1",22,"SHA256:"+"a".repeat(43))
        assertTrue(connection.valid)
        assertFalse(connection.copy(fingerprint="").valid)
        assertFalse(connection.copy(host="router/example").valid)
        assertFalse(connection.copy(port=0).valid)
    }

    @Test fun permissionsCanBeWithdrawnAndGrantedAgainForTheSameProfile() {
        val profile="a".repeat(64)
        assertEquals("deny-enrollment $profile",enrollmentPermission(profile,false))
        assertEquals("allow-enrollment $profile",enrollmentPermission(profile,true))
        assertEquals("unblock $profile",unblockProfile(profile))
        assertThrows(IllegalArgumentException::class.java) { enrollmentPermission(profile.take(16),true) }
    }
}
