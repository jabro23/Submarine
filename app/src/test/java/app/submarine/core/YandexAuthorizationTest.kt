package app.submarine.core

import app.submarine.net.YandexAuthorization
import org.junit.Assert.*
import org.junit.Test

class YandexAuthorizationTest {
    @Test fun pastedCodeAcceptsBrowserWhitespaceAndKeepsLeadingZero() {
        assertEquals("0123456",YandexAuthorization.normalizeCodeInput("\n 012\u00A03456\r\n"))
        assertEquals("0123456",YandexAuthorization.normalizeCodeInput("\u200E0123456\u200F"))
        assertEquals("",YandexAuthorization.normalizeCodeInput(""))
        assertEquals("012",YandexAuthorization.normalizeCodeInput("012"))
    }
    @Test fun pastedCodeDoesNotTruncateOrExtractDigitsFromSecrets() {
        for(value in listOf("a".repeat(1025),"y0__1234567","https://example.com/1234567","Code: 1234567"))
            assertNull(YandexAuthorization.normalizeCodeInput(value))
    }
    @Test fun acceptsVariableLengthOpaqueAuthorizationCodes() {
        for(value in listOf("0123456789abcdef","aB3_-~.9".repeat(8),"1234567"))
            assertEquals(value,YandexAuthorization.normalizeCodeInput(value))
    }
    @Test fun pkceMatchesRfc7636Vector() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            YandexAuthorization.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
    }
    @Test fun rejectsTokenInsteadOfClientId() {
        assertFalse(YandexAuthorization.validClientId("y0__example-not-a-real-token"))
        assertTrue(YandexAuthorization.validClientId("0123456789abcdef0123456789abcdef"))
    }
    @Test fun signInRequestsDiskInformationAsOptionalAndKeepsPkce() {
        val verifier = YandexAuthorization.verifier()
        val url = YandexAuthorization.url("0123456789abcdef0123456789abcdef",verifier)
        assertTrue(url.contains("code_challenge_method=S256"))
        val parameters=java.net.URI(url).query.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals(YandexAuthorization.SCOPE,parameters["scope"])
        assertEquals(YandexAuthorization.DISK_INFO_SCOPE,parameters["optional_scope"])
        assertFalse(url.contains(verifier)); assertFalse(url.contains("client_secret"))
    }
}
