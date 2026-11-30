package app.submarine.net

import android.content.Context
import android.util.Base64
import app.submarine.core.*
import app.submarine.data.EncryptedFiles
import com.google.crypto.tink.*
import com.google.crypto.tink.hybrid.HybridConfig
import java.io.*
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import kotlinx.serialization.encodeToString

class CloudCrypto(context: Context,private val identity: Identity) {
    companion object { private val lock = Any() }
    private val handle: KeysetHandle = synchronized(lock) {
        HybridConfig.register()
        val files = EncryptedFiles(context)
        if(!files.exists("cloud-key-v1")) {
            val generated = KeysetHandle.generateNew(KeyTemplates.get("DHKEM_X25519_HKDF_SHA256_HKDF_SHA256_AES_256_GCM"))
            val output = ByteArrayOutputStream(); CleartextKeysetHandle.write(generated,BinaryKeysetWriter.withOutputStream(output))
            files.write("cloud-key-v1",output.toByteArray())
        }
        CleartextKeysetHandle.read(BinaryKeysetReader.withBytes(files.read("cloud-key-v1")))
    }
    fun publicKey(): String { val output = ByteArrayOutputStream(); handle.publicKeysetHandle.writeNoSecret(BinaryKeysetWriter.withOutputStream(output)); return b64(output.toByteArray()) }
    fun invitation(name: String,url: String) = Invitation(version = 2,fingerprint = identity.id,name = name,hosts = emptyList(),diskUrl = url,signingKey = b64(identity.publicKeyBytes),encryptionKey = publicKey()).let { it.copy(signature = b64(identity.sign(invitationBytes(it)))) }
    fun encrypt(peer: Peer,plain: ByteArray): ByteArray {
        require(peer.encryptionKey.isNotEmpty() && plain.size <= MAX_FRAME)
        val context = binding(identity.id,peer.id)
        val recipient = KeysetHandle.readNoSecret(BinaryKeysetReader.withBytes(unb64(peer.encryptionKey)))
        val ciphertext = recipient.getPrimitive(HybridEncrypt::class.java).encrypt(plain,context)
        val signature = identity.sign(context+ciphertext)
        return ByteArrayOutputStream().also { stream -> DataOutputStream(stream).use { it.writeInt(signature.size); it.write(signature); it.write(ciphertext) } }.toByteArray()
    }
    fun decrypt(peer: Peer,envelope: ByteArray): ByteArray {
        require(envelope.size in 50..17*1024*1024)
        val input = DataInputStream(ByteArrayInputStream(envelope)); val size = input.readInt(); require(size in 8..2048 && size < envelope.size-4)
        val signature = ByteArray(size); input.readFully(signature); val ciphertext = input.readBytes()
        val context = binding(peer.id,identity.id)
        require(verify(peer.signingKey,peer.id,context+ciphertext,signature)) { "Подпись отправителя не подтверждена" }
        return handle.getPrimitive(HybridDecrypt::class.java).decrypt(ciphertext,context).also { require(it.size <= MAX_FRAME) }
    }
}
private fun binding(sender: String,recipient: String) = "submarine-cloud-v1\n$sender\n$recipient".toByteArray()
private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes,Base64.NO_WRAP)
private fun unb64(value: String) = Base64.decode(value,Base64.NO_WRAP)
private fun invitationBytes(invitation: Invitation) = codec.encodeToString(invitation.copy(signature = "")).toByteArray()
private fun verify(key: String,fingerprint: String,bytes: ByteArray,signature: ByteArray): Boolean {
    val encoded = unb64(key); require(encoded.size <= 1024 && digest(encoded) == fingerprint)
    return verifyAccountSignature(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded)),bytes,signature)
}
fun verifyCloudInvitation(invitation: Invitation): Boolean = runCatching {
    invitation.version == 2 && invitation.hosts.isEmpty() && validPublicDiskUrl(invitation.diskUrl) && invitation.encryptionKey.length in 1..4096 && invitation.signingKey.length in 1..2048 && invitation.signature.length in 1..3072 &&
        verify(invitation.signingKey,invitation.fingerprint,invitationBytes(invitation),unb64(invitation.signature))
}.getOrDefault(false)
