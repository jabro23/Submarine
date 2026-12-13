package app.submarine.net

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.*
import javax.security.auth.x500.X500Principal

fun digest(bytes:ByteArray):String {
    val hash=MessageDigest.getInstance("SHA-256").digest(bytes)
    val digits="0123456789abcdef"
    return buildString(hash.size*2) {
        for(b in hash) { val n=b.toInt() and 255; append(digits[n ushr 4]); append(digits[n and 15]) }
    }
}

class Identity(private val alias: String = "submarine-identity-v1", private val restored: TransferSigner? = null) {
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    init {
        if (restored==null && !store.containsAlias(alias)) KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setCertificateSubject(X500Principal("CN=Submarine"))
                .setCertificateSerialNumber(BigInteger.ONE)
                .setCertificateNotBefore(Date(System.currentTimeMillis()-86_400_000))
                .setCertificateNotAfter(Date(4_102_444_800_000L)).build())
            generateKeyPair()
        }
    }
    private val certificate = restored?.root ?: (store.getCertificate(alias) as X509Certificate)
    private val signingKey get() = restored?.key ?: store.getKey(alias,null) as PrivateKey
    internal fun transferable() = restored?.exportRecord() ?: TransferSigner.issue(certificate,signingKey)
    val id = digest(certificate.publicKey.encoded)
    val publicKeyBytes: ByteArray get() = certificate.publicKey.encoded
    fun sign(bytes: ByteArray): ByteArray = java.security.Signature.getInstance("SHA256withECDSA").run {
        initSign(signingKey); update(bytes); val raw=sign()
        restored?.wrap(raw) ?: raw
    }
    // Conscrypt may request a raw ECDSA signature over the TLS transcript hash.
    // Older hardware keys authorized SHA digests only; their signed delegate can perform this operation.
    private val tlsDelegate:TransferSigner? by lazy {
        restored ?: run {
            val info=java.security.KeyFactory.getInstance("EC","AndroidKeyStore").getKeySpec(signingKey,android.security.keystore.KeyInfo::class.java)
            if(KeyProperties.DIGEST_NONE in info.digests) null else TransferSigner(transferable())
        }
    }
    fun context(allowed: () -> Set<String>): SSLContext {
        val manager = object : X509ExtendedKeyManager() {
            override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = arrayOf(alias)
            override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = alias
            override fun getServerAliases(type: String?, issuers: Array<out Principal>?) = if (type == "EC") arrayOf(alias) else null
            override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) = if (type == "EC") alias else null
            override fun getCertificateChain(name: String?) = tlsDelegate?.let { arrayOf(it.leaf,certificate) } ?: arrayOf(certificate)
            override fun getPrivateKey(name: String?) = tlsDelegate?.key ?: signingKey
            override fun chooseEngineClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias
            override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = if (type == "EC") alias else null
        }
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            private fun verify(chain: Array<out X509Certificate>?) {
                if (authenticatedIdentity(chain.orEmpty().toList()) !in allowed()) throw CertificateException("Ключ собеседника не подтверждён")
            }
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = verify(chain)
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = verify(chain)
        }
        return SSLContext.getInstance("TLSv1.3").apply { init(arrayOf(manager), arrayOf(trust), SecureRandom()) }
    }
}
