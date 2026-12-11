package app.submarine

import app.submarine.ui.hasVkSessionCookie
import app.submarine.ui.keepCheckingVkLogin
import app.submarine.ui.isVkAccountLanding
import org.junit.Assert.*
import org.junit.Test

class VkWebSessionTest {
    @Test fun silentLoginWaitsForRedirectEvenIfAnIntermediateFormAppears() {
        assertTrue(keepCheckingVkLogin(automatic=true,formVisible=true,attempt=0))
        assertTrue(keepCheckingVkLogin(automatic=true,formVisible=true,attempt=24))
        assertFalse(keepCheckingVkLogin(automatic=false,formVisible=true,attempt=0))
        assertFalse(keepCheckingVkLogin(automatic=false,formVisible=false,attempt=24))
    }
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
