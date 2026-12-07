package app.submarine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PushRelayAddressTest {
    @Test fun normalizesPublicAddresses() {
        assertEquals("https://push.example.org",pushRelayAddress(" HTTPS://Push.Example.org:443/v1/ "))
        assertEquals("https://push.example.org:8791/submarine",pushRelayAddress("https://push.example.org:8791/submarine/v1"))
    }

    @Test fun rejectsAmbiguousAndInsecureAddresses() {
        for(address in listOf(
            "http://push.example.org","push.example.org","https://user@push.example.org",
            "https://push.example.org?extra=1","https://push.example.org#extra","https://push.example.org:0",
            "https://push.example.org/a/../v1","https://push.example.org/%2e%2e/v1"
        )) assertNull(address,pushRelayAddress(address))
    }
}
