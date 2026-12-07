package app.submarine

import app.submarine.ui.hasVkSessionCookie
import app.submarine.ui.isVkAccountLanding
import org.junit.Assert.*
import org.junit.Test

class VkWebSessionTest {
    @Test fun recognizesOnlyNonemptyAccountCookies() {
        assertTrue(hasVkSessionCookie("appearance=dark; remixsid=example"))
        assertFalse(hasVkSessionCookie("remixsid=; remixsid_hint=example"))
        assertFalse(hasVkSessionCookie("remixlang=en; remixscreen=example"))
    }

    @Test fun verificationAndForeignPagesDoNotFinishLogin() {
        assertTrue(isVkAccountLanding("https","m.vk.com","/feed",null))
        assertFalse(isVkAccountLanding("https","m.vk.com","/login",null))
        assertFalse(isVkAccountLanding("https","m.vk.com","/","authcheck"))
        assertFalse(isVkAccountLanding("https","m.vk.com.attacker.invalid","/feed",null))
        assertFalse(isVkAccountLanding("http","m.vk.com","/feed",null))
    }
}
