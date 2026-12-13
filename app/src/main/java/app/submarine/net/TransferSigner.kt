package app.submarine.net

import java.io.*
import java.math.BigInteger
import java.security.*
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.*
import java.util.Date
import javax.security.auth.x500.X500Principal
import kotlinx.serialization.Serializable
import org.bouncycastle.asn1.*
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.*

@Serializable data class SignerRecord(val root:ByteArray,val leaf:ByteArray,val secret:ByteArray)

private val transferName=X500Principal("CN=Submarine Profile Transfer v1")
private const val PROOF_MAGIC=0x534d5431
private fun certificate(bytes:ByteArray):X509Certificate {
    require(bytes.size in 1..1536)
    return CertificateFactory.getInstance("X.509").generateCertificate(bytes.inputStream()) as X509Certificate
}
private fun validateLeaf(leaf:X509Certificate,root:PublicKey) {
    require(leaf.subjectX500Principal==transferName && leaf.publicKey.algorithm=="EC")
    leaf.checkValidity()
    leaf.verify(root)
}
internal fun authenticatedIdentity(chain:List<X509Certificate>):String {
    require(chain.size in 1..2)
    val root=chain.last()
    root.checkValidity()
    if(chain.size==2) validateLeaf(chain.first(),root.publicKey)
    return digest(root.publicKey.encoded)
}

class TransferSigner internal constructor(record:SignerRecord) {
    private val leafBytes=record.leaf.copyOf()
    internal val root=certificate(record.root)
    internal val leaf=certificate(leafBytes)
    internal val key:PrivateKey=KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(record.secret))
    init {
        authenticatedIdentity(listOf(leaf,root))
        val challenge=ByteArray(32).also(SecureRandom()::nextBytes)
        val proof=Signature.getInstance("SHA256withECDSA").run { initSign(key);update(challenge);sign() }
        require(verifyAccountSignature(leaf.publicKey,challenge,proof))
    }
    internal fun exportRecord()=SignerRecord(root.encoded,leafBytes.copyOf(),checkNotNull(key.encoded).copyOf())

    internal fun wrap(signature:ByteArray):ByteArray = ByteArrayOutputStream().also { out->
        DataOutputStream(out).use { it.writeInt(PROOF_MAGIC);it.writeShort(leafBytes.size);it.write(leafBytes);it.write(signature) }
    }.toByteArray()
    companion object {
        internal fun issue(root:X509Certificate,issuer:PrivateKey):SignerRecord {
            val pair=KeyPairGenerator.getInstance("EC").run { initialize(ECGenParameterSpec("secp256r1"));generateKeyPair() }
            val algo=AlgorithmIdentifier(ASN1ObjectIdentifier("1.2.840.10045.4.3.2"))
            val tbs=V3TBSCertificateGenerator().apply {
                setSerialNumber(ASN1Integer(BigInteger(128,SecureRandom()).setBit(127)))
                setSignature(algo)
                setIssuer(X500Name.getInstance(root.subjectX500Principal.encoded))
                setSubject(X500Name.getInstance(transferName.encoded))
                setStartDate(Time(Date(System.currentTimeMillis()-86_400_000)))
                setEndDate(Time(root.notAfter))
                setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(pair.public.encoded))
            }.generateTBSCertificate()
            val signature=Signature.getInstance("SHA256withECDSA").run {initSign(issuer);update(tbs.encoded);sign()}
            val cert=DERSequence(arrayOf<ASN1Encodable>(tbs,algo,DERBitString(signature))).encoded
            return SignerRecord(root.encoded,cert,pair.private.encoded)
        }
    }
}
internal fun verifyAccountSignature(root:PublicKey,data:ByteArray,proof:ByteArray):Boolean {
    var key=root
    var signature=proof
    if(proof.size>128) {
        DataInputStream(proof.inputStream()).use { input ->
            require(input.readInt()==PROOF_MAGIC)
            val length=input.readUnsignedShort()
            require(length in 1..1536 && input.available()-length in 8..128)
            val cert=certificate(ByteArray(length).also(input::readFully))
            validateLeaf(cert,root)
            key=cert.publicKey
            signature=input.readBytes()
        }
    }
    return Signature.getInstance("SHA256withECDSA").run {initVerify(key);update(data);verify(signature)}
}
