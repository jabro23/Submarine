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
        assertTrue(connection.copy(fingerprint="",username="operator-1").endpointValid)
        assertFalse(connection.copy(username="root@router").endpointValid)
        assertFalse(connection.copy(username="").valid)
    }

    @Test fun dropbearOutputMustMatchThePinnedKeyFromSsh() {
        val pin="SHA256:"+"a".repeat(43)
        val output="Public key portion is:\nssh-ed25519 sample\nFingerprint: $pin"
        assertEquals(DropbearReply(output,pin),checkedDropbearReply(output,pin))
        assertThrows(RelayHostKeyMismatch::class.java) { checkedDropbearReply(output,"SHA256:"+"b".repeat(43)) }
        assertThrows(RelayDropbearUnavailable::class.java) { checkedDropbearReply("Permission denied",pin) }
    }

    @Test fun automaticInstallationUsesOnlyTheRestrictedManagementKey() {
        val line="no-port-forwarding,no-agent-forwarding,no-X11-forwarding,no-pty," +
            "command=\"/usr/bin/python3 -B /root/submarine_push/relay-admin-ssh.py\" ssh-rsa AAAA submarine-firebase-admin"
        val script=managementKeyInstallCommand(line)
        assertTrue(script.contains("line='$line'"))
        assertTrue(script.contains("file=/etc/dropbear/authorized_keys"))
        assertThrows(IllegalArgumentException::class.java) { managementKeyInstallCommand("ssh-rsa AAAA unrestricted") }
        assertThrows(IllegalArgumentException::class.java) { managementKeyInstallCommand(line+"\nssh-rsa BBBB extra") }
    }
    @Test fun permissionsCanBeWithdrawnAndGrantedAgainForTheSameProfile() {
        val profile="a".repeat(64)
        assertEquals("deny-enrollment $profile",enrollmentPermission(profile,false))
        assertEquals("allow-enrollment $profile",enrollmentPermission(profile,true))
        assertEquals("unblock $profile",unblockProfile(profile))
        assertThrows(IllegalArgumentException::class.java) { enrollmentPermission(profile.take(16),true) }
    }
}
