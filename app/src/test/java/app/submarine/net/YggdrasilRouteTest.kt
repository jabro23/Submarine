package app.submarine.net

import app.submarine.core.VaultState
import app.submarine.core.codec
import org.junit.Assert.*
import org.junit.Test

class YggdrasilRouteTest {
    @Test fun onlyOverlayIpv6LiteralsAreAccepted() {
        assertNotNull(parseYggdrasilAddress("200:abcd::1"))
        assertNotNull(parseYggdrasilAddress("301:abcd::1"))
        for(address in listOf("localhost","::1","fc00::1","2001:db8::1","[200::1]:47474","200::1%12","200::192.0.2.1")) {
            assertNull(address,parseYggdrasilAddress(address))
        }
    }

    @Test fun anExistingProfileDefaultsToYggdrasilEnabled() {
        assertTrue(codec.decodeFromString(VaultState.serializer(),"{}").yggdrasilEnabled)
        assertFalse(codec.decodeFromString(VaultState.serializer(),"""{"yggdrasilEnabled":false}""").yggdrasilEnabled)
    }
}
