package app.submarine.net

import org.junit.Assert.*
import org.junit.Test

class YggPeerSettingsTest {
    @Test fun customPeersAcceptOnlySupportedUris() {
        val peer="tls://[2001:db8::1]:443?key="+"a".repeat(64)
        assertEquals(peer,normalizeYggPeer(" $peer "))
        for(invalid in listOf("https://example.test:443","tls://u@example.test:443",
            "tls://example.test","tls://example.test:443?key=short","tls://example.test:443/path",
            "tcp://example.test:65536","tls://example.test:443\nquic://example.test:443")) {
            assertNull(invalid,normalizeYggPeer(invalid))
        }
    }

    @Test fun preferredCustomAndLastWorkingPublicPeerAreOrdered() {
        val remembered=EmbeddedYggdrasil.bootstrap.lines().last()
        val custom="tcp://example.test:1234"
        assertEquals(listOf(custom,remembered),YggPeerSettings(custom,true,remembered).ordered().take(2))
        assertEquals(remembered,YggPeerSettings(custom,false,remembered).ordered().first())
    }
}
