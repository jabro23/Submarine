package app.submarine.net

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.net.URLEncoder

/** No client secret is required by the PKCE flow. */
object YandexAuthorization {
    const val CLIENT_ID = "f718fd3e998440999c467f6f3822c10d"
    const val REDIRECT = "https://oauth.yandex.ru/verification_code"
    const val SCOPE = "cloud_api:disk.app_folder"
    internal const val DISK_INFO_SCOPE = "cloud_api:disk.info"
    fun validClientId(value: String) = value.matches(Regex("[a-fA-F0-9]{32}"))
    /** Accept browser formatting, but never extract digits from a token, URL or prose. */
    fun normalizeCodeInput(value: String): String? {
        if(value.length > 2048) return null
        val code = value.filterNot { it.isWhitespace() || it == '\u200B' || it == '\u200E' || it == '\u200F' || it == '\uFEFF' }
        return code.takeIf { it.length <= 1024 && !it.startsWith("y0_",ignoreCase = true) &&
            it.all { char -> char in '0'..'9' || char in 'a'..'z' || char in 'A'..'Z' || char in "-._~" } }
    }
    fun verifier(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
    fun challenge(verifier: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
    fun url(clientId: String, verifier: String): String = scopedUrl(clientId, verifier, SCOPE, DISK_INFO_SCOPE)

    internal fun scopedUrl(clientId: String, verifier: String, scope: String, optionalScope:String?=null): String {
        require(validClientId(clientId)) { "Нужен ClientID, не OAuth-токен" }
        require(verifier.matches(Regex("[A-Za-z0-9_-]{43}")))
        val parameters = linkedMapOf("response_type" to "code", "client_id" to clientId,
            "redirect_uri" to REDIRECT, "scope" to scope, "force_confirm" to "yes",
            "code_challenge" to challenge(verifier), "code_challenge_method" to "S256")
        optionalScope?.let { parameters["optional_scope"]=it }
        return "https://oauth.yandex.ru/authorize?" + parameters.entries.joinToString("&") {
            URLEncoder.encode(it.key,"UTF-8") + "=" + URLEncoder.encode(it.value,"UTF-8")
        }
    }
}
